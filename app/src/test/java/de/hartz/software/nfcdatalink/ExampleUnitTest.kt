package de.hartz.software.nfcdatalink

import de.hartz.software.nfcdatalink.core.NfcDataLink
import de.hartz.software.nfcdatalink.core.model.CompressionMode
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.FecLevel
import de.hartz.software.nfcdatalink.core.model.ReceiveExpectation
import de.hartz.software.nfcdatalink.core.model.SecurityConfig
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.storage.TransferPayload
import de.hartz.software.nfcdatalink.core.transport.LinkFaultConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExampleUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `app module integrates with nfc-datalink library for secure resumable transfer`() {
        val config = TransferConfig(
            applicationId = "de.hartz.software.nfcdatalink",
            compressionMode = CompressionMode.AUTO,
            fecLevel = FecLevel.MEDIUM,
            securityConfig = SecurityConfig(
                encryptionEnabled = true,
                sharedPassphrase = "play-store-release-pin"
            )
        )
        val dataLink = NfcDataLink(tempFolder.newFolder("app_store"), config)
        val jsonPayload = """{"event":"sync","items":[1,2,3,4,5],"status":"ready"}"""
        val payload = TransferPayload.fromJson(
            json = jsonPayload,
            applicationId = "de.hartz.software.nfcdatalink",
            intentAction = "de.hartz.software.nfcdatalink.ACTION_JSON_SYNC"
        )

        val expectation = ReceiveExpectation(
            allowedFormats = setOf(DataFormat.UTF8_JSON),
            allowedApplicationIds = setOf("de.hartz.software.nfcdatalink"),
            requiredIntentAction = "de.hartz.software.nfcdatalink.ACTION_JSON_SYNC",
            expectedExactBytes = jsonPayload.toByteArray(Charsets.UTF_8).size.toLong()
        )

        val report = dataLink.runSimulatedTransfer(
            payload = payload,
            expectation = expectation,
            faultConfig = LinkFaultConfig(
                corruptBytesPerFrame = 3,
                corruptEveryNthFrame = 1,
                disconnectAtFrameCounts = setOf(4)
            )
        )

        assertTrue(report.finalReceiverState is TransferState.Completed)
        val completed = (report.finalReceiverState as TransferState.Completed).result
        assertEquals(jsonPayload, completed.asText())
        assertEquals(1, completed.telemetry.reconnectCount)
    }
}
