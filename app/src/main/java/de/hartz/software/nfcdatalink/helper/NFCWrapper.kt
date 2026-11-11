package de.hartz.software.nfcdatalink.helper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import de.hartz.software.nfcdatalink.core.NfcDataLink
import de.hartz.software.nfcdatalink.core.SimulationReport
import de.hartz.software.nfcdatalink.core.model.CompressionMode
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.FecLevel
import de.hartz.software.nfcdatalink.core.model.ReceiveExpectation
import de.hartz.software.nfcdatalink.core.model.SecurityConfig
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.storage.TransferPayload
import de.hartz.software.nfcdatalink.core.transport.LinkFaultConfig
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Application-level coordinator bridging the UI in `:app` with the reusable `:nfc-datalink` library module.
 */
class NFCWrapper(
    private val context: Context
) {
    private val storageDir = File(context.filesDir, "nfc_datalink_store").apply { mkdirs() }

    val dataLink: NfcDataLink = NfcDataLink(
        storageDirectory = storageDir,
        config = TransferConfig(applicationId = context.packageName)
    )

    val state: StateFlow<TransferState>
        get() = dataLink.state

    fun isNfcSupported(): Boolean = NfcDataLink.isNfcSupported(context)

    fun isNfcEnabled(): Boolean = NfcDataLink.isNfcEnabled(context)

    fun openNfcSettings() {
        NfcDataLink.openNfcSettings(context)
    }

    fun updateSettings(
        compressionMode: CompressionMode,
        fecLevel: FecLevel,
        encryptionEnabled: Boolean,
        sharedPassphrase: String?,
        preferredChunkBytes: Int
    ) {
        dataLink.updateConfig(
            TransferConfig(
                applicationId = context.packageName,
                compressionMode = compressionMode,
                fecLevel = fecLevel,
                securityConfig = SecurityConfig(
                    encryptionEnabled = encryptionEnabled,
                    sharedPassphrase = sharedPassphrase?.takeIf { it.isNotBlank() }
                ),
                preferredExtendedChunkBytes = preferredChunkBytes
            )
        )
    }

    fun armSendText(
        text: String,
        format: DataFormat = DataFormat.PLAIN_TEXT,
        intentAction: String? = null
    ): TransferPayload {
        return if (format == DataFormat.UTF8_JSON) {
            dataLink.prepareSendJson(text, intentAction = intentAction?.takeIf { it.isNotBlank() })
        } else {
            dataLink.prepareSendText(text, intentAction = intentAction?.takeIf { it.isNotBlank() })
        }
    }

    fun armSendBytes(
        bytes: ByteArray,
        fileName: String? = null,
        intentAction: String? = null
    ): TransferPayload {
        return dataLink.prepareSendBytes(
            bytes = bytes,
            format = DataFormat.BINARY,
            fileName = fileName,
            intentAction = intentAction?.takeIf { it.isNotBlank() }
        )
    }

    fun armSendUri(
        uri: Uri,
        intentAction: String? = null
    ): TransferPayload? {
        val resolver = context.contentResolver
        val mimeType = resolver.getType(uri) ?: DataFormat.FILE.defaultMimeType
        val displayName = queryDisplayName(uri) ?: "shared_file.bin"
        val inputStream = resolver.openInputStream(uri) ?: return null
        inputStream.use { stream ->
            return dataLink.prepareSendStream(
                inputStream = stream,
                fileName = displayName,
                format = DataFormat.FILE,
                mimeType = mimeType,
                intentAction = intentAction?.takeIf { it.isNotBlank() }
            )
        }
    }

    fun armReceive(expectation: ReceiveExpectation) {
        dataLink.prepareReceive(expectation)
    }

    fun cancelTransfer() {
        dataLink.cancelAndReset()
    }

    fun runDiagnosticsSimulation(
        payloadSizeBytes: Int,
        corruptBytesPerFrame: Int,
        burstEveryNthFrame: Int,
        simulateDisconnects: Boolean,
        shortApduOnly: Boolean
    ): SimulationReport {
        val sampleBytes = ByteArray(payloadSizeBytes) { idx ->
            ("NFCDataLink-Benchmark-Payload-Block-${idx % 97}-".toByteArray()[idx % 32])
        }
        val payload = TransferPayload.fromBytes(
            bytes = sampleBytes,
            format = DataFormat.BINARY,
            applicationId = context.packageName,
            fileName = "diagnostic_${payloadSizeBytes}B.bin"
        )
        val faultConfig = LinkFaultConfig(
            corruptBytesPerFrame = corruptBytesPerFrame,
            corruptEveryNthFrame = if (corruptBytesPerFrame > 0) 2 else 0,
            unrecoverableBurstEveryNthFrame = burstEveryNthFrame,
            disconnectAtFrameCounts = if (simulateDisconnects) setOf(4, 9) else emptySet(),
            extendedApduSupported = !shortApduOnly,
            maxTransceiveLength = if (shortApduOnly) 261 else 65_535
        )
        return dataLink.runSimulatedTransfer(
            payload = payload,
            expectation = ReceiveExpectation(),
            faultConfig = faultConfig
        )
    }

    fun syncActivityMode(activity: Activity) {
        dataLink.syncActivityNfcMode(activity)
    }

    fun onActivityPaused(activity: Activity) {
        dataLink.onActivityPaused(activity)
    }

    fun handleIntent(intent: Intent) {
        dataLink.handleIntent(intent)
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else {
                        null
                    }
                }
        } catch (_: Exception) {
            null
        }
    }
}