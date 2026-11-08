package de.hartz.software.nfcdatalink.core.model

import java.io.File

/**
 * Role of the local device in an NFC transfer session.
 */
enum class TransferRole {
    SENDER,
    RECEIVER
}

/**
 * Real-time telemetry snapshot emitted during an active or paused NFC transfer.
 */
data class TransferTelemetry(
    val sessionId: String,
    val role: TransferRole,
    val descriptor: PayloadDescriptor,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val chunksCompleted: Int,
    val totalChunks: Int,
    val negotiatedChunkBytes: Int,
    val extendedApduActive: Boolean,
    val throughputBytesPerSec: Long,
    val estimatedRemainingMs: Long,
    val compressionRatio: Float,
    val fecRepairsCount: Int,
    val crcRetransmissionsCount: Int,
    val reconnectCount: Int,
    val encrypted: Boolean
) {
    /** Progress fraction in `0.0f..1.0f`. */
    val progressFraction: Float
        get() = when {
            totalBytes <= 0L -> if (chunksCompleted >= totalChunks) 1.0f else 0.0f
            else -> (bytesTransferred.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0.0f, 1.0f)
        }

    /** Progress percentage in `0..100`. */
    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)
}

/**
 * Final verified result of a completed NFC transfer.
 *
 * For small payloads (`PLAIN_TEXT`, `UTF8_JSON`, small `BINARY`), helper methods [asText] and
 * [asByteArray] provide convenient access. For huge payloads (e.g. 1 GB `FILE` or `STREAM`),
 * read directly from [payloadFile] or [openInputStream] to avoid loading gigabytes into heap memory.
 */
data class TransferResult(
    val descriptor: PayloadDescriptor,
    val role: TransferRole,
    val payloadFile: File,
    val telemetry: TransferTelemetry,
    val durationMs: Long
) {
    /**
     * Reads the payload as a UTF-8 string. Intended for [DataFormat.PLAIN_TEXT] and [DataFormat.UTF8_JSON]
     * payloads under 32 MiB.
     */
    fun asText(): String {
        check(descriptor.totalBytes <= MAX_IN_MEMORY_BYTES) {
            "Payload is ${descriptor.totalBytes} bytes (> $MAX_IN_MEMORY_BYTES); stream from payloadFile instead of loading into RAM"
        }
        return payloadFile.readText(Charsets.UTF_8)
    }

    /**
     * Reads the payload as an in-memory [ByteArray]. Intended for payloads under 32 MiB.
     */
    fun asByteArray(): ByteArray {
        check(descriptor.totalBytes <= MAX_IN_MEMORY_BYTES) {
            "Payload is ${descriptor.totalBytes} bytes (> $MAX_IN_MEMORY_BYTES); stream from payloadFile instead of loading into RAM"
        }
        return payloadFile.readBytes()
    }

    companion object {
        const val MAX_IN_MEMORY_BYTES: Long = 32L * 1024L * 1024L
    }
}

/**
 * State machine representing the lifecycle of an NFC transfer session.
 */
sealed class TransferState {
    /** No active transfer or receiver expectation armed. */
    object Idle : TransferState()

    /** Armed and waiting for another NFC device to enter the RF field. */
    data class WaitingForPeer(
        val role: TransferRole,
        val descriptor: PayloadDescriptor? = null,
        val expectation: ReceiveExpectation? = null
    ) : TransferState()

    /** Devices are in the RF field and negotiating protocol version, ECDH keys, MTU, and filters. */
    data class Handshaking(
        val role: TransferRole,
        val sessionId: String? = null
    ) : TransferState()

    /** Actively streaming encrypted, compressed, FEC-protected chunks over NFC. */
    data class Transferring(
        val telemetry: TransferTelemetry
    ) : TransferState()

    /**
     * Physical NFC link was interrupted (devices moved apart), but the session checkpoint is saved.
     * Bringing the devices back together at any time automatically resumes from the last acknowledged chunk.
     */
    data class PausedWaitingReconnect(
        val telemetry: TransferTelemetry,
        val reason: String
    ) : TransferState()

    /** All chunks transferred; verifying full-stream SHA-256 cryptographic digest. */
    data class VerifyingIntegrity(
        val telemetry: TransferTelemetry
    ) : TransferState()

    /** Transfer finished and full-payload SHA-256 integrity is verified. */
    data class Completed(
        val result: TransferResult
    ) : TransferState()

    /** Handshake was cleanly rejected because the peer's payload did not match [ReceiveExpectation]. */
    data class RejectedByFilter(
        val descriptor: PayloadDescriptor?,
        val reason: RejectionReason,
        val message: String
    ) : TransferState()

    /** Unrecoverable protocol or security error occurred. */
    data class Failed(
        val error: NfcTransferException,
        val canRetryOrResume: Boolean
    ) : TransferState()
}

