package de.hartz.software.nfcdatalink.core.model

import java.io.File
import java.util.UUID

/**
 * Immutable metadata descriptor exchanged during the NFC handshake before bulk data transfer begins.
 *
 * All fields are cryptographically bound into the HKDF session transcript and authenticated via
 * AES-256-GCM so neither size, format, application filter, nor SHA-256 digest can be tampered with.
 *
 * @property sessionId Unique 128-bit UUID identifier for the transfer session (used for reconnect/resume).
 * @property format Semantic [DataFormat] of the payload.
 * @property mimeType Specific MIME type (e.g. `"text/plain"`, `"image/png"`, `"application/vnd.myapp.packet"`).
 * @property totalBytes Exact total uncompressed payload size in bytes (supports multi-gigabyte values).
 * @property sha256Hex Lowercase hex-encoded SHA-256 digest of the complete uncompressed payload.
 * @property applicationId Originating application package/identifier for application-level filtering.
 * @property intentAction Optional custom intent action or route identifier for intent filtering.
 * @property fileName Optional sanitized file name when transferring [DataFormat.FILE].
 * @property customMetadata Optional key-value metadata headers supplied by the sender.
 */
data class PayloadDescriptor @JvmOverloads constructor(
    val sessionId: String = UUID.randomUUID().toString(),
    val format: DataFormat,
    val mimeType: String = format.defaultMimeType,
    val totalBytes: Long,
    val sha256Hex: String,
    val applicationId: String,
    val intentAction: String? = null,
    val fileName: String? = null,
    val customMetadata: Map<String, String> = emptyMap()
) {
    /**
     * Sanitized file name guaranteed to be free of path traversal sequences (`..`, `/`, `\`).
     */
    val safeFileName: String? = fileName?.let { sanitizeFileName(it) }

    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(totalBytes >= 0L) { "totalBytes must be non-negative, got $totalBytes" }
        require(sha256Hex.length == 64 && sha256Hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "sha256Hex must be a valid 64-character hexadecimal SHA-256 digest"
        }
        require(applicationId.isNotBlank()) { "applicationId must not be blank" }
    }

    companion object {
        private val UNSAFE_FILENAME_CHARS = Regex("[^a-zA-Z0-9._-]")

        /**
         * Sanitizes an untrusted filename from a remote peer to prevent path traversal attacks.
         */
        @JvmStatic
        fun sanitizeFileName(rawName: String): String {
            val baseName = File(rawName.replace('\\', '/')).name
            val cleaned = baseName.replace(UNSAFE_FILENAME_CHARS, "_").trim('.')
            return cleaned.ifEmpty { "nfc_payload.bin" }.take(128)
        }
    }
}

