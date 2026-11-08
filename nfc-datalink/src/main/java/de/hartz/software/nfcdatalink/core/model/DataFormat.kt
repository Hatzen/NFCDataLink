package de.hartz.software.nfcdatalink.core.model

/**
 * Defines the semantic format of data transferred over [de.hartz.software.nfcdatalink.core.NfcDataLink].
 *
 * Applications can filter incoming transfers by [DataFormat] via [ReceiveExpectation] and inspect
 * the format on received payloads.
 */
enum class DataFormat(
    val wireCode: Byte,
    val defaultMimeType: String
) {
    /** UTF-8 encoded human-readable text. */
    PLAIN_TEXT(0x01, "text/plain; charset=utf-8"),

    /** UTF-8 encoded structured JSON payload. */
    UTF8_JSON(0x02, "application/json; charset=utf-8"),

    /** Raw arbitrary byte array or binary structure. */
    BINARY(0x03, "application/octet-stream"),

    /** File-backed payload with filename metadata and random-access disk streaming (supports 1 GB+). */
    FILE(0x04, "application/octet-stream"),

    /** Continuous or large stream payload backed by chunked storage. */
    STREAM(0x05, "application/octet-stream"),

    /** Application-defined custom MIME format. */
    CUSTOM_MIME(0x06, "application/vnd.nfcdatalink.custom");

    companion object {
        /**
         * Resolves a [DataFormat] from its wire protocol byte code.
         *
         * @throws IllegalArgumentException if [code] is unknown.
         */
        @JvmStatic
        fun fromWireCode(code: Byte): DataFormat {
            return values().firstOrNull { it.wireCode == code }
                ?: throw IllegalArgumentException("Unknown DataFormat wire code: 0x${code.toString(16)}")
        }
    }
}

