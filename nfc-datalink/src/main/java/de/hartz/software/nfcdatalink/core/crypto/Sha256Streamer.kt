package de.hartz.software.nfcdatalink.core.crypto

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * Streaming SHA-256 calculator that processes files and streams of any size (including 1 GB+)
 * with a fixed 64 KiB buffer, avoiding heap allocations.
 */
object Sha256Streamer {
    private const val BUFFER_SIZE = 64 * 1024

    /**
     * Computes lowercase 64-character hex SHA-256 digest of an in-memory [ByteArray].
     */
    @JvmStatic
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return toHex(digest)
    }

    /**
     * Computes lowercase 64-character hex SHA-256 digest of a [File] using bounded streaming I/O.
     */
    @JvmStatic
    fun sha256Hex(file: File): String {
        FileInputStream(file).use { fis ->
            return sha256Hex(fis)
        }
    }

    /**
     * Computes lowercase 64-character hex SHA-256 digest of an [InputStream] without closing the caller's stream.
     */
    @JvmStatic
    fun sha256Hex(inputStream: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = inputStream.read(buffer)
            if (read < 0) break
            if (read > 0) {
                md.update(buffer, 0, read)
            }
        }
        return toHex(md.digest())
    }

    /**
     * Constant-time hex digest comparison to prevent timing side-channel leaks.
     */
    @JvmStatic
    fun constantTimeEquals(hexA: String, hexB: String): Boolean {
        val a = hexA.lowercase().toByteArray(Charsets.US_ASCII)
        val b = hexB.lowercase().toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(a, b)
    }

    @JvmStatic
    fun toHex(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    @JvmStatic
    fun fromHex(hex: String): ByteArray {
        val cleaned = hex.trim()
        require(cleaned.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(cleaned.length / 2) { i ->
            val hi = Character.digit(cleaned[i * 2], 16)
            val lo = Character.digit(cleaned[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character at index ${i * 2}" }
            ((hi shl 4) or lo).toByte()
        }
    }
}

