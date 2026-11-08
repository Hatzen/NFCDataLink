package de.hartz.software.nfcdatalink.core.fec

import de.hartz.software.nfcdatalink.core.model.FecLevel

/**
 * Systematic Reed-Solomon Forward Error Correction (FEC) encoder and decoder over GF(256)
 * with cross-block byte interleaving for burst error resilience on NFC RF links.
 *
 * When a chunk is encoded at a given [FecLevel]:
 * - If [FecLevel.NONE], data is returned with a lightweight header and 0 parity overhead.
 * - For [FecLevel.LIGHT] (8 parity bytes/block), [FecLevel.MEDIUM] (16 parity bytes/block), or
 *   [FecLevel.HIGH] (32 parity bytes/block), the input chunk is split into interleaved blocks of
 *   at most `255 - parityBytes` bytes, encoded systematically, and reassembled.
 *
 * Upon decoding:
 * - Corrupted bytes up to `parityBytes / 2` per block are automatically located and repaired in-place
 *   using Berlekamp-Massey, Chien search, and Forney's algorithm, avoiding expensive NFC APDU retransmissions.
 */
object ReedSolomonCodec {

    data class DecodeResult(
        val data: ByteArray,
        val repairedSymbolsCount: Int
    )

    private val generatorCache = mutableMapOf<Int, IntArray>()

    /**
     * Returns the generator polynomial of degree [parityBytes] with roots $\alpha^0, \alpha^1, \dots, \alpha^{2t-1}$.
     * Coefficients are ordered from degree 0 (`g[0]`) to degree `2t` (`g[2t] == 1`).
     */
    @Synchronized
    internal fun generatorPolynomial(parityBytes: Int): IntArray {
        return generatorCache.getOrPut(parityBytes) {
            var g = intArrayOf(1)
            for (i in 0 until parityBytes) {
                g = GaloisField256.polyMultiply(g, intArrayOf(GaloisField256.exp(i), 1))
            }
            g
        }
    }

    /**
     * Encodes a single message block of length `k <= 255 - parityBytes` into a systematic codeword
     * of length `k + parityBytes` where the first `k` bytes are the original message and the last
     * `parityBytes` bytes are the Reed-Solomon parity symbols.
     */
    internal fun encodeBlock(message: ByteArray, parityBytes: Int): ByteArray {
        require(parityBytes in 2..64 && parityBytes % 2 == 0) {
            "parityBytes must be an even integer in 2..64"
        }
        require(message.isNotEmpty() && message.size + parityBytes <= 255) {
            "Block size ${message.size} + parity $parityBytes exceeds GF(256) limit of 255"
        }

        // Generator polynomial g(x) = g[0] + g[1]*x + ... + g[2t]*x^(2t), where g[2t] = 1
        val gen = generatorPolynomial(parityBytes)
        val remainder = IntArray(parityBytes)

        // Polynomial long division: message[0] is the highest-degree term of M(x) * x^(2t)
        for (b in message) {
            val factor = (b.toInt() and 0xFF) xor remainder[parityBytes - 1]
            for (j in (parityBytes - 1) downTo 1) {
                remainder[j] = remainder[j - 1] xor GaloisField256.multiply(gen[j], factor)
            }
            remainder[0] = GaloisField256.multiply(gen[0], factor)
        }

        val codeword = ByteArray(message.size + parityBytes)
        System.arraycopy(message, 0, codeword, 0, message.size)
        // Store parity from highest power (remainder[parityBytes - 1]) down to constant term (remainder[0])
        for (i in 0 until parityBytes) {
            codeword[message.size + i] = (remainder[parityBytes - 1 - i] and 0xFF).toByte()
        }
        return codeword
    }

    /**
     * Decodes a systematic codeword of length `k + parityBytes`, repairing up to `parityBytes / 2`
     * arbitrary byte errors in-place.
     *
     * @throws IllegalArgumentException if the codeword has more than `parityBytes / 2` corrupted bytes.
     */
    internal fun decodeBlock(codeword: ByteArray, parityBytes: Int): DecodeResult {
        val n = codeword.size
        val k = n - parityBytes
        require(k > 0 && n <= 255) { "Invalid codeword size $n for parityBytes=$parityBytes" }

        // Represent codeword as polynomial C(x) = c[0] + c[1]*x + ... + c[n-1]*x^(n-1)
        // where codeword[0] is the highest degree term c[n-1], and codeword[n-1] is c[0].
        val poly = IntArray(n) { idx -> codeword[n - 1 - idx].toInt() and 0xFF }

        // 1. Compute syndromes S_j = C(alpha^j) for j = 0 .. parityBytes - 1
        val syndromes = IntArray(parityBytes)
        var allZero = true
        for (j in 0 until parityBytes) {
            val s = GaloisField256.polyEval(poly, GaloisField256.exp(j))
            syndromes[j] = s
            if (s != 0) allZero = false
        }

        if (allZero) {
            return DecodeResult(codeword.copyOfRange(0, k), 0)
        }

        // 2. Berlekamp-Massey algorithm to find error locator polynomial Lambda(x)
        var sigma = intArrayOf(1)
        var prevSigma = intArrayOf(1)
        var l = 0
        var m = 1
        var prevDiscrepancy = 1

        for (step in 0 until parityBytes) {
            var discrepancy = syndromes[step]
            for (i in 1..l) {
                if (i < sigma.size) {
                    discrepancy = discrepancy xor GaloisField256.multiply(sigma[i], syndromes[step - i])
                }
            }

            if (discrepancy == 0) {
                m++
            } else {
                val factor = GaloisField256.divide(discrepancy, prevDiscrepancy)
                val shiftedPrev = IntArray(prevSigma.size + m)
                for (i in prevSigma.indices) {
                    shiftedPrev[i + m] = GaloisField256.multiply(prevSigma[i], factor)
                }
                val oldSigma = sigma.copyOf()
                val newLen = maxOf(sigma.size, shiftedPrev.size)
                sigma = IntArray(newLen)
                for (i in 0 until newLen) {
                    val a = if (i < oldSigma.size) oldSigma[i] else 0
                    val b = if (i < shiftedPrev.size) shiftedPrev[i] else 0
                    sigma[i] = a xor b
                }
                if (2 * l <= step) {
                    l = step + 1 - l
                    prevSigma = oldSigma
                    prevDiscrepancy = discrepancy
                    m = 1
                } else {
                    m++
                }
            }
        }

        val numErrors = l
        if (numErrors > parityBytes / 2) {
            throw IllegalArgumentException("Block has $numErrors errors, exceeding max correctable ${parityBytes / 2}")
        }

        // 3. Chien search: find error positions pos in 0 until n where Sigma(alpha^(-pos)) == 0
        val errorPositions = IntArray(numErrors)
        var found = 0
        for (pos in 0 until n) {
            val xInv = GaloisField256.exp(-pos)
            if (GaloisField256.polyEval(sigma, xInv) == 0) {
                if (found < numErrors) {
                    errorPositions[found] = pos
                }
                found++
            }
        }

        if (found != numErrors) {
            throw IllegalArgumentException("Chien search found $found roots, expected $numErrors; uncorrectable corruption")
        }

        // 4. Forney's algorithm: compute error magnitudes
        // Omega(x) = (S(x) * Sigma(x)) mod x^(parityBytes)
        val prod = GaloisField256.polyMultiply(syndromes, sigma)
        val omega = IntArray(parityBytes) { idx -> if (idx < prod.size) prod[idx] else 0 }

        // Formal derivative Sigma'(x) in GF(2^m): odd powers keep coefficient at degree i-1, even powers vanish
        val sigmaPrime = IntArray(maxOf(1, sigma.size - 1))
        for (i in 1 until sigma.size step 2) {
            sigmaPrime[i - 1] = sigma[i]
        }

        for (idx in 0 until numErrors) {
            val pos = errorPositions[idx]
            val x = GaloisField256.exp(pos)
            val xInv = GaloisField256.exp(-pos)
            val num = GaloisField256.polyEval(omega, xInv)
            val den = GaloisField256.polyEval(sigmaPrime, xInv)
            if (den == 0) {
                throw IllegalArgumentException("Forney derivative evaluated to 0 at pos=$pos")
            }
            // Since roots of G(x) start at alpha^0 (FCR = 0), magnitude is e_k = X_k * Omega(X_k^-1) / Sigma'(X_k^-1)
            val magnitude = GaloisField256.multiply(x, GaloisField256.divide(num, den))
            poly[pos] = poly[pos] xor magnitude
        }

        // 5. Re-verify all syndromes are now zero
        for (j in 0 until parityBytes) {
            if (GaloisField256.polyEval(poly, GaloisField256.exp(j)) != 0) {
                throw IllegalArgumentException("Post-correction syndrome check failed; uncorrectable error pattern")
            }
        }

        val repairedData = ByteArray(k)
        for (i in 0 until k) {
            repairedData[i] = (poly[n - 1 - i] and 0xFF).toByte()
        }
        return DecodeResult(repairedData, numErrors)
    }

    /**
     * Encodes an arbitrary-length chunk with [fecLevel], interleaving bytes across blocks so burst
     * errors on the NFC interface are distributed across codewords.
     */
    @JvmStatic
    fun encodeChunk(data: ByteArray, fecLevel: FecLevel): ByteArray {
        if (fecLevel == FecLevel.NONE || data.isEmpty()) {
            return data.copyOf()
        }
        val parity = fecLevel.parityBytes
        val maxDataPerBlock = 255 - parity
        val numBlocks = (data.size + maxDataPerBlock - 1) / maxDataPerBlock

        // Distribute data bytes across `numBlocks` in round-robin (interleaved) order
        val blocks = Array(numBlocks) { blockIdx ->
            val baseSize = data.size / numBlocks
            val extra = if (blockIdx < (data.size % numBlocks)) 1 else 0
            ByteArray(baseSize + extra)
        }
        for (i in data.indices) {
            val blockIdx = i % numBlocks
            val offsetInBlock = i / numBlocks
            blocks[blockIdx][offsetInBlock] = data[i]
        }

        val encodedBlocks = Array(numBlocks) { blockIdx ->
            encodeBlock(blocks[blockIdx], parity)
        }

        val totalEncodedSize = encodedBlocks.sumOf { it.size }
        val output = ByteArray(totalEncodedSize)
        var cursor = 0
        // Interleave encoded codewords on the wire so burst corruption affects at most 1 byte per block per pass
        val maxCodewordLen = encodedBlocks[0].size
        for (col in 0 until maxCodewordLen) {
            for (b in 0 until numBlocks) {
                if (col < encodedBlocks[b].size) {
                    output[cursor++] = encodedBlocks[b][col]
                }
            }
        }
        return output
    }

    /**
     * Decodes and repairs an interleaved FEC-protected chunk of original length [expectedDataBytes].
     *
     * @throws IllegalArgumentException if corruption exceeds [fecLevel] correction capacity.
     */
    @JvmStatic
    fun decodeChunk(encoded: ByteArray, expectedDataBytes: Int, fecLevel: FecLevel): DecodeResult {
        if (fecLevel == FecLevel.NONE || expectedDataBytes == 0) {
            require(encoded.size == expectedDataBytes) {
                "Expected $expectedDataBytes bytes for FecLevel.NONE, got ${encoded.size}"
            }
            return DecodeResult(encoded.copyOf(), 0)
        }

        val parity = fecLevel.parityBytes
        val maxDataPerBlock = 255 - parity
        val numBlocks = (expectedDataBytes + maxDataPerBlock - 1) / maxDataPerBlock
        val expectedEncodedBytes = expectedDataBytes + numBlocks * parity
        require(encoded.size == expectedEncodedBytes) {
            "Encoded FEC frame size mismatch: expected $expectedEncodedBytes, got ${encoded.size}"
        }

        val encodedBlocks = Array(numBlocks) { blockIdx ->
            val baseSize = expectedDataBytes / numBlocks
            val extra = if (blockIdx < (expectedDataBytes % numBlocks)) 1 else 0
            ByteArray(baseSize + extra + parity)
        }

        val maxCodewordLen = encodedBlocks[0].size
        var cursor = 0
        for (col in 0 until maxCodewordLen) {
            for (b in 0 until numBlocks) {
                if (col < encodedBlocks[b].size) {
                    encodedBlocks[b][col] = encoded[cursor++]
                }
            }
        }

        var totalRepaired = 0
        val decodedBlocks = Array(numBlocks) { blockIdx ->
            val res = decodeBlock(encodedBlocks[blockIdx], parity)
            totalRepaired += res.repairedSymbolsCount
            res.data
        }

        val output = ByteArray(expectedDataBytes)
        for (i in 0 until expectedDataBytes) {
            val blockIdx = i % numBlocks
            val offsetInBlock = i / numBlocks
            output[i] = decodedBlocks[blockIdx][offsetInBlock]
        }

        return DecodeResult(output, totalRepaired)
    }
}

