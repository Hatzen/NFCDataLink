package de.hartz.software.nfcdatalink.core.storage

import de.hartz.software.nfcdatalink.core.crypto.NfcCryptoEngine
import de.hartz.software.nfcdatalink.core.crypto.Sha256Streamer
import de.hartz.software.nfcdatalink.core.model.CompressionMode
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.FecLevel
import de.hartz.software.nfcdatalink.core.model.PayloadDescriptor
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.BitSet

/**
 * Manages disk-backed, random-access payload assembly and persistent session checkpoints for
 * incoming NFC transfers.
 *
 * Supports:
 * - Writing chunks out-of-order or in-order directly to a random-access `.part` file without
 *   holding the payload in RAM (enabling 1 GB+ transfers on any Android device).
 * - Persisting a `.journal` checkpoint containing the [PayloadDescriptor], negotiated parameters,
 *   received chunk [BitSet], and session [NfcCryptoEngine] state so interrupted transfers can
 *   resume at any time—even across process restarts.
 */
class ReceiverSessionStore(
    private val storageDirectory: File
) {
    init {
        if (!storageDirectory.exists()) {
            storageDirectory.mkdirs()
        }
    }

    val availableDiskBytes: Long
        get() = storageDirectory.usableSpace.takeIf { it > 0L } ?: Long.MAX_VALUE

    private val activeSessions = mutableMapOf<String, ActiveReceiverSession>()

    @Synchronized
    fun createOrReplaceSession(
        descriptor: PayloadDescriptor,
        chunkSize: Int,
        totalChunks: Int,
        compressionMode: CompressionMode,
        fecLevel: FecLevel,
        encrypted: Boolean,
        cryptoEngine: NfcCryptoEngine?
    ): ActiveReceiverSession {
        val partFile = partFileFor(descriptor.sessionId)
        val journalFile = journalFileFor(descriptor.sessionId)
        if (partFile.exists()) partFile.delete()
        if (journalFile.exists()) journalFile.delete()

        val session = ActiveReceiverSession(
            descriptor = descriptor,
            chunkSize = chunkSize,
            totalChunks = totalChunks,
            compressionMode = compressionMode,
            fecLevel = fecLevel,
            encrypted = encrypted,
            cryptoEngine = cryptoEngine,
            partFile = partFile,
            journalFile = journalFile,
            receivedBitmap = BitSet(totalChunks),
            storageDirectory = storageDirectory
        )
        session.saveJournal()
        activeSessions[descriptor.sessionId] = session
        return session
    }

    @Synchronized
    fun getOrLoadSession(sessionId: String): ActiveReceiverSession? {
        activeSessions[sessionId]?.let { return it }
        val journalFile = journalFileFor(sessionId)
        val partFile = partFileFor(sessionId)
        if (!journalFile.exists() || !partFile.exists()) return null
        return try {
            val loaded = ActiveReceiverSession.loadFromJournal(journalFile, partFile, storageDirectory)
            activeSessions[sessionId] = loaded
            loaded
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun removeSession(sessionId: String) {
        activeSessions.remove(sessionId)
        journalFileFor(sessionId).delete()
    }

    private fun partFileFor(sessionId: String): File {
        val safeId = PayloadDescriptor.sanitizeFileName(sessionId)
        return File(storageDirectory, "$safeId.nfcpart")
    }

    private fun journalFileFor(sessionId: String): File {
        val safeId = PayloadDescriptor.sanitizeFileName(sessionId)
        return File(storageDirectory, "$safeId.nfcjournal")
    }
}

/**
 * Represents a live or resumed receiver session backed by random-access disk files.
 */
class ActiveReceiverSession(
    val descriptor: PayloadDescriptor,
    val chunkSize: Int,
    val totalChunks: Int,
    val compressionMode: CompressionMode,
    val fecLevel: FecLevel,
    val encrypted: Boolean,
    val cryptoEngine: NfcCryptoEngine?,
    val partFile: File,
    private val journalFile: File,
    private val receivedBitmap: BitSet,
    private val storageDirectory: File
) {
    var wireBytesReceived: Long = 0L
        private set
    var fecRepairsCount: Int = 0
        private set
    var crcRetransmissionsCount: Int = 0
        private set
    var reconnectCount: Int = 0
        private set

    init {
        if (!partFile.exists()) {
            partFile.createNewFile()
        }
    }

    @Synchronized
    fun recordFecRepairs(repairs: Int) {
        if (repairs > 0) {
            fecRepairsCount += repairs
        }
    }

    @Synchronized
    fun recordCrcRetransmission() {
        crcRetransmissionsCount++
    }

    @Synchronized
    fun recordReconnect() {
        reconnectCount++
        saveJournal()
    }

    /**
     * Writes verified, decompressed [chunkData] for [chunkIndex] at its exact byte offset
     * in [partFile] and marks it completed in the session journal.
     */
    @Synchronized
    fun writeChunk(chunkIndex: Int, chunkData: ByteArray, wireBytes: Int) {
        require(chunkIndex in 0 until totalChunks) {
            "chunkIndex $chunkIndex out of range 0 until $totalChunks"
        }
        val expectedLength = expectedChunkLength(chunkIndex)
        require(chunkData.size == expectedLength) {
            "Chunk $chunkIndex length mismatch: expected $expectedLength, got ${chunkData.size}"
        }

        if (descriptor.totalBytes > 0L && chunkData.isNotEmpty()) {
            val offset = chunkIndex.toLong() * chunkSize.toLong()
            RandomAccessFile(partFile, "rw").use { raf ->
                raf.seek(offset)
                raf.write(chunkData)
            }
        }

        if (!receivedBitmap.get(chunkIndex)) {
            receivedBitmap.set(chunkIndex)
            wireBytesReceived += wireBytes
            // Checkpoint journal every 16 chunks or on the final chunk for low I/O overhead
            if (receivedBitmap.cardinality() == totalChunks || chunkIndex % 16 == 0) {
                saveJournal()
            }
        }
    }

    @Synchronized
    fun isChunkReceived(chunkIndex: Int): Boolean = receivedBitmap.get(chunkIndex)

    @Synchronized
    fun chunksCompleted(): Int = receivedBitmap.cardinality()

    @Synchronized
    fun isAllChunksReceived(): Boolean = receivedBitmap.cardinality() >= totalChunks

    @Synchronized
    fun nextMissingChunkIndex(fromIndex: Int = 0): Int {
        val next = receivedBitmap.nextClearBit(fromIndex.coerceAtLeast(0))
        return if (next < totalChunks) next else -1
    }

    @Synchronized
    fun bytesCompleted(): Long {
        if (descriptor.totalBytes == 0L) return 0L
        val completed = receivedBitmap.cardinality()
        if (completed >= totalChunks) return descriptor.totalBytes
        val lastChunkIdx = totalChunks - 1
        val fullChunks = if (receivedBitmap.get(lastChunkIdx)) completed - 1 else completed
        var sum = fullChunks.toLong() * chunkSize.toLong()
        if (receivedBitmap.get(lastChunkIdx)) {
            sum += expectedChunkLength(lastChunkIdx).toLong()
        }
        return sum.coerceAtMost(descriptor.totalBytes)
    }

    fun expectedChunkLength(chunkIndex: Int): Int {
        if (descriptor.totalBytes == 0L) return 0
        val offset = chunkIndex.toLong() * chunkSize.toLong()
        return minOf(chunkSize.toLong(), descriptor.totalBytes - offset).toInt()
    }

    /**
     * Verifies the full-file SHA-256 digest against [descriptor.sha256Hex] using streaming I/O
     * and moves the completed `.nfcpart` file to its final destination [File].
     */
    @Synchronized
    fun verifyAndFinalize(): File {
        saveJournal()
        val computedSha256 = Sha256Streamer.sha256Hex(partFile)
        if (!Sha256Streamer.constantTimeEquals(computedSha256, descriptor.sha256Hex)) {
            throw SecurityException(
                "SHA-256 integrity mismatch: expected ${descriptor.sha256Hex}, computed $computedSha256"
            )
        }
        val finalName = descriptor.safeFileName ?: "payload_${descriptor.sessionId}.bin"
        val finalFile = File(storageDirectory, finalName)
        if (finalFile.exists() && finalFile != partFile) {
            finalFile.delete()
        }
        val moved = if (partFile.renameTo(finalFile)) finalFile else partFile
        journalFile.delete()
        return moved
    }

    @Synchronized
    fun saveJournal() {
        DataOutputStream(FileOutputStream(journalFile)).use { out ->
            out.writeInt(JOURNAL_MAGIC)
            out.writeUTF(descriptor.sessionId)
            out.writeByte(descriptor.format.wireCode.toInt())
            out.writeUTF(descriptor.mimeType)
            out.writeLong(descriptor.totalBytes)
            out.writeUTF(descriptor.sha256Hex)
            out.writeUTF(descriptor.applicationId)
            out.writeBoolean(descriptor.intentAction != null)
            if (descriptor.intentAction != null) out.writeUTF(descriptor.intentAction)
            out.writeBoolean(descriptor.fileName != null)
            if (descriptor.fileName != null) out.writeUTF(descriptor.fileName)
            out.writeInt(descriptor.customMetadata.size)
            for ((k, v) in descriptor.customMetadata) {
                out.writeUTF(k)
                out.writeUTF(v)
            }

            out.writeInt(chunkSize)
            out.writeInt(totalChunks)
            out.writeByte(compressionMode.wireCode.toInt())
            out.writeByte(fecLevel.wireCode.toInt())
            out.writeBoolean(encrypted)

            val keyMaterial = cryptoEngine?.exportKeyMaterial()
            out.writeBoolean(keyMaterial != null)
            if (keyMaterial != null) {
                out.writeInt(keyMaterial.size)
                out.write(keyMaterial)
            }

            out.writeLong(wireBytesReceived)
            out.writeInt(fecRepairsCount)
            out.writeInt(crcRetransmissionsCount)
            out.writeInt(reconnectCount)

            val bitmapBytes = receivedBitmap.toByteArray()
            out.writeInt(bitmapBytes.size)
            out.write(bitmapBytes)
            out.flush()
        }
    }

    companion object {
        private const val JOURNAL_MAGIC = 0x4E46434A // "NFCJ"

        internal fun loadFromJournal(
            journalFile: File,
            partFile: File,
            storageDirectory: File
        ): ActiveReceiverSession {
            DataInputStream(FileInputStream(journalFile)).use { input ->
                val magic = input.readInt()
                require(magic == JOURNAL_MAGIC) { "Invalid journal magic" }
                val sessionId = input.readUTF()
                val format = DataFormat.fromWireCode(input.readByte())
                val mimeType = input.readUTF()
                val totalBytes = input.readLong()
                val sha256Hex = input.readUTF()
                val applicationId = input.readUTF()
                val intentAction = if (input.readBoolean()) input.readUTF() else null
                val fileName = if (input.readBoolean()) input.readUTF() else null
                val metaCount = input.readInt()
                require(metaCount in 0..256) { "Invalid metadata count $metaCount" }
                val metadata = mutableMapOf<String, String>()
                repeat(metaCount) {
                    metadata[input.readUTF()] = input.readUTF()
                }

                val chunkSize = input.readInt()
                val totalChunks = input.readInt()
                val compressionMode = CompressionMode.fromWireCode(input.readByte())
                val fecLevel = FecLevel.fromWireCode(input.readByte())
                val encrypted = input.readBoolean()
                val hasKey = input.readBoolean()
                val cryptoEngine = if (hasKey) {
                    val len = input.readInt()
                    val keyBytes = ByteArray(len)
                    input.readFully(keyBytes)
                    NfcCryptoEngine.fromExportedKeyMaterial(keyBytes)
                } else {
                    null
                }

                val wireBytes = input.readLong()
                val fecRepairs = input.readInt()
                val crcRetrans = input.readInt()
                val reconnects = input.readInt()

                val bitmapLen = input.readInt()
                require(bitmapLen in 0..(16 * 1024 * 1024)) { "Invalid bitmap length $bitmapLen" }
                val bitmapBytes = ByteArray(bitmapLen)
                input.readFully(bitmapBytes)
                val bitmap = BitSet.valueOf(bitmapBytes)

                val descriptor = PayloadDescriptor(
                    sessionId = sessionId,
                    format = format,
                    mimeType = mimeType,
                    totalBytes = totalBytes,
                    sha256Hex = sha256Hex,
                    applicationId = applicationId,
                    intentAction = intentAction,
                    fileName = fileName,
                    customMetadata = metadata
                )

                return ActiveReceiverSession(
                    descriptor = descriptor,
                    chunkSize = chunkSize,
                    totalChunks = totalChunks,
                    compressionMode = compressionMode,
                    fecLevel = fecLevel,
                    encrypted = encrypted,
                    cryptoEngine = cryptoEngine,
                    partFile = partFile,
                    journalFile = journalFile,
                    receivedBitmap = bitmap,
                    storageDirectory = storageDirectory
                ).apply {
                    this.wireBytesReceived = wireBytes
                    this.fecRepairsCount = fecRepairs
                    this.crcRetransmissionsCount = crcRetrans
                    this.reconnectCount = reconnects
                }
            }
        }
    }
}

