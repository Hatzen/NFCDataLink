package de.hartz.software.nfcdatalink.core.model

/**
 * Structured exception hierarchy for NFCDataLink errors.
 */
open class NfcTransferException(
    val errorCode: ErrorCode,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause) {

    enum class ErrorCode {
        NFC_HARDWARE_UNAVAILABLE,
        NFC_DISABLED,
        PROTOCOL_VERSION_MISMATCH,
        HANDSHAKE_FAILED,
        SECURITY_AUTH_FAILED,
        FILTER_REJECTED,
        CORRUPTED_FRAME_UNRECOVERABLE,
        INTEGRITY_DIGEST_MISMATCH,
        STORAGE_IO_ERROR,
        LINK_INTERRUPTED,
        SESSION_NOT_FOUND,
        CANCELLED
    }
}

