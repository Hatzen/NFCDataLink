package de.hartz.software.nfcdatalink.core.crypto

import de.hartz.software.nfcdatalink.core.compression.ChunkCompressor
import de.hartz.software.nfcdatalink.core.model.CompressionMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
import kotlin.random.Random

class CryptoAndCompressionTest {

    @Test
    fun `ecdh key agreement and aes-256-gcm encryption round-trip succeeds`() {
        val senderKeys = NfcCryptoEngine.generateEphemeralKeyPair()
        val receiverKeys = NfcCryptoEngine.generateEphemeralKeyPair()
        val sessionId = "session-12345"

        val senderCrypto = NfcCryptoEngine.establishSession(
            localKeyPair = senderKeys,
            peerPublicKeyBytes = receiverKeys.public.encoded,
            senderPublicKeyBytes = senderKeys.public.encoded,
            receiverPublicKeyBytes = receiverKeys.public.encoded,
            sessionId = sessionId,
            sharedPassphrase = "correct-horse-battery-staple"
        )

        val receiverCrypto = NfcCryptoEngine.establishSession(
            localKeyPair = receiverKeys,
            peerPublicKeyBytes = senderKeys.public.encoded,
            senderPublicKeyBytes = senderKeys.public.encoded,
            receiverPublicKeyBytes = receiverKeys.public.encoded,
            sessionId = sessionId,
            sharedPassphrase = "correct-horse-battery-staple"
        )

        val plaintext = "Confidential NFC Payload Data".toByteArray(Charsets.UTF_8)
        val aad = "header-aad".toByteArray(Charsets.UTF_8)
        val ciphertext = senderCrypto.encryptChunk(plaintext, chunkIndex = 3, attempt = 0, associatedData = aad)
        val decrypted = receiverCrypto.decryptChunk(ciphertext, chunkIndex = 3, attempt = 0, associatedData = aad)

        assertArrayEquals(plaintext, decrypted)
    }

    @Test(expected = AEADBadTagException::class)
    fun `aes-256-gcm rejects tampered associated data`() {
        val senderKeys = NfcCryptoEngine.generateEphemeralKeyPair()
        val receiverKeys = NfcCryptoEngine.generateEphemeralKeyPair()

        val senderCrypto = NfcCryptoEngine.establishSession(
            localKeyPair = senderKeys,
            peerPublicKeyBytes = receiverKeys.public.encoded,
            senderPublicKeyBytes = senderKeys.public.encoded,
            receiverPublicKeyBytes = receiverKeys.public.encoded,
            sessionId = "sec-test",
            sharedPassphrase = null
        )
        val receiverCrypto = NfcCryptoEngine.establishSession(
            localKeyPair = receiverKeys,
            peerPublicKeyBytes = senderKeys.public.encoded,
            senderPublicKeyBytes = senderKeys.public.encoded,
            receiverPublicKeyBytes = receiverKeys.public.encoded,
            sessionId = "sec-test",
            sharedPassphrase = null
        )

        val ciphertext = senderCrypto.encryptChunk(
            plaintext = ByteArray(64) { 1 },
            chunkIndex = 0,
            attempt = 0,
            associatedData = byteArrayOf(1, 2, 3)
        )
        receiverCrypto.decryptChunk(
            ciphertextWithTag = ciphertext,
            chunkIndex = 0,
            attempt = 0,
            associatedData = byteArrayOf(1, 2, 4) // Tampered AAD
        )
    }

    @Test
    fun `adaptive compression shrinks repetitive data and skips incompressible data`() {
        val repetitive = "NFCDataLink_HighSpeed_Transfer_".repeat(200).toByteArray(Charsets.UTF_8)
        val compressed = ChunkCompressor.compress(repetitive, CompressionMode.AUTO)
        assertTrue(compressed.isCompressed)
        assertTrue(compressed.payload.size < repetitive.size / 4)

        val decompressed = ChunkCompressor.decompress(
            data = compressed.payload,
            isCompressed = compressed.isCompressed,
            mode = compressed.effectiveMode,
            maxDecompressedBytes = repetitive.size
        )
        assertArrayEquals(repetitive, decompressed)

        // Incompressible pseudo-random data must not expand in AUTO mode
        val randomBytes = Random(99).nextBytes(2048)
        val autoRandom = ChunkCompressor.compress(randomBytes, CompressionMode.AUTO)
        assertFalse(autoRandom.isCompressed)
        assertEquals(randomBytes.size, autoRandom.payload.size)
    }

    @Test(expected = SecurityException::class)
    fun `decompressor blocks zip bomb exceeding maxDecompressedBytes`() {
        val hugeZeros = ByteArray(16_384)
        val compressed = ChunkCompressor.compress(hugeZeros, CompressionMode.DEFLATE_MAX)
        assertTrue(compressed.isCompressed)
        // Declare maxDecompressedBytes = 512, whereas actual is 16,384
        ChunkCompressor.decompress(
            data = compressed.payload,
            isCompressed = true,
            mode = compressed.effectiveMode,
            maxDecompressedBytes = 512
        )
    }
}

