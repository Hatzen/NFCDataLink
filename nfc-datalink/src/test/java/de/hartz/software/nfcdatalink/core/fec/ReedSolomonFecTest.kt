package de.hartz.software.nfcdatalink.core.fec

import de.hartz.software.nfcdatalink.core.model.FecLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ReedSolomonFecTest {

    @Test
    fun `crc32c detects single bit flip and matches deterministic value`() {
        val data = "NFCDataLink-CRC32C-Verification-Payload".toByteArray(Charsets.UTF_8)
        val crc1 = Crc32c.compute(data)
        val crc2 = Crc32c.compute(data)
        assertEquals(crc1, crc2)

        val mutated = data.copyOf()
        mutated[7] = (mutated[7].toInt() xor 0x01).toByte()
        val crcMutated = Crc32c.compute(mutated)
        assertTrue(crc1 != crcMutated)
    }

    @Test
    fun `galois field multiplicative inverse holds for all non-zero elements`() {
        for (a in 1..255) {
            val inv = GaloisField256.inverse(a)
            assertEquals(1, GaloisField256.multiply(a, inv))
        }
    }

    @Test
    fun `reed solomon repairs up to maxCorrectableBytes in single block`() {
        val original = ByteArray(180) { idx -> (idx * 37 + 13).toByte() }
        for (level in listOf(FecLevel.LIGHT, FecLevel.MEDIUM, FecLevel.HIGH)) {
            val encoded = ReedSolomonCodec.encodeChunk(original, level)
            val maxErrors = level.maxCorrectableBytes

            // Corrupt `maxErrors` distinct positions
            val corrupted = encoded.copyOf()
            for (e in 0 until maxErrors) {
                val pos = (e * 11) % corrupted.size
                corrupted[pos] = (corrupted[pos].toInt() xor (0x35 + e)).toByte()
            }

            val decoded = ReedSolomonCodec.decodeChunk(corrupted, original.size, level)
            assertArrayEquals("Failed for FEC level $level", original, decoded.data)
            assertEquals(maxErrors, decoded.repairedSymbolsCount)
        }
    }

    @Test
    fun `reed solomon interleaved chunk repairs contiguous burst corruption`() {
        val rng = Random(42)
        val original = rng.nextBytes(4096) // Spans ~19 interleaved RS blocks at MEDIUM (16 parity bytes)
        val encoded = ReedSolomonCodec.encodeChunk(original, FecLevel.MEDIUM)

        // Corrupt 64 consecutive bytes on the wire (spreads ~3-4 bytes per interleaved block, well within 8-byte limit per block)
        val corrupted = encoded.copyOf()
        for (i in 500 until 564) {
            corrupted[i] = (corrupted[i].toInt() xor 0xFF).toByte()
        }

        val decoded = ReedSolomonCodec.decodeChunk(corrupted, original.size, FecLevel.MEDIUM)
        assertArrayEquals(original, decoded.data)
        assertTrue(decoded.repairedSymbolsCount >= 60)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `reed solomon throws when corruption exceeds capacity`() {
        val original = ByteArray(100) { it.toByte() }
        val encoded = ReedSolomonCodec.encodeChunk(original, FecLevel.LIGHT) // max 4 errors
        val corrupted = encoded.copyOf()
        for (i in 0 until 20) {
            corrupted[i] = (corrupted[i].toInt() xor 0xAA).toByte()
        }
        ReedSolomonCodec.decodeChunk(corrupted, original.size, FecLevel.LIGHT)
    }
}

