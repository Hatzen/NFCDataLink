package de.hartz.software.nfcdatalink.core.model

/**
 * Compression strategy negotiated and applied per chunk during NFC transport.
 */
enum class CompressionMode(val wireCode: Byte) {
    /** No compression applied. */
    NONE(0x00),

    /** Fast Deflate compression (`Deflater.BEST_SPEED`). */
    DEFLATE_FAST(0x01),

    /** Maximum ratio Deflate compression (`Deflater.BEST_COMPRESSION`). */
    DEFLATE_MAX(0x02),

    /** Standard GZIP stream compression per chunk. */
    GZIP(0x03),

    /**
     * Smart adaptive compression: compresses each chunk with Deflate and transmits the compressed
     * representation only when it is strictly smaller than the raw chunk, preventing expansion on
     * pre-compressed or high-entropy binary data.
     */
    AUTO(0x04);

    companion object {
        @JvmStatic
        fun fromWireCode(code: Byte): CompressionMode {
            return values().firstOrNull { it.wireCode == code } ?: AUTO
        }
    }
}

/**
 * Forward Error Correction (FEC) strength using systematic Reed-Solomon coding over GF(256).
 *
 * Higher levels add more parity bytes per codeword block, enabling in-place repair of more
 * corrupted bytes per frame without needing an NFC retransmission round-trip.
 *
 * @property wireCode Protocol wire identifier.
 * @property parityBytes Number of Reed-Solomon parity symbols appended per codeword block (up to 255 bytes).
 * @property maxCorrectableBytes Maximum number of arbitrary byte corruptions repairable per block ($\lfloor \text{parityBytes} / 2 \rfloor$).
 */
enum class FecLevel(
    val wireCode: Byte,
    val parityBytes: Int
) {
    /** CRC-32C + AES-GCM detection only; relies on ARQ retransmission when a frame is corrupted. */
    NONE(0x00, 0),

    /** Appends 8 Reed-Solomon parity symbols per codeword block; repairs up to 4 corrupted bytes in-place. */
    LIGHT(0x01, 8),

    /** Appends 16 Reed-Solomon parity symbols per codeword block; repairs up to 8 corrupted bytes in-place. */
    MEDIUM(0x02, 16),

    /** Appends 32 Reed-Solomon parity symbols per codeword block; repairs up to 16 corrupted bytes in-place. */
    HIGH(0x03, 32);

    val maxCorrectableBytes: Int
        get() = parityBytes / 2

    companion object {
        @JvmStatic
        fun fromWireCode(code: Byte): FecLevel {
            return values().firstOrNull { it.wireCode == code } ?: MEDIUM
        }
    }
}

/**
 * Cryptographic security configuration for an NFC transfer link.
 *
 * @property encryptionEnabled Whether ephemeral ECDH (`secp256r1`) + `HKDF-SHA256` + `AES-256-GCM` encryption is active (default `true`).
 * @property sharedPassphrase Optional shared passphrase/PIN bound into the HKDF key derivation and handshake MAC to authenticate peers and prevent MITM.
 */
data class SecurityConfig @JvmOverloads constructor(
    val encryptionEnabled: Boolean = true,
    val sharedPassphrase: String? = null
)

/**
 * Master configuration for [de.hartz.software.nfcdatalink.core.NfcDataLink].
 *
 * @property aidHex ISO 7816-4 Application Identifier (AID) used for Host Card Emulation routing.
 * @property applicationId Host application package name sent in handshakes for application filtering.
 * @property compressionMode Payload compression strategy (default [CompressionMode.AUTO]).
 * @property fecLevel Reed-Solomon Forward Error Correction strength (default [FecLevel.MEDIUM]).
 * @property securityConfig Cryptographic configuration (default encrypted with ephemeral ECDH + AES-256-GCM).
 * @property preferredExtendedChunkBytes Preferred payload chunk size when Extended Length APDUs are supported by both devices.
 * @property fallbackShortChunkBytes Payload chunk size when limited to standard Short APDUs (<= 255 bytes total frame).
 * @property maxRetriesPerChunk Maximum ARQ retransmission attempts per chunk before pausing for reconnect.
 * @property isoDepTimeoutMs Transceive timeout in milliseconds configured on `IsoDep` connections.
 * @property extendedApduSupported Whether Host Card Emulation advertises extended APDU support (default `false` to ensure 100% universal compatibility across all Android HCE chipsets via ISO 7816-4 chaining).
 */
data class TransferConfig @JvmOverloads constructor(
    val aidHex: String = DEFAULT_AID_HEX,
    val applicationId: String = DEFAULT_APPLICATION_ID,
    val compressionMode: CompressionMode = CompressionMode.AUTO,
    val fecLevel: FecLevel = FecLevel.MEDIUM,
    val securityConfig: SecurityConfig = SecurityConfig(),
    val preferredExtendedChunkBytes: Int = 16_384,
    val fallbackShortChunkBytes: Int = 180,
    val maxRetriesPerChunk: Int = 6,
    val isoDepTimeoutMs: Int = 5_000,
    val extendedApduSupported: Boolean = false
) {
    init {
        require(aidHex.length in 10..32 && aidHex.length % 2 == 0 && aidHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "aidHex must be a valid hex string between 5 and 16 bytes (10..32 hex chars)"
        }
        require(preferredExtendedChunkBytes in 256..49_152) {
            "preferredExtendedChunkBytes must be between 256 and 49152 bytes"
        }
        require(fallbackShortChunkBytes in 32..200) {
            "fallbackShortChunkBytes must be between 32 and 200 bytes to fit inside a 255-byte Short APDU with GCM+FEC headers"
        }
        require(maxRetriesPerChunk >= 1) { "maxRetriesPerChunk must be >= 1" }
    }

    companion object {
        const val DEFAULT_AID_HEX = "F0010203040506"
        const val SECONDARY_AID_HEX = "F0394148148100"
        const val DEFAULT_APPLICATION_ID = "de.hartz.software.nfcdatalink"
    }
}

