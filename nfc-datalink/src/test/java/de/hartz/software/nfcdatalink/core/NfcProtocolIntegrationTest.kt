package de.hartz.software.nfcdatalink.core

import de.hartz.software.nfcdatalink.core.model.CompressionMode
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.FecLevel
import de.hartz.software.nfcdatalink.core.model.PayloadDescriptor
import de.hartz.software.nfcdatalink.core.model.ReceiveExpectation
import de.hartz.software.nfcdatalink.core.model.RejectionReason
import de.hartz.software.nfcdatalink.core.model.SecurityConfig
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.storage.RandomAccessChunkSource
import de.hartz.software.nfcdatalink.core.storage.TransferPayload
import de.hartz.software.nfcdatalink.core.transport.LinkFaultConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.random.Random

class NfcProtocolIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `transfers plain text and json with full ECDH+AES-256-GCM security`() {
        val link = NfcDataLink(tempFolder.newFolder("nfc_text"))
        val message = "Hello over universal Android ISO-DEP + HCE NFC DataLink! 🚀"
        val payload = TransferPayload.fromText(
            text = message,
            applicationId = "com.example.chatapp",
            intentAction = "com.example.chatapp.ACTION_SEND_MESSAGE",
            customMetadata = mapOf("sender" to "DeviceA")
        )

        val expectation = ReceiveExpectation.forText(
            allowedAppId = "com.example.chatapp",
            intentAction = "com.example.chatapp.ACTION_SEND_MESSAGE"
        )

        val report = link.runSimulatedTransfer(payload, expectation)
        assertTrue(report.finalSenderState is TransferState.Completed)
        assertTrue(report.finalReceiverState is TransferState.Completed)

        val receivedResult = (report.finalReceiverState as TransferState.Completed).result
        assertEquals(message, receivedResult.asText())
        assertEquals("DeviceA", receivedResult.descriptor.customMetadata["sender"])
        assertTrue(receivedResult.telemetry.encrypted)
    }

    @Test
    fun `transfers binary payload over legacy Short APDU hardware using ISO 7816-4 chaining`() {
        val config = TransferConfig(
            compressionMode = CompressionMode.AUTO,
            fecLevel = FecLevel.MEDIUM,
            fallbackShortChunkBytes = 160
        )
        val link = NfcDataLink(tempFolder.newFolder("nfc_short_apdu"), config)
        val binaryData = Random(1234).nextBytes(3_500)
        val payload = TransferPayload.fromBytes(
            bytes = binaryData,
            format = DataFormat.BINARY,
            fileName = "firmware_patch.bin"
        )

        val faultConfig = LinkFaultConfig(
            extendedApduSupported = false,
            maxTransceiveLength = 261 // Strict 255-byte short APDU hardware limit
        )

        val report = link.runSimulatedTransfer(payload, ReceiveExpectation.forBinaryOrFile(), faultConfig)
        assertTrue("Expected Completed, got ${report.finalSenderState}", report.finalSenderState is TransferState.Completed)
        val receiverCompleted = report.finalReceiverState as TransferState.Completed
        assertArrayEquals(binaryData, receiverCompleted.result.asByteArray())
    }

    @Test
    fun `repairs byte corruption in-place via Reed-Solomon FEC and recovers burst errors via ARQ`() {
        val config = TransferConfig(
            compressionMode = CompressionMode.AUTO,
            fecLevel = FecLevel.HIGH,
            preferredExtendedChunkBytes = 4096
        )
        val link = NfcDataLink(tempFolder.newFolder("nfc_fec_arq"), config)
        val data = Random(777).nextBytes(64 * 1024) // 64 KiB across 16 chunks
        val payload = TransferPayload.fromBytes(data, DataFormat.BINARY)

        val faultConfig = LinkFaultConfig(
            corruptBytesPerFrame = 6,
            corruptEveryNthFrame = 2, // Every 2nd chunk has 6 corrupted bytes -> repaired in-place by FEC!
            unrecoverableBurstEveryNthFrame = 7 // Every 7th frame has a 40-byte wipeout -> repaired by ARQ!
        )

        val report = link.runSimulatedTransfer(payload, ReceiveExpectation(), faultConfig)
        assertTrue(report.finalSenderState is TransferState.Completed)
        val completed = (report.finalReceiverState as TransferState.Completed).result

        assertArrayEquals(data, completed.asByteArray())
        assertTrue("Expected FEC repairs > 0, got ${completed.telemetry.fecRepairsCount}", completed.telemetry.fecRepairsCount > 0)
        assertTrue("Expected ARQ retransmissions > 0, got ${completed.telemetry.crcRetransmissionsCount}", completed.telemetry.crcRetransmissionsCount > 0)
    }

    @Test
    fun `handles multiple mid-transfer connection interruptions and resumes from exact chunk`() {
        val config = TransferConfig(
            preferredExtendedChunkBytes = 2048,
            fecLevel = FecLevel.MEDIUM
        )
        val link = NfcDataLink(tempFolder.newFolder("nfc_resume"), config)
        val fileBytes = Random(2026).nextBytes(32 * 1024) // 16 chunks of 2 KiB
        val sourceFile = File(tempFolder.root, "large_archive.bin").apply { writeBytes(fileBytes) }
        val payload = TransferPayload.fromFile(sourceFile)

        // Simulate user pulling phones apart 3 times during the transfer (at frame #4, #9, and #15)
        val faultConfig = LinkFaultConfig(
            disconnectAtFrameCounts = setOf(4, 9, 15)
        )

        val report = link.runSimulatedTransfer(payload, ReceiveExpectation.forBinaryOrFile(), faultConfig)
        assertTrue(report.finalSenderState is TransferState.Completed)
        val completed = (report.finalReceiverState as TransferState.Completed).result

        assertEquals(3, completed.telemetry.reconnectCount)
        assertArrayEquals(fileBytes, completed.payloadFile.readBytes())
    }

    @Test
    fun `enforces ReceiveExpectation filters for applicationId, intentAction, format, and exact size`() {
        val link = NfcDataLink(tempFolder.newFolder("nfc_filters"))
        val payload = TransferPayload.fromText(
            text = "1234567890", // 10 bytes
            applicationId = "de.hartz.app.alpha",
            intentAction = "de.hartz.ACTION_SYNC"
        )

        // 1. Reject wrong applicationId
        val wrongAppReport = link.runSimulatedTransfer(
            payload,
            ReceiveExpectation(allowedApplicationIds = setOf("de.hartz.app.beta"))
        )
        assertTrue(wrongAppReport.finalSenderState is TransferState.RejectedByFilter)
        assertEquals(
            RejectionReason.APPLICATION_ID_MISMATCH,
            (wrongAppReport.finalSenderState as TransferState.RejectedByFilter).reason
        )

        // 2. Reject wrong intentAction
        val wrongIntentReport = link.runSimulatedTransfer(
            payload,
            ReceiveExpectation(requiredIntentAction = "de.hartz.ACTION_OTHER")
        )
        assertEquals(
            RejectionReason.INTENT_ACTION_MISMATCH,
            (wrongIntentReport.finalSenderState as TransferState.RejectedByFilter).reason
        )

        // 3. Reject wrong expectedExactBytes
        val wrongSizeReport = link.runSimulatedTransfer(
            payload,
            ReceiveExpectation(expectedExactBytes = 999L)
        )
        assertEquals(
            RejectionReason.EXACT_SIZE_MISMATCH,
            (wrongSizeReport.finalSenderState as TransferState.RejectedByFilter).reason
        )

        // 4. Reject disallowed DataFormat
        val wrongFormatReport = link.runSimulatedTransfer(
            payload,
            ReceiveExpectation(allowedFormats = setOf(DataFormat.BINARY))
        )
        assertEquals(
            RejectionReason.FORMAT_NOT_ALLOWED,
            (wrongFormatReport.finalSenderState as TransferState.RejectedByFilter).reason
        )

        // 5. Accept when all filters match
        val matchingReport = link.runSimulatedTransfer(
            payload,
            ReceiveExpectation(
                allowedFormats = setOf(DataFormat.PLAIN_TEXT),
                allowedApplicationIds = setOf("de.hartz.app.alpha"),
                requiredIntentAction = "de.hartz.ACTION_SYNC",
                expectedExactBytes = 10L
            )
        )
        assertTrue(matchingReport.finalReceiverState is TransferState.Completed)
    }

    @Test
    fun `supports 1 GB payload descriptor and zero-heap random-access chunk addressing`() {
        val oneGigabyte = 1_073_741_824L // 1 GiB
        val dummySha256 = "a".repeat(64)
        val descriptor = PayloadDescriptor(
            format = DataFormat.FILE,
            totalBytes = oneGigabyte,
            sha256Hex = dummySha256,
            applicationId = "de.hartz.software.nfcdatalink",
            fileName = "uhd_movie_1gb.mp4"
        )

        // Procedural chunk source that generates deterministic bytes for any offset in [0, 1 GiB) without allocating 1 GiB
        val virtualOneGbPayload = TransferPayload(
            descriptor = descriptor,
            chunkSource = RandomAccessChunkSource { offset, length ->
                ByteArray(length) { i -> ((offset + i) and 0xFF).toByte() }
            }
        )

        val chunkSize = 32_768 // 32 KiB extended APDU chunk
        assertEquals(32_768, virtualOneGbPayload.totalChunks(chunkSize))

        // Verify reading the final chunk at offset 1 GiB - 32 KiB works with 64-bit precision and O(1) memory
        val lastChunkIndex = 32_767
        val lastChunk = virtualOneGbPayload.readChunk(lastChunkIndex, chunkSize)
        assertEquals(chunkSize, lastChunk.size)
        assertEquals(0.toByte(), lastChunk[0])
        assertEquals(255.toByte(), lastChunk[255])

        // Also test multi-megabyte stream transfer end-to-end
        val link = NfcDataLink(
            tempFolder.newFolder("nfc_large_stream"),
            TransferConfig(
                compressionMode = CompressionMode.DEFLATE_FAST,
                fecLevel = FecLevel.NONE,
                preferredExtendedChunkBytes = 32_768
            )
        )
        val twoMegabytes = ByteArray(2 * 1024 * 1024) { idx -> (idx % 251).toByte() }
        val streamPayload = link.prepareSendStream(
            inputStream = ByteArrayInputStream(twoMegabytes),
            fileName = "dataset_2mb.bin"
        )
        val report = link.runSimulatedTransfer(streamPayload)
        assertTrue(report.finalReceiverState is TransferState.Completed)
        val completedFile = (report.finalReceiverState as TransferState.Completed).result.payloadFile
        assertEquals(twoMegabytes.size.toLong(), completedFile.length())
    }
}

