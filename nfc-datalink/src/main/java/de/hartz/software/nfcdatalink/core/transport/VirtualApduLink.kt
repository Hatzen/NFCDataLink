package de.hartz.software.nfcdatalink.core.transport

import de.hartz.software.nfcdatalink.core.protocol.ApduCommandProcessor
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Configurable fault-injection profile for testing NFC link resilience, Reed-Solomon FEC repair,
 * CRC-32C ARQ retransmission, and mid-transfer disconnect/reconnect recovery.
 */
data class LinkFaultConfig(
    /** Number of payload bytes to randomly corrupt on specific chunk frames (tests in-place Reed-Solomon FEC repair). */
    val corruptBytesPerFrame: Int = 0,
    /** Apply byte corruption every Nth command frame (`0` = disabled). */
    val corruptEveryNthFrame: Int = 0,
    /** Completely corrupt/drop every Nth command frame beyond FEC capacity to force ARQ retransmission (`0` = disabled). */
    val unrecoverableBurstEveryNthFrame: Int = 0,
    /** Simulate physical phone separation (`IOException("Tag was lost")`) at these specific command frame counts. */
    val disconnectAtFrameCounts: Set<Int> = emptySet(),
    /** Whether the simulated hardware supports Extended Length APDUs (up to 64 KB) or only Short APDUs (261 B). */
    val extendedApduSupported: Boolean = true,
    /** Simulated hardware `maxTransceiveLength`. */
    val maxTransceiveLength: Int = if (extendedApduSupported) 65_535 else 261
)

/**
 * Deterministic in-memory NFC ISO-DEP <-> HCE bridge with fault injection.
 *
 * Used both by automated unit tests and by the in-app Link Diagnostics & Benchmark Simulator.
 */
class VirtualApduLink(
    private val receiverProcessor: ApduCommandProcessor,
    val faultConfig: LinkFaultConfig = LinkFaultConfig()
) : ApduTransceiver {

    private val connected = AtomicBoolean(true)
    private val frameCounter = AtomicInteger(0)
    private val triggeredDisconnects = mutableSetOf<Int>()

    override val isConnected: Boolean
        get() = connected.get()

    override val isExtendedLengthApduSupported: Boolean
        get() = faultConfig.extendedApduSupported

    override val maxTransceiveLength: Int
        get() = faultConfig.maxTransceiveLength

    val totalFramesTransceived: Int
        get() = frameCounter.get()

    fun reconnect() {
        connected.set(true)
    }

    fun disconnect() {
        if (connected.compareAndSet(true, false)) {
            receiverProcessor.onLinkDeactivated()
        }
    }

    override fun transceive(commandApdu: ByteArray): ByteArray {
        if (!connected.get()) {
            throw IOException("TagLostException: Virtual NFC link is disconnected")
        }
        if (commandApdu.size > maxTransceiveLength) {
            throw IOException("APDU size ${commandApdu.size} exceeds maxTransceiveLength $maxTransceiveLength")
        }

        val count = frameCounter.incrementAndGet()
        synchronized(triggeredDisconnects) {
            if (count in faultConfig.disconnectAtFrameCounts && triggeredDisconnects.add(count)) {
                disconnect()
                throw IOException("Simulated TagLostException at frame #$count")
            }
        }

        val wireApdu = commandApdu.copyOf()

        // Only inject bit/byte noise into chunk transfer frames (INS = 0x20) in the payload body
        val ins = if (wireApdu.size >= 2) wireApdu[1] else 0.toByte()
        if (ins == 0x20.toByte() && wireApdu.size > 24) {
            if (faultConfig.unrecoverableBurstEveryNthFrame > 0 &&
                count % faultConfig.unrecoverableBurstEveryNthFrame == 0
            ) {
                // Corrupt outer header and half the frame body to guarantee exceeding FEC capacity and trigger ARQ
                val start = 7
                val end = minOf(wireApdu.size - 1, maxOf(start + 40, wireApdu.size / 2))
                for (i in start..end) {
                    wireApdu[i] = (wireApdu[i].toInt() xor 0xFF).toByte()
                }
            } else if (faultConfig.corruptBytesPerFrame > 0 &&
                faultConfig.corruptEveryNthFrame > 0 &&
                count % faultConfig.corruptEveryNthFrame == 0
            ) {
                // Corrupt `corruptBytesPerFrame` bytes inside the FEC-protected body (after 7-byte APDU header + 9-byte outer header)
                val bodyStart = 16
                val available = wireApdu.size - bodyStart
                if (available > faultConfig.corruptBytesPerFrame) {
                    val stride = maxOf(1, available / (faultConfig.corruptBytesPerFrame + 1))
                    for (k in 0 until faultConfig.corruptBytesPerFrame) {
                        val pos = minOf(wireApdu.size - 1, bodyStart + k * stride)
                        wireApdu[pos] = (wireApdu[pos].toInt() xor 0x5A).toByte()
                    }
                }
            }
        }

        return receiverProcessor.processCommandApdu(wireApdu)
    }

    override fun close() {
        disconnect()
    }
}

