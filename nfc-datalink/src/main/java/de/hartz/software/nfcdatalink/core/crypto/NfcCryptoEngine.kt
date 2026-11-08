package de.hartz.software.nfcdatalink.core.crypto

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Production cryptographic engine providing:
 * - Ephemeral ECDH (`secp256r1`) key agreement
 * - RFC 5869 `HKDF-SHA256` key derivation bound to session context & optional shared passphrase
 * - `AES-256-GCM` authenticated encryption with 128-bit authentication tags and non-repeating 96-bit nonces
 * - `HMAC-SHA256` session resumption authentication tokens (allowing safe reconnects without re-transferring data)
 */
class NfcCryptoEngine(
    private val aesKeyBytes: ByteArray,
    private val ivSalt: ByteArray,
    private val resumeMacKeyBytes: ByteArray
) {
    init {
        require(aesKeyBytes.size == 32) { "AES-256 key must be 32 bytes" }
        require(ivSalt.size == 12) { "GCM IV salt must be 12 bytes" }
        require(resumeMacKeyBytes.size == 32) { "Resume MAC key must be 32 bytes" }
    }

    /**
     * Encrypts [plaintext] for the given [chunkIndex] and [attempt] counter, binding [associatedData]
     * (such as session ID, chunk index, and flags) into the AES-256-GCM authentication tag.
     */
    fun encryptChunk(
        plaintext: ByteArray,
        chunkIndex: Int,
        attempt: Int,
        associatedData: ByteArray
    ): ByteArray {
        val nonce = deriveChunkNonce(chunkIndex, attempt)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val keySpec = SecretKeySpec(aesKeyBytes, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_BITS, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        if (associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }
        return cipher.doFinal(plaintext)
    }

    /**
     * Decrypts and verifies [ciphertextWithTag] for [chunkIndex] and [attempt] with [associatedData].
     *
     * @throws javax.crypto.AEADBadTagException if any byte of ciphertext, header AAD, or tag was tampered with.
     */
    fun decryptChunk(
        ciphertextWithTag: ByteArray,
        chunkIndex: Int,
        attempt: Int,
        associatedData: ByteArray
    ): ByteArray {
        val nonce = deriveChunkNonce(chunkIndex, attempt)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val keySpec = SecretKeySpec(aesKeyBytes, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_BITS, nonce)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
        if (associatedData.isNotEmpty()) {
            cipher.updateAAD(associatedData)
        }
        return cipher.doFinal(ciphertextWithTag)
    }

    /**
     * Computes a 32-byte HMAC-SHA256 authentication token used to authenticate handshake completion
     * and fast session resume (`INS_RESUME_SESSION`) after an NFC link interruption.
     */
    fun computeSessionMac(contextBytes: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(resumeMacKeyBytes, HMAC_SHA256))
        return mac.doFinal(contextBytes)
    }

    /**
     * Verifies a peer's 32-byte HMAC-SHA256 authentication token in constant time.
     */
    fun verifySessionMac(contextBytes: ByteArray, expectedMac: ByteArray): Boolean {
        val computed = computeSessionMac(contextBytes)
        return MessageDigest.isEqual(computed, expectedMac)
    }

    /**
     * Exports key material for persisting in a local private session checkpoint so interrupted
     * transfers can resume seamlessly.
     */
    internal fun exportKeyMaterial(): ByteArray {
        return ByteBuffer.allocate(32 + 12 + 32)
            .put(aesKeyBytes)
            .put(ivSalt)
            .put(resumeMacKeyBytes)
            .array()
    }

    private fun deriveChunkNonce(chunkIndex: Int, attempt: Int): ByteArray {
        val nonce = ivSalt.copyOf()
        val counterBuf = ByteBuffer.allocate(12)
            .putInt(0x4E464344) // "NFCD" domain separator
            .putInt(chunkIndex)
            .putInt(attempt)
            .array()
        for (i in 0 until 12) {
            nonce[i] = (nonce[i].toInt() xor counterBuf[i].toInt()).toByte()
        }
        return nonce
    }

    companion object {
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val HMAC_SHA256 = "HmacSHA256"
        private const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = 16
        private val secureRandom = SecureRandom()

        /**
         * Generates a fresh ephemeral ECDH (`secp256r1`) key pair.
         */
        @JvmStatic
        fun generateEphemeralKeyPair(): KeyPair {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            return kpg.generateKeyPair()
        }

        /**
         * Decodes an X.509 encoded EC public key received from a peer during handshake.
         */
        @JvmStatic
        fun decodePublicKey(encodedBytes: ByteArray): PublicKey {
            val kf = KeyFactory.getInstance("EC")
            return kf.generatePublic(X509EncodedKeySpec(encodedBytes))
        }

        /**
         * Performs ECDH key agreement and RFC 5869 HKDF-SHA256 derivation to create an [NfcCryptoEngine].
         */
        @JvmStatic
        fun establishSession(
            localKeyPair: KeyPair,
            peerPublicKeyBytes: ByteArray,
            senderPublicKeyBytes: ByteArray,
            receiverPublicKeyBytes: ByteArray,
            sessionId: String,
            sharedPassphrase: String?
        ): NfcCryptoEngine {
            val peerPublicKey = decodePublicKey(peerPublicKeyBytes)
            val keyAgreement = KeyAgreement.getInstance("ECDH")
            keyAgreement.init(localKeyPair.private)
            keyAgreement.doPhase(peerPublicKey, true)
            val sharedSecret = keyAgreement.generateSecret()

            // HKDF-Extract: salt = SHA-256(sessionId || passphrase)
            val saltDigest = MessageDigest.getInstance("SHA-256")
            saltDigest.update(sessionId.toByteArray(Charsets.UTF_8))
            if (!sharedPassphrase.isNullOrEmpty()) {
                saltDigest.update(0xFF.toByte())
                saltDigest.update(sharedPassphrase.toByteArray(Charsets.UTF_8))
            }
            val salt = saltDigest.digest()

            val prk = hkdfExtract(salt, sharedSecret)

            // HKDF-Expand: info = "NFCDataLink-v1" || senderPubKey || receiverPubKey
            val info = ByteBuffer.allocate(14 + senderPublicKeyBytes.size + receiverPublicKeyBytes.size)
                .put("NFCDataLink-v1".toByteArray(Charsets.US_ASCII))
                .put(senderPublicKeyBytes)
                .put(receiverPublicKeyBytes)
                .array()

            val okm = hkdfExpand(prk, info, 32 + 12 + 32)
            val aesKey = okm.copyOfRange(0, 32)
            val ivSalt = okm.copyOfRange(32, 44)
            val resumeMacKey = okm.copyOfRange(44, 76)
            return NfcCryptoEngine(aesKey, ivSalt, resumeMacKey)
        }

        internal fun fromExportedKeyMaterial(material: ByteArray): NfcCryptoEngine {
            require(material.size == 76) { "Exported key material must be 76 bytes" }
            return NfcCryptoEngine(
                aesKeyBytes = material.copyOfRange(0, 32),
                ivSalt = material.copyOfRange(32, 44),
                resumeMacKeyBytes = material.copyOfRange(44, 76)
            )
        }

        private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
            val mac = Mac.getInstance(HMAC_SHA256)
            mac.init(SecretKeySpec(salt, HMAC_SHA256))
            return mac.doFinal(ikm)
        }

        private fun hkdfExpand(prk: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
            val mac = Mac.getInstance(HMAC_SHA256)
            mac.init(SecretKeySpec(prk, HMAC_SHA256))
            val result = ByteArray(outputLength)
            var prev = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < outputLength) {
                mac.reset()
                mac.update(prev)
                mac.update(info)
                mac.update(counter.toByte())
                prev = mac.doFinal()
                val toCopy = minOf(prev.size, outputLength - offset)
                System.arraycopy(prev, 0, result, offset, toCopy)
                offset += toCopy
                counter++
            }
            return result
        }
    }
}

