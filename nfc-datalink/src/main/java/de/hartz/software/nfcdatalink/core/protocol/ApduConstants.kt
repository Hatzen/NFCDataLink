package de.hartz.software.nfcdatalink.core.protocol

/**
 * ISO 7816-4 APDU constants, instruction codes (`INS`), and status words (`SW1-SW2`)
 * used by the `NFCDataLink` wire protocol.
 */
object ApduConstants {
    const val PROTOCOL_VERSION: Byte = 0x01

    // ISO 7816-4 Classes
    const val CLA_ISO: Byte = 0x00
    const val CLA_PROPRIETARY: Byte = 0x80.toByte()
    const val CLA_PROPRIETARY_CHAINING: Byte = 0x90.toByte() // Bit 4 (0x10) set = more command fragments follow

    // Instructions
    const val INS_SELECT_AID: Byte = 0xA4.toByte()
    const val INS_HANDSHAKE_INIT: Byte = 0x10
    const val INS_RESUME_SESSION: Byte = 0x12
    const val INS_TRANSFER_CHUNK: Byte = 0x20
    const val INS_COMPLETE_VERIFY: Byte = 0x30
    const val INS_ABORT_SESSION: Byte = 0x40

    // Status Words (SW1-SW2)
    const val SW_OK: Int = 0x9000
    const val SW_CHAIN_CONTINUE: Int = 0x9001
    const val SW_SECURITY_NOT_SATISFIED: Int = 0x6982
    const val SW_FILTER_REJECTED: Int = 0x6985
    const val SW_CORRUPTED_RETRANSMIT: Int = 0x6A80
    const val SW_SESSION_NOT_FOUND: Int = 0x6A82
    const val SW_WRONG_PARAMETERS: Int = 0x6A86
    const val SW_INTERNAL_ERROR: Int = 0x6F00

    /**
     * Appends the 2-byte status word [sw] to [responseBody].
     */
    fun buildResponse(responseBody: ByteArray = ByteArray(0), sw: Int = SW_OK): ByteArray {
        val out = ByteArray(responseBody.size + 2)
        System.arraycopy(responseBody, 0, out, 0, responseBody.size)
        out[responseBody.size] = ((sw ushr 8) and 0xFF).toByte()
        out[responseBody.size + 1] = (sw and 0xFF).toByte()
        return out
    }

    /**
     * Extracts the 16-bit status word from the last 2 bytes of an APDU response.
     */
    fun extractStatusWord(responseApdu: ByteArray): Int {
        require(responseApdu.size >= 2) { "APDU response too short (${responseApdu.size} bytes)" }
        val sw1 = responseApdu[responseApdu.size - 2].toInt() and 0xFF
        val sw2 = responseApdu[responseApdu.size - 1].toInt() and 0xFF
        return (sw1 shl 8) or sw2
    }

    /**
     * Extracts the response body (excluding the trailing 2-byte status word).
     */
    fun extractResponseBody(responseApdu: ByteArray): ByteArray {
        require(responseApdu.size >= 2) { "APDU response too short (${responseApdu.size} bytes)" }
        return responseApdu.copyOfRange(0, responseApdu.size - 2)
    }

    /**
     * Builds an ISO 7816-4 `SELECT AID` command APDU for the given hex AID string.
     */
    fun buildSelectAidApdu(aidHex: String): ByteArray {
        val aidBytes = ByteArray(aidHex.length / 2) { i ->
            val hi = Character.digit(aidHex[i * 2], 16)
            val lo = Character.digit(aidHex[i * 2 + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
        val apdu = ByteArray(5 + aidBytes.size + 1)
        apdu[0] = CLA_ISO
        apdu[1] = INS_SELECT_AID
        apdu[2] = 0x04 // Select by DF name
        apdu[3] = 0x00
        apdu[4] = aidBytes.size.toByte()
        System.arraycopy(aidBytes, 0, apdu, 5, aidBytes.size)
        apdu[5 + aidBytes.size] = 0x00 // Le
        return apdu
    }

    /**
     * Wraps a command instruction and payload in either a Short APDU (if `payload.size <= 255`)
     * or an ISO 7816-4 Extended Length APDU (if `payload.size > 255`).
     */
    fun buildCommandApdu(
        cla: Byte,
        ins: Byte,
        p1: Byte = 0,
        p2: Byte = 0,
        payload: ByteArray = ByteArray(0)
    ): ByteArray {
        return if (payload.size <= 255) {
            val apdu = ByteArray(5 + payload.size)
            apdu[0] = cla
            apdu[1] = ins
            apdu[2] = p1
            apdu[3] = p2
            apdu[4] = payload.size.toByte()
            System.arraycopy(payload, 0, apdu, 5, payload.size)
            apdu
        } else {
            require(payload.size <= 65535) { "Extended APDU payload exceeds 65535 bytes: ${payload.size}" }
            val apdu = ByteArray(7 + payload.size)
            apdu[0] = cla
            apdu[1] = ins
            apdu[2] = p1
            apdu[3] = p2
            apdu[4] = 0x00 // Extended Lc marker
            apdu[5] = ((payload.size ushr 8) and 0xFF).toByte()
            apdu[6] = (payload.size and 0xFF).toByte()
            System.arraycopy(payload, 0, apdu, 7, payload.size)
            apdu
        }
    }

    data class ParsedCommandApdu(
        val cla: Byte,
        val ins: Byte,
        val p1: Byte,
        val p2: Byte,
        val data: ByteArray
    )

    /**
     * Parses both Short and Extended Length ISO 7816-4 command APDUs safely.
     */
    fun parseCommandApdu(commandApdu: ByteArray): ParsedCommandApdu {
        require(commandApdu.size >= 4) { "Command APDU must be at least 4 bytes, got ${commandApdu.size}" }
        val cla = commandApdu[0]
        val ins = commandApdu[1]
        val p1 = commandApdu[2]
        val p2 = commandApdu[3]
        if (commandApdu.size == 4) {
            return ParsedCommandApdu(cla, ins, p1, p2, ByteArray(0))
        }
        val b4 = commandApdu[4].toInt() and 0xFF
        return if (b4 == 0 && commandApdu.size >= 7) {
            // Extended length APDU
            val lc = ((commandApdu[5].toInt() and 0xFF) shl 8) or (commandApdu[6].toInt() and 0xFF)
            require(7 + lc <= commandApdu.size) {
                "Extended APDU declared Lc=$lc, but buffer has ${commandApdu.size - 7} bytes"
            }
            ParsedCommandApdu(cla, ins, p1, p2, commandApdu.copyOfRange(7, 7 + lc))
        } else {
            val lc = b4
            if (commandApdu.size == 5 && lc == 0) {
                ParsedCommandApdu(cla, ins, p1, p2, ByteArray(0))
            } else {
                require(5 + lc <= commandApdu.size) {
                    "Short APDU declared Lc=$lc, but buffer has ${commandApdu.size - 5} bytes"
                }
                ParsedCommandApdu(cla, ins, p1, p2, commandApdu.copyOfRange(5, 5 + lc))
            }
        }
    }
}

