package de.hartz.software.nfcdatalink.core.transport

import android.nfc.tech.IsoDep
import java.io.Closeable
import java.io.IOException

/**
 * Hardware-independent abstraction over an ISO 14443-4 (`IsoDep`) APDU reader connection.
 *
 * Allows the `NFCDataLink` protocol engine to run identically over physical Android `IsoDep`
 * tags and deterministic in-memory `VirtualApduLink` simulators (including fault injection).
 */
interface ApduTransceiver : Closeable {
    /** Whether the underlying channel is currently connected. */
    val isConnected: Boolean

    /** Whether the hardware controller supports ISO 7816-4 Extended Length APDUs (> 255 bytes). */
    val isExtendedLengthApduSupported: Boolean

    /** Maximum total byte length of a single transceive APDU command supported by the hardware. */
    val maxTransceiveLength: Int

    /**
     * Transmits [commandApdu] to the remote HCE service and returns the response APDU.
     *
     * @throws IOException if the RF link is lost (`TagLostException`) or transceive fails.
     */
    @Throws(IOException::class)
    fun transceive(commandApdu: ByteArray): ByteArray
}

/**
 * Production [ApduTransceiver] backed by Android's [IsoDep] NFC tag technology.
 */
class AndroidIsoDepTransceiver(
    private val isoDep: IsoDep,
    private val timeoutMs: Int = 5_000
) : ApduTransceiver {

    init {
        if (!isoDep.isConnected) {
            isoDep.connect()
        }
        isoDep.timeout = timeoutMs
    }

    override val isConnected: Boolean
        get() = try {
            isoDep.isConnected
        } catch (e: Exception) {
            false
        }

    override val isExtendedLengthApduSupported: Boolean
        get() = try {
            isoDep.isExtendedLengthApduSupported
        } catch (e: Exception) {
            false
        }

    override val maxTransceiveLength: Int
        get() = try {
            isoDep.maxTransceiveLength.coerceAtLeast(261)
        } catch (e: Exception) {
            261
        }

    override fun transceive(commandApdu: ByteArray): ByteArray {
        return isoDep.transceive(commandApdu)
    }

    override fun close() {
        try {
            if (isoDep.isConnected) {
                isoDep.close()
            }
        } catch (_: Exception) {
        }
    }
}

