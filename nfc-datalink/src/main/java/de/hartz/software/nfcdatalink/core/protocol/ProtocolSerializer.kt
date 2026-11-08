package de.hartz.software.nfcdatalink.core.protocol

import de.hartz.software.nfcdatalink.core.fec.Crc32c
import de.hartz.software.nfcdatalink.core.fec.ReedSolomonCodec
import de.hartz.software.nfcdatalink.core.model.CompressionMode
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.FecLevel
import de.hartz.software.nfcdatalink.core.model.PayloadDescriptor
import de.hartz.software.nfcdatalink.core.model.RejectionReason
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Deterministic binary serializer and deserializer for all `NFCDataLink` wire messages.
 *
 * Every frame includes bounds validation and a CRC-32C checksum (plus optional Reed-Solomon
 * Forward Error Correction on chunk frames).
 */
internal object ProtocolSerializer {

    data class SelectAidBanner(
        val protocolVersion: Byte,
        val extendedApduSupported: Boolean,
        val maxApduBytes: Int
    )

    fun encodeSelectBanner(banner: SelectAidBanner): ByteArray {
        val baos = ByteArrayOutputStream(16)
        DataOutputStream(baos).use { out ->
            out.writeByte(banner.protocolVersion.toInt())
            out.writeBoolean(banner.extendedApduSupported)
            out.writeInt(banner.maxApduBytes)
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeSelectBanner(bytes: ByteArray): SelectAidBanner {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            return SelectAidBanner(
                protocolVersion = input.readByte(),
                extendedApduSupported = input.readBoolean(),
                maxApduBytes = input.readInt()
            )
        }
    }

    data class HandshakeInitFrame(
        val protocolVersion: Byte,
        val descriptor: PayloadDescriptor,
        val proposedChunkSize: Int,
        val compressionMode: CompressionMode,
        val fecLevel: FecLevel,
        val encryptionEnabled: Boolean,
        val senderPublicKeyBytes: ByteArray
    )

    fun encodeHandshakeInit(frame: HandshakeInitFrame): ByteArray {
        val baos = ByteArrayOutputStream(256)
        DataOutputStream(baos).use { out ->
            out.writeByte(frame.protocolVersion.toInt())
            writeDescriptor(out, frame.descriptor)
            out.writeInt(frame.proposedChunkSize)
            out.writeByte(frame.compressionMode.wireCode.toInt())
            out.writeByte(frame.fecLevel.wireCode.toInt())
            out.writeBoolean(frame.encryptionEnabled)
            out.writeInt(frame.senderPublicKeyBytes.size)
            out.write(frame.senderPublicKeyBytes)
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeHandshakeInit(bytes: ByteArray): HandshakeInitFrame {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            val version = input.readByte()
            val descriptor = readDescriptor(input)
            val proposedChunkSize = input.readInt()
            val compressionMode = CompressionMode.fromWireCode(input.readByte())
            val fecLevel = FecLevel.fromWireCode(input.readByte())
            val encryptionEnabled = input.readBoolean()
            val keyLen = input.readInt()
            require(keyLen in 0..512) { "Invalid senderPublicKeyBytes length: $keyLen" }
            val keyBytes = ByteArray(keyLen)
            input.readFully(keyBytes)
            return HandshakeInitFrame(
                protocolVersion = version,
                descriptor = descriptor,
                proposedChunkSize = proposedChunkSize,
                compressionMode = compressionMode,
                fecLevel = fecLevel,
                encryptionEnabled = encryptionEnabled,
                senderPublicKeyBytes = keyBytes
            )
        }
    }

    data class HandshakeAcceptFrame(
        val negotiatedChunkSize: Int,
        val totalChunks: Int,
        val receiverPublicKeyBytes: ByteArray,
        val sessionMac: ByteArray
    )

    fun encodeHandshakeAccept(frame: HandshakeAcceptFrame): ByteArray {
        val baos = ByteArrayOutputStream(160)
        DataOutputStream(baos).use { out ->
            out.writeInt(frame.negotiatedChunkSize)
            out.writeInt(frame.totalChunks)
            out.writeInt(frame.receiverPublicKeyBytes.size)
            out.write(frame.receiverPublicKeyBytes)
            out.writeInt(frame.sessionMac.size)
            out.write(frame.sessionMac)
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeHandshakeAccept(bytes: ByteArray): HandshakeAcceptFrame {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            val chunkSize = input.readInt()
            val totalChunks = input.readInt()
            val keyLen = input.readInt()
            require(keyLen in 0..512) { "Invalid receiverPublicKeyBytes length: $keyLen" }
            val keyBytes = ByteArray(keyLen)
            input.readFully(keyBytes)
            val macLen = input.readInt()
            require(macLen in 0..64) { "Invalid sessionMac length: $macLen" }
            val macBytes = ByteArray(macLen)
            input.readFully(macBytes)
            return HandshakeAcceptFrame(
                negotiatedChunkSize = chunkSize,
                totalChunks = totalChunks,
                receiverPublicKeyBytes = keyBytes,
                sessionMac = macBytes
            )
        }
    }

    data class HandshakeRejectFrame(
        val reason: RejectionReason,
        val message: String
    )

    fun encodeHandshakeReject(frame: HandshakeRejectFrame): ByteArray {
        val baos = ByteArrayOutputStream(128)
        DataOutputStream(baos).use { out ->
            out.writeByte(frame.reason.wireCode.toInt())
            out.writeUTF(frame.message.take(256))
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeHandshakeReject(bytes: ByteArray): HandshakeRejectFrame {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            return HandshakeRejectFrame(
                reason = RejectionReason.fromWireCode(input.readByte()),
                message = input.readUTF()
            )
        }
    }

    data class ResumeRequestFrame(
        val sessionId: String,
        val challengeNonce: Long,
        val resumeMac: ByteArray
    )

    fun encodeResumeRequest(frame: ResumeRequestFrame): ByteArray {
        val baos = ByteArrayOutputStream(96)
        DataOutputStream(baos).use { out ->
            out.writeUTF(frame.sessionId)
            out.writeLong(frame.challengeNonce)
            out.writeInt(frame.resumeMac.size)
            out.write(frame.resumeMac)
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeResumeRequest(bytes: ByteArray): ResumeRequestFrame {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            val sessionId = input.readUTF()
            val nonce = input.readLong()
            val macLen = input.readInt()
            require(macLen in 0..64) { "Invalid resumeMac length: $macLen" }
            val mac = ByteArray(macLen)
            input.readFully(mac)
            return ResumeRequestFrame(sessionId, nonce, mac)
        }
    }

    data class ResumeResponseFrame(
        val sessionId: String,
        val nextMissingChunkIndex: Int,
        val chunksCompleted: Int,
        val bytesCompleted: Long,
        val responseMac: ByteArray
    )

    fun encodeResumeResponse(frame: ResumeResponseFrame): ByteArray {
        val baos = ByteArrayOutputStream(96)
        DataOutputStream(baos).use { out ->
            out.writeUTF(frame.sessionId)
            out.writeInt(frame.nextMissingChunkIndex)
            out.writeInt(frame.chunksCompleted)
            out.writeLong(frame.bytesCompleted)
            out.writeInt(frame.responseMac.size)
            out.write(frame.responseMac)
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeResumeResponse(bytes: ByteArray): ResumeResponseFrame {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            val sessionId = input.readUTF()
            val nextMissing = input.readInt()
            val chunksDone = input.readInt()
            val bytesDone = input.readLong()
            val macLen = input.readInt()
            require(macLen in 0..64) { "Invalid responseMac length: $macLen" }
            val mac = ByteArray(macLen)
            input.readFully(mac)
            return ResumeResponseFrame(sessionId, nextMissing, chunksDone, bytesDone, mac)
        }
    }

    data class ChunkWireEnvelope(
        val chunkIndex: Int,
        val attempt: Int,
        val uncompressedLength: Int,
        val isCompressed: Boolean,
        val compressionMode: CompressionMode,
        val payloadBytes: ByteArray
    )

    data class DecodedChunkEnvelope(
        val envelope: ChunkWireEnvelope,
        val fecRepairedBytes: Int
    )

    /**
     * Wraps [envelope] with an inner CRC-32C checksum and encodes it with Reed-Solomon FEC
     * according to [fecLevel].
     */
    fun encodeChunkFrame(envelope: ChunkWireEnvelope, fecLevel: FecLevel): ByteArray {
        val innerBaos = ByteArrayOutputStream(envelope.payloadBytes.size + 24)
        DataOutputStream(innerBaos).use { out ->
            out.writeInt(envelope.chunkIndex)
            out.writeShort(envelope.attempt)
            out.writeInt(envelope.uncompressedLength)
            out.writeBoolean(envelope.isCompressed)
            out.writeByte(envelope.compressionMode.wireCode.toInt())
            out.writeInt(envelope.payloadBytes.size)
            out.write(envelope.payloadBytes)
        }
        val innerWithCrc = appendCrc32c(innerBaos.toByteArray())
        val fecEncoded = ReedSolomonCodec.encodeChunk(innerWithCrc, fecLevel)

        // Outer header: fecLevel (1B) + innerWithCrc.size (4B) + headerCrc (4B) + fecEncoded
        val header = ByteArray(5)
        header[0] = fecLevel.wireCode
        header[1] = ((innerWithCrc.size ushr 24) and 0xFF).toByte()
        header[2] = ((innerWithCrc.size ushr 16) and 0xFF).toByte()
        header[3] = ((innerWithCrc.size ushr 8) and 0xFF).toByte()
        header[4] = (innerWithCrc.size and 0xFF).toByte()
        val headerWithCrc = appendCrc32c(header) // 9 bytes

        val out = ByteArray(headerWithCrc.size + fecEncoded.size)
        System.arraycopy(headerWithCrc, 0, out, 0, headerWithCrc.size)
        System.arraycopy(fecEncoded, 0, out, headerWithCrc.size, fecEncoded.size)
        return out
    }

    /**
     * Decodes a chunk frame, running Reed-Solomon GF(256) Forward Error Correction to repair
     * corrupted bytes in-place before verifying the inner CRC-32C checksum.
     */
    fun decodeChunkFrame(wireBytes: ByteArray): DecodedChunkEnvelope {
        require(wireBytes.size > 9) { "Chunk wire frame too short: ${wireBytes.size}" }
        val header = verifyAndStripCrc32c(wireBytes.copyOfRange(0, 9))
        val fecLevel = FecLevel.fromWireCode(header[0])
        val expectedInnerSize = ((header[1].toInt() and 0xFF) shl 24) or
            ((header[2].toInt() and 0xFF) shl 16) or
            ((header[3].toInt() and 0xFF) shl 8) or
            (header[4].toInt() and 0xFF)
        require(expectedInnerSize in 16..(256 * 1024)) {
            "Invalid expectedInnerSize: $expectedInnerSize"
        }

        val fecBody = wireBytes.copyOfRange(9, wireBytes.size)
        val fecDecoded = ReedSolomonCodec.decodeChunk(fecBody, expectedInnerSize, fecLevel)
        val verifiedInner = verifyAndStripCrc32c(fecDecoded.data)

        DataInputStream(ByteArrayInputStream(verifiedInner)).use { input ->
            val chunkIndex = input.readInt()
            val attempt = input.readShort().toInt()
            val uncompressedLen = input.readInt()
            val isCompressed = input.readBoolean()
            val compMode = CompressionMode.fromWireCode(input.readByte())
            val payloadLen = input.readInt()
            require(payloadLen in 0..verifiedInner.size) { "Invalid chunk payloadLen: $payloadLen" }
            val payload = ByteArray(payloadLen)
            input.readFully(payload)
            return DecodedChunkEnvelope(
                envelope = ChunkWireEnvelope(
                    chunkIndex = chunkIndex,
                    attempt = attempt,
                    uncompressedLength = uncompressedLen,
                    isCompressed = isCompressed,
                    compressionMode = compMode,
                    payloadBytes = payload
                ),
                fecRepairedBytes = fecDecoded.repairedSymbolsCount
            )
        }
    }

    data class ChunkAckFrame(
        val acknowledgedChunkIndex: Int,
        val nextMissingChunkIndex: Int,
        val chunksCompleted: Int,
        val fecRepairedBytesInChunk: Int
    )

    fun encodeChunkAck(ack: ChunkAckFrame): ByteArray {
        val baos = ByteArrayOutputStream(20)
        DataOutputStream(baos).use { out ->
            out.writeInt(ack.acknowledgedChunkIndex)
            out.writeInt(ack.nextMissingChunkIndex)
            out.writeInt(ack.chunksCompleted)
            out.writeInt(ack.fecRepairedBytesInChunk)
        }
        return appendCrc32c(baos.toByteArray())
    }

    fun decodeChunkAck(bytes: ByteArray): ChunkAckFrame {
        val verified = verifyAndStripCrc32c(bytes)
        DataInputStream(ByteArrayInputStream(verified)).use { input ->
            return ChunkAckFrame(
                acknowledgedChunkIndex = input.readInt(),
                nextMissingChunkIndex = input.readInt(),
                chunksCompleted = input.readInt(),
                fecRepairedBytesInChunk = input.readInt()
            )
        }
    }

    fun buildChunkAssociatedData(
        sessionId: String,
        chunkIndex: Int,
        uncompressedLength: Int,
        isCompressed: Boolean,
        compressionMode: CompressionMode
    ): ByteArray {
        val baos = ByteArrayOutputStream(64)
        DataOutputStream(baos).use { out ->
            out.writeUTF(sessionId)
            out.writeInt(chunkIndex)
            out.writeInt(uncompressedLength)
            out.writeBoolean(isCompressed)
            out.writeByte(compressionMode.wireCode.toInt())
        }
        return baos.toByteArray()
    }

    private fun writeDescriptor(out: DataOutputStream, descriptor: PayloadDescriptor) {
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
    }

    private fun readDescriptor(input: DataInputStream): PayloadDescriptor {
        val sessionId = input.readUTF()
        val format = DataFormat.fromWireCode(input.readByte())
        val mimeType = input.readUTF()
        val totalBytes = input.readLong()
        val sha256Hex = input.readUTF()
        val applicationId = input.readUTF()
        val intentAction = if (input.readBoolean()) input.readUTF() else null
        val fileName = if (input.readBoolean()) input.readUTF() else null
        val metaSize = input.readInt()
        require(metaSize in 0..128) { "Metadata entries count $metaSize exceeds limit 128" }
        val metadata = mutableMapOf<String, String>()
        repeat(metaSize) {
            metadata[input.readUTF()] = input.readUTF()
        }
        return PayloadDescriptor(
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
    }

    fun appendCrc32c(data: ByteArray): ByteArray {
        val crc = Crc32c.compute(data)
        val out = ByteArray(data.size + 4)
        System.arraycopy(data, 0, out, 0, data.size)
        out[data.size] = ((crc ushr 24) and 0xFF).toByte()
        out[data.size + 1] = ((crc ushr 16) and 0xFF).toByte()
        out[data.size + 2] = ((crc ushr 8) and 0xFF).toByte()
        out[data.size + 3] = (crc and 0xFF).toByte()
        return out
    }

    fun verifyAndStripCrc32c(frameWithCrc: ByteArray): ByteArray {
        require(frameWithCrc.size >= 4) { "Frame too short for CRC-32C (${frameWithCrc.size} bytes)" }
        val payloadLen = frameWithCrc.size - 4
        val expectedCrc = ((frameWithCrc[payloadLen].toInt() and 0xFF) shl 24) or
            ((frameWithCrc[payloadLen + 1].toInt() and 0xFF) shl 16) or
            ((frameWithCrc[payloadLen + 2].toInt() and 0xFF) shl 8) or
            (frameWithCrc[payloadLen + 3].toInt() and 0xFF)
        val actualCrc = Crc32c.compute(frameWithCrc, 0, payloadLen)
        require(expectedCrc == actualCrc) {
            "CRC-32C checksum mismatch: expected 0x${expectedCrc.toUInt().toString(16)}, got 0x${actualCrc.toUInt().toString(16)}"
        }
        return frameWithCrc.copyOfRange(0, payloadLen)
    }
}

