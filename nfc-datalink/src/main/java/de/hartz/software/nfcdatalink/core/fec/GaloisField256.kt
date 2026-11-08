package de.hartz.software.nfcdatalink.core.fec

/**
 * Galois Field GF(2^8) arithmetic with primitive polynomial `x^8 + x^4 + x^3 + x^2 + 1` (`0x11D`).
 *
 * Precomputes log and anti-log lookup tables for O(1) field operations required by
 * Reed-Solomon encoding and Berlekamp-Massey/Chien/Forney error correction.
 */
internal object GaloisField256 {
    const val PRIMITIVE_POLY = 0x11D
    const val FIELD_SIZE = 256

    val expTable = IntArray(512)
    val logTable = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            expTable[i] = x
            logTable[x] = i
            x = x shl 1
            if (x >= 256) {
                x = x xor PRIMITIVE_POLY
            }
        }
        for (i in 255 until 512) {
            expTable[i] = expTable[i - 255]
        }
    }

    fun addOrSub(a: Int, b: Int): Int = (a xor b) and 0xFF

    fun exp(power: Int): Int {
        var p = power % 255
        if (p < 0) p += 255
        return expTable[p]
    }

    fun log(a: Int): Int {
        require(a != 0) { "Log(0) is undefined in GF(256)" }
        return logTable[a and 0xFF]
    }

    fun inverse(a: Int): Int {
        require(a != 0) { "Inverse(0) is undefined in GF(256)" }
        return expTable[255 - logTable[a and 0xFF]]
    }

    fun multiply(a: Int, b: Int): Int {
        val aByte = a and 0xFF
        val bByte = b and 0xFF
        if (aByte == 0 || bByte == 0) return 0
        return expTable[logTable[aByte] + logTable[bByte]]
    }

    fun divide(a: Int, b: Int): Int {
        val aByte = a and 0xFF
        val bByte = b and 0xFF
        require(bByte != 0) { "Division by zero in GF(256)" }
        if (aByte == 0) return 0
        return expTable[logTable[aByte] + 255 - logTable[bByte]]
    }

    /**
     * Multiplies two polynomials over GF(256). Coefficients are ordered from constant term `p[0]`
     * to highest degree `p[p.size - 1]`.
     */
    fun polyMultiply(p: IntArray, q: IntArray): IntArray {
        val result = IntArray(p.size + q.size - 1)
        for (i in p.indices) {
            if (p[i] == 0) continue
            for (j in q.indices) {
                result[i + j] = result[i + j] xor multiply(p[i], q[j])
            }
        }
        return result
    }

    /**
     * Evaluates polynomial [poly] (coefficients from degree 0 at index 0 to highest degree) at [x].
     */
    fun polyEval(poly: IntArray, x: Int): Int {
        var result = 0
        for (i in poly.indices.reversed()) {
            result = multiply(result, x) xor (poly[i] and 0xFF)
        }
        return result
    }
}

