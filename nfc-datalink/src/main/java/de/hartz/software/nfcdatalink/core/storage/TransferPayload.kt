package de.hartz.software.nfcdatalink.core.storage

import de.hartz.software.nfcdatalink.core.crypto.Sha256Streamer
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.PayloadDescriptor
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/**
 * Random-access chunk reader abstraction enabling `NFCDataLink` to transmit payloads from
 * a few bytes up to multiple gigabytes (1 GB+) with O(1) memory footprint and random-access
 * seek support for instant reconnection and selective retransmission.
 */
fun interface RandomAccessChunkSource {
    /**
     * Reads [length] bytes starting at [offset] from the underlying payload.
     */
    fun readSlice(offset: Long, length: Int): ByteArray
}

/**
 * Encapsulates an outgoing payload and its [PayloadDescriptor] for transmission over NFC.
 *
 * Factory methods are provided for plain text, UTF-8 JSON, raw binary byte arrays, large disk
 * [File]s (1 GB+ supported via [RandomAccessFile] without heap loading), [InputStream]s, and
 * procedural [RandomAccessChunkSource]s.
 */
class TransferPayload(
    val descriptor: PayloadDescriptor,
    private val chunkSource: RandomAccessChunkSource,
    val backingFile: File? = null
) {
    /**
     * Reads the chunk at [chunkIndex] given the negotiated [chunkSize].
     */
    fun readChunk(chunkIndex: Int, chunkSize: Int): ByteArray {
        require(chunkIndex >= 0 && chunkSize > 0) {
            "Invalid chunkIndex=$chunkIndex or chunkSize=$chunkSize"
        }
        if (descriptor.totalBytes == 0L) {
            return ByteArray(0)
        }
        val offset = chunkIndex.toLong() * chunkSize.toLong()
        require(offset < descriptor.totalBytes) {
            "Chunk offset $offset is beyond payload size ${descriptor.totalBytes}"
        }
        val length = minOf(chunkSize.toLong(), descriptor.totalBytes - offset).toInt()
        return chunkSource.readSlice(offset, length)
    }

    /**
     * Total number of chunks required to transfer [descriptor.totalBytes] at [chunkSize].
     */
    fun totalChunks(chunkSize: Int): Int {
        require(chunkSize > 0) { "chunkSize must be > 0" }
        if (descriptor.totalBytes == 0L) return 1
        val count = (descriptor.totalBytes + chunkSize.toLong() - 1L) / chunkSize.toLong()
        require(count <= Int.MAX_VALUE) { "Payload requires too many chunks for chunkSize=$chunkSize" }
        return count.toInt()
    }

    companion object {
        /**
         * Creates a [TransferPayload] from a UTF-8 [String].
         */
        @JvmStatic
        @JvmOverloads
        fun fromText(
            text: String,
            applicationId: String = TransferConfig.DEFAULT_APPLICATION_ID,
            intentAction: String? = null,
            customMetadata: Map<String, String> = emptyMap(),
            sessionId: String = UUID.randomUUID().toString()
        ): TransferPayload {
            val bytes = text.toByteArray(Charsets.UTF_8)
            return fromBytes(
                bytes = bytes,
                format = DataFormat.PLAIN_TEXT,
                mimeType = DataFormat.PLAIN_TEXT.defaultMimeType,
                applicationId = applicationId,
                intentAction = intentAction,
                customMetadata = customMetadata,
                sessionId = sessionId
            )
        }

        /**
         * Creates a [TransferPayload] from a UTF-8 JSON [String].
         */
        @JvmStatic
        @JvmOverloads
        fun fromJson(
            json: String,
            applicationId: String = TransferConfig.DEFAULT_APPLICATION_ID,
            intentAction: String? = null,
            customMetadata: Map<String, String> = emptyMap(),
            sessionId: String = UUID.randomUUID().toString()
        ): TransferPayload {
            val bytes = json.toByteArray(Charsets.UTF_8)
            return fromBytes(
                bytes = bytes,
                format = DataFormat.UTF8_JSON,
                mimeType = DataFormat.UTF8_JSON.defaultMimeType,
                applicationId = applicationId,
                intentAction = intentAction,
                customMetadata = customMetadata,
                sessionId = sessionId
            )
        }

        /**
         * Creates a [TransferPayload] from an in-memory [ByteArray].
         */
        @JvmStatic
        @JvmOverloads
        fun fromBytes(
            bytes: ByteArray,
            format: DataFormat = DataFormat.BINARY,
            mimeType: String = format.defaultMimeType,
            applicationId: String = TransferConfig.DEFAULT_APPLICATION_ID,
            intentAction: String? = null,
            fileName: String? = null,
            customMetadata: Map<String, String> = emptyMap(),
            sessionId: String = UUID.randomUUID().toString()
        ): TransferPayload {
            val copy = bytes.copyOf()
            val sha256 = Sha256Streamer.sha256Hex(copy)
            val descriptor = PayloadDescriptor(
                sessionId = sessionId,
                format = format,
                mimeType = mimeType,
                totalBytes = copy.size.toLong(),
                sha256Hex = sha256,
                applicationId = applicationId,
                intentAction = intentAction,
                fileName = fileName,
                customMetadata = customMetadata
            )
            return TransferPayload(
                descriptor = descriptor,
                chunkSource = RandomAccessChunkSource { offset, length ->
                    copy.copyOfRange(offset.toInt(), offset.toInt() + length)
                }
            )
        }

        /**
         * Creates a [TransferPayload] backed by a disk [File] of any size (including 1 GB+).
         *
         * Computes the SHA-256 digest using a 64 KiB streaming buffer and reads individual
         * chunks on demand via [RandomAccessFile], keeping heap usage flat regardless of file size.
         */
        @JvmStatic
        @JvmOverloads
        fun fromFile(
            file: File,
            format: DataFormat = DataFormat.FILE,
            mimeType: String = format.defaultMimeType,
            applicationId: String = TransferConfig.DEFAULT_APPLICATION_ID,
            intentAction: String? = null,
            customMetadata: Map<String, String> = emptyMap(),
            sessionId: String = UUID.randomUUID().toString()
        ): TransferPayload {
            require(file.exists() && file.isFile) { "Payload file does not exist: ${file.absolutePath}" }
            val totalBytes = file.length()
            val sha256 = Sha256Streamer.sha256Hex(file)
            val descriptor = PayloadDescriptor(
                sessionId = sessionId,
                format = format,
                mimeType = mimeType,
                totalBytes = totalBytes,
                sha256Hex = sha256,
                applicationId = applicationId,
                intentAction = intentAction,
                fileName = file.name,
                customMetadata = customMetadata
            )
            return TransferPayload(
                descriptor = descriptor,
                backingFile = file,
                chunkSource = RandomAccessChunkSource { offset, length ->
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(offset)
                        val buf = ByteArray(length)
                        raf.readFully(buf)
                        buf
                    }
                }
            )
        }

        /**
         * Creates a [TransferPayload] by spooling an arbitrary [InputStream] to a staging file
         * while computing its SHA-256 digest in a single streaming pass.
         */
        @JvmStatic
        @JvmOverloads
        fun fromStream(
            inputStream: InputStream,
            stagingDirectory: File,
            format: DataFormat = DataFormat.STREAM,
            mimeType: String = format.defaultMimeType,
            fileName: String? = null,
            applicationId: String = TransferConfig.DEFAULT_APPLICATION_ID,
            intentAction: String? = null,
            customMetadata: Map<String, String> = emptyMap(),
            sessionId: String = UUID.randomUUID().toString()
        ): TransferPayload {
            if (!stagingDirectory.exists()) {
                stagingDirectory.mkdirs()
            }
            val safeName = fileName?.let { PayloadDescriptor.sanitizeFileName(it) } ?: "stream_$sessionId.bin"
            val stagedFile = File(stagingDirectory, safeName)
            val md = MessageDigest.getInstance("SHA-256")
            var totalWritten = 0L
            FileOutputStream(stagedFile).use { fos ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = inputStream.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        fos.write(buffer, 0, read)
                        md.update(buffer, 0, read)
                        totalWritten += read
                    }
                }
                fos.fd.sync()
            }
            val sha256 = Sha256Streamer.toHex(md.digest())
            val descriptor = PayloadDescriptor(
                sessionId = sessionId,
                format = format,
                mimeType = mimeType,
                totalBytes = totalWritten,
                sha256Hex = sha256,
                applicationId = applicationId,
                intentAction = intentAction,
                fileName = safeName,
                customMetadata = customMetadata
            )
            return TransferPayload(
                descriptor = descriptor,
                backingFile = stagedFile,
                chunkSource = RandomAccessChunkSource { offset, length ->
                    RandomAccessFile(stagedFile, "r").use { raf ->
                        raf.seek(offset)
                        val buf = ByteArray(length)
                        raf.readFully(buf)
                        buf
                    }
                }
            )
        }
    }
}

