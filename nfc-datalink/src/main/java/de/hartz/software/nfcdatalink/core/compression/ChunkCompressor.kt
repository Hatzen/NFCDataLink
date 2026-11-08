package de.hartz.software.nfcdatalink.core.compression

import de.hartz.software.nfcdatalink.core.model.CompressionMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Adaptive, zip-bomb-safe chunk compressor and decompressor for NFC transport.
 */
object ChunkCompressor {

    data class CompressedChunk(
        val payload: ByteArray,
        val isCompressed: Boolean,
        val effectiveMode: CompressionMode
    )

    /**
     * Compresses [raw] according to [mode].
     *
     * When [mode] is [CompressionMode.AUTO] (or when compression does not reduce size),
     * returns the raw bytes with `isCompressed = false` so incompressible binary chunks
     * never suffer expansion overhead.
     */
    @JvmStatic
    fun compress(raw: ByteArray, mode: CompressionMode): CompressedChunk {
        if (mode == CompressionMode.NONE || raw.size < 32) {
            return CompressedChunk(raw, isCompressed = false, effectiveMode = CompressionMode.NONE)
        }

        val targetMode = if (mode == CompressionMode.AUTO) CompressionMode.DEFLATE_FAST else mode
        val compressed = when (targetMode) {
            CompressionMode.DEFLATE_FAST -> deflate(raw, Deflater.BEST_SPEED)
            CompressionMode.DEFLATE_MAX -> deflate(raw, Deflater.BEST_COMPRESSION)
            CompressionMode.GZIP -> gzip(raw)
            else -> raw
        }

        return if (compressed.size < raw.size) {
            CompressedChunk(compressed, isCompressed = true, effectiveMode = targetMode)
        } else {
            CompressedChunk(raw, isCompressed = false, effectiveMode = CompressionMode.NONE)
        }
    }

    /**
     * Decompresses [data] using [mode], strictly enforcing [maxDecompressedBytes] to prevent
     * decompression bomb (zip-bomb) memory exhaustion attacks.
     */
    @JvmStatic
    fun decompress(
        data: ByteArray,
        isCompressed: Boolean,
        mode: CompressionMode,
        maxDecompressedBytes: Int
    ): ByteArray {
        require(maxDecompressedBytes in 0..MAX_ALLOWED_CHUNK_BYTES) {
            "maxDecompressedBytes $maxDecompressedBytes out of safe bounds"
        }
        if (!isCompressed || mode == CompressionMode.NONE) {
            require(data.size <= maxDecompressedBytes) {
                "Uncompressed chunk size ${data.size} exceeds maxDecompressedBytes $maxDecompressedBytes"
            }
            return data
        }

        val bais = ByteArrayInputStream(data)
        val input = when (mode) {
            CompressionMode.GZIP -> GZIPInputStream(bais)
            CompressionMode.DEFLATE_FAST,
            CompressionMode.DEFLATE_MAX,
            CompressionMode.AUTO -> InflaterInputStream(bais, Inflater(true))
            CompressionMode.NONE -> bais
        }

        input.use { stream ->
            val out = ByteArrayOutputStream(minOf(maxDecompressedBytes, maxOf(64, data.size * 2)))
            val buffer = ByteArray(4096)
            var totalRead = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                totalRead += read
                if (totalRead > maxDecompressedBytes) {
                    throw SecurityException(
                        "Decompression exceeded declared limit of $maxDecompressedBytes bytes (zip-bomb defense)"
                    )
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun deflate(raw: ByteArray, level: Int): ByteArray {
        val deflater = Deflater(level, true)
        return try {
            val baos = ByteArrayOutputStream(raw.size)
            DeflaterOutputStream(baos, deflater).use { it.write(raw) }
            baos.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun gzip(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(raw.size)
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }

    private const val MAX_ALLOWED_CHUNK_BYTES = 128 * 1024 // 128 KiB hard ceiling per single chunk
}

