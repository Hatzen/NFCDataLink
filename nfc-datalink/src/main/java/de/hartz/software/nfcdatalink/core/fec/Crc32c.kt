package de.hartz.software.nfcdatalink.core.fec

/**
 * High-performance CRC-32C (Castagnoli, polynomial `0x1EDC6F41`, reflected `0x82F63B78`)
 * checksum calculator used for fast frame header and payload corruption detection.
 */
object Crc32c {
    private const val POLYNOMIAL = 0x82F63B78.toInt()

    private val table: IntArray = IntArray(256).apply {
        for (i in 0..255) {
            var crc = i
            repeat(8) {
                crc = if ((crc and 1) != 0) {
                    (crc ushr 1) xor POLYNOMIAL
                } else {
                    crc ushr 1
                }
            }
            this[i] = crc
        }
    }

    /**
     * Computes the 32-bit CRC-32C checksum over [data] in the range `[offset, offset + length)`.
     */
    @JvmStatic
    @JvmOverloads
    fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid range: offset=$offset, length=$length, size=${data.size}"
        }
        var crc = -1 // 0xFFFFFFFF
        for (i in offset until (offset + length)) {
            val index = (crc xor data[i].toInt()) and 0xFF
            crc = (crc ushr 8) xor table[index]
        }
        return crc.inv()
    }
}

