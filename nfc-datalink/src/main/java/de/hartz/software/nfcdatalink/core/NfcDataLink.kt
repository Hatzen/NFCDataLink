package de.hartz.software.nfcdatalink.core

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.ReceiveExpectation
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import de.hartz.software.nfcdatalink.core.model.TransferRole
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.protocol.ApduCommandProcessor
import de.hartz.software.nfcdatalink.core.protocol.NfcSenderProtocolEngine
import de.hartz.software.nfcdatalink.core.storage.ReceiverSessionStore
import de.hartz.software.nfcdatalink.core.storage.TransferPayload
import de.hartz.software.nfcdatalink.core.transport.AndroidIsoDepTransceiver
import de.hartz.software.nfcdatalink.core.transport.ApduTransceiver
import de.hartz.software.nfcdatalink.core.transport.LinkFaultConfig
import de.hartz.software.nfcdatalink.core.transport.VirtualApduLink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Callback listener interface for Java consumers or non-coroutine observers of [NfcDataLink].
 */
fun interface TransferStateListener {
    fun onStateChanged(state: TransferState)
}

/**
 * Result of an end-to-end virtual NFC transfer simulation run via [NfcDataLink.runSimulatedTransfer].
 */
data class SimulationReport(
    val finalSenderState: TransferState,
    val finalReceiverState: TransferState,
    val totalApduFramesExchanged: Int,
    val elapsedMs: Long
)

/**
 * Primary public API for the `:nfc-datalink` library module.
 *
 * `NfcDataLink` enables any Android application (`minSdk 19` through `targetSdk 35+`) to transfer
 * arbitrary data—from short UTF-8 strings and JSON to multi-gigabyte binary files—between two
 * Android devices over NFC using ISO-DEP Reader Mode paired with Host Card Emulation (HCE).
 *
 * ### Key Capabilities
 * - **Universal Android Compatibility**: Uses ISO-DEP (`IsoDep`) + `HostApduService` instead of deprecated Android Beam.
 * - **Gigabyte-Scale Streaming**: Disk-backed random-access chunking (`RandomAccessFile`) keeps memory usage flat even for 1 GB+ payloads.
 * - **100% Secure by Default**: Ephemeral ECDH (`secp256r1`) key exchange + `HKDF-SHA256` + `AES-256-GCM` per-chunk authenticated encryption + end-to-end streaming `SHA-256` verification.
 * - **Error Correction & Compression**: Adaptive Deflate/GZIP compression + systematic Reed-Solomon GF(256) Forward Error Correction (FEC) + CRC-32C + Selective-Repeat ARQ.
 * - **Intent & Application Filtering**: Receiver enforces [ReceiveExpectation] (expected byte size, min/max bounds, [DataFormat], MIME type, originating `applicationId`, and `intentAction`) during handshake.
 * - **Anytime Reconnect**: Physical separation transitions the transfer to [TransferState.PausedWaitingReconnect] and resumes from the exact missing chunk when devices touch again.
 */
class NfcDataLink @JvmOverloads constructor(
    val storageDirectory: File,
    config: TransferConfig = TransferConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    @Volatile
    var config: TransferConfig = config
        private set

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _state = MutableStateFlow<TransferState>(TransferState.Idle)

    /** Reactive stream of the current [TransferState]. */
    val state: StateFlow<TransferState> = _state.asStateFlow()

    private val listeners = CopyOnWriteArrayList<TransferStateListener>()

    private val sessionStore = ReceiverSessionStore(File(storageDirectory, "receiver_sessions"))
    private val stagingDirectory = File(storageDirectory, "sender_staging").apply { mkdirs() }

    @Volatile
    private var senderEngine = NfcSenderProtocolEngine(this.config, stagingDirectory, ::emitState)

    @Volatile
    internal var receiverProcessor = ApduCommandProcessor(this.config, sessionStore, ::emitState)
        private set

    @Volatile
    private var activeRole: TransferRole = TransferRole.RECEIVER

    @Volatile
    private var armedPayload: TransferPayload? = null

    init {
        activeInstance = this
    }

    /**
     * Updates the [TransferConfig] for subsequent transfers.
     */
    @Synchronized
    fun updateConfig(newConfig: TransferConfig) {
        this.config = newConfig
        val currentExpectation = receiverProcessor.currentExpectation
        senderEngine = NfcSenderProtocolEngine(newConfig, stagingDirectory, ::emitState)
        receiverProcessor = ApduCommandProcessor(newConfig, sessionStore, ::emitState).also {
            it.currentExpectation = currentExpectation
        }
    }

    /**
     * Registers a [TransferStateListener] to receive state updates.
     */
    fun addStateListener(listener: TransferStateListener) {
        listeners.add(listener)
        listener.onStateChanged(_state.value)
    }

    /**
     * Unregisters a previously added [TransferStateListener].
     */
    fun removeStateListener(listener: TransferStateListener) {
        listeners.remove(listener)
    }

    /**
     * Arms the engine in [TransferRole.SENDER] mode with the given [payload].
     * When the peer Android device enters the NFC RF field, the transfer begins automatically.
     */
    @Synchronized
    fun prepareSend(payload: TransferPayload) {
        activeRole = TransferRole.SENDER
        armedPayload = payload
        senderEngine.prepareTransfer(payload)
    }

    /**
     * Convenience method to arm a UTF-8 plain text transfer.
     */
    @JvmOverloads
    fun prepareSendText(
        text: String,
        intentAction: String? = null,
        customMetadata: Map<String, String> = emptyMap()
    ): TransferPayload {
        val payload = TransferPayload.fromText(
            text = text,
            applicationId = config.applicationId,
            intentAction = intentAction,
            customMetadata = customMetadata
        )
        prepareSend(payload)
        return payload
    }

    /**
     * Convenience method to arm a UTF-8 JSON transfer.
     */
    @JvmOverloads
    fun prepareSendJson(
        json: String,
        intentAction: String? = null,
        customMetadata: Map<String, String> = emptyMap()
    ): TransferPayload {
        val payload = TransferPayload.fromJson(
            json = json,
            applicationId = config.applicationId,
            intentAction = intentAction,
            customMetadata = customMetadata
        )
        prepareSend(payload)
        return payload
    }

    /**
     * Convenience method to arm a binary [ByteArray] transfer.
     */
    @JvmOverloads
    fun prepareSendBytes(
        bytes: ByteArray,
        format: DataFormat = DataFormat.BINARY,
        mimeType: String = format.defaultMimeType,
        fileName: String? = null,
        intentAction: String? = null,
        customMetadata: Map<String, String> = emptyMap()
    ): TransferPayload {
        val payload = TransferPayload.fromBytes(
            bytes = bytes,
            format = format,
            mimeType = mimeType,
            applicationId = config.applicationId,
            intentAction = intentAction,
            fileName = fileName,
            customMetadata = customMetadata
        )
        prepareSend(payload)
        return payload
    }

    /**
     * Convenience method to arm a disk [File] transfer of any size (including 1 GB+).
     */
    @JvmOverloads
    fun prepareSendFile(
        file: File,
        mimeType: String = DataFormat.FILE.defaultMimeType,
        intentAction: String? = null,
        customMetadata: Map<String, String> = emptyMap()
    ): TransferPayload {
        val payload = TransferPayload.fromFile(
            file = file,
            format = DataFormat.FILE,
            mimeType = mimeType,
            applicationId = config.applicationId,
            intentAction = intentAction,
            customMetadata = customMetadata
        )
        prepareSend(payload)
        return payload
    }

    /**
     * Convenience method to arm an [InputStream] transfer.
     */
    @JvmOverloads
    fun prepareSendStream(
        inputStream: InputStream,
        fileName: String? = null,
        format: DataFormat = DataFormat.FILE,
        mimeType: String = format.defaultMimeType,
        intentAction: String? = null,
        customMetadata: Map<String, String> = emptyMap()
    ): TransferPayload {
        val payload = TransferPayload.fromStream(
            inputStream = inputStream,
            stagingDirectory = stagingDirectory,
            format = format,
            mimeType = mimeType,
            fileName = fileName,
            applicationId = config.applicationId,
            intentAction = intentAction,
            customMetadata = customMetadata
        )
        prepareSend(payload)
        return payload
    }

    /**
     * Arms the engine in [TransferRole.RECEIVER] mode with the specified [expectation] filter.
     * Incoming handshakes via [NfcDataLinkApduService] will be validated against [expectation].
     */
    @Synchronized
    @JvmOverloads
    fun prepareReceive(expectation: ReceiveExpectation = ReceiveExpectation()) {
        activeRole = TransferRole.RECEIVER
        armedPayload = null
        receiverProcessor.currentExpectation = expectation
        emitState(
            TransferState.WaitingForPeer(
                role = TransferRole.RECEIVER,
                expectation = expectation
            )
        )
    }

    /**
     * Cancels any active or paused session and resets the state to [TransferState.Idle].
     */
    @Synchronized
    fun cancelAndReset() {
        armedPayload = null
        senderEngine.resetSession()
        emitState(TransferState.Idle)
    }

    /**
     * Enables NFC Reader Mode on the given [activity] when in [TransferRole.SENDER] mode,
     * or configures Host Card Emulation foreground routing when in [TransferRole.RECEIVER] mode.
     */
    fun syncActivityNfcMode(activity: Activity) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        if (!adapter.isEnabled) return

        val cardEmulation = runCatching { CardEmulation.getInstance(adapter) }.getOrNull()
        val serviceComponent = resolveApduServiceComponent(activity)

        if (activeRole == TransferRole.SENDER) {
            // Unset preferred HCE service if previously active so this device does not respond to polling
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && cardEmulation != null) {
                try {
                    cardEmulation.unsetPreferredService(activity)
                } catch (e: Exception) {
                    Log.w("NfcDataLink", "Could not unset preferred HCE service: ${e.message}")
                }
            }
            val flags = NfcAdapter.FLAG_READER_NFC_A or
                NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
            val extras = Bundle().apply {
                putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
            }
            adapter.enableReaderMode(
                activity,
                { tag -> onTagDiscovered(tag) },
                flags,
                extras
            )
        } else {
            // Receiver role: disable reader mode so this device operates purely as an HCE card emulator
            try {
                adapter.disableReaderMode(activity)
            } catch (e: Exception) {
                Log.w("NfcDataLink", "Could not disable reader mode: ${e.message}")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && cardEmulation != null && serviceComponent != null) {
                try {
                    cardEmulation.registerAidsForService(
                        serviceComponent,
                        CardEmulation.CATEGORY_OTHER,
                        listOf(config.aidHex, TransferConfig.SECONDARY_AID_HEX)
                    )
                } catch (e: Exception) {
                    Log.w("NfcDataLink", "Could not register dynamic AIDs: ${e.message}")
                }
                try {
                    val preferredSet = cardEmulation.setPreferredService(activity, serviceComponent)
                    if (!preferredSet) {
                        Log.w("NfcDataLink", "setPreferredService returned false for $serviceComponent")
                    }
                } catch (e: Exception) {
                    Log.w("NfcDataLink", "Could not set preferred HCE service: ${e.message}")
                }
            }
        }
    }

    /**
     * Disables NFC Reader Mode and unsets preferred HCE service when the host [activity] pauses.
     */
    fun onActivityPaused(activity: Activity) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val cardEmulation = CardEmulation.getInstance(adapter)
                cardEmulation.unsetPreferredService(activity)
            } catch (_: Exception) {
            }
        }
        try {
            adapter.disableReaderMode(activity)
        } catch (_: Exception) {
        }
    }

    private fun resolveApduServiceComponent(context: Context): ComponentName? {
        return try {
            val pm = context.packageManager
            val intent = Intent(HostApduService.SERVICE_INTERFACE).setPackage(context.packageName)
            val resolveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, 0)
            }
            val service = resolveInfo.firstOrNull()?.serviceInfo ?: return null
            ComponentName(service.packageName, service.name)
        } catch (e: Exception) {
            Log.w("NfcDataLink", "Could not resolve HostApduService component: ${e.message}")
            null
        }
    }

    /**
     * Handles an Android NFC [Intent] (`ACTION_TECH_DISCOVERED` or `ACTION_TAG_DISCOVERED`)
     * for apps using intent-based dispatch in addition to Reader Mode.
     */
    fun handleIntent(intent: Intent) {
        val action = intent.action ?: return
        if (action == NfcAdapter.ACTION_TECH_DISCOVERED ||
            action == NfcAdapter.ACTION_TAG_DISCOVERED ||
            action == NfcAdapter.ACTION_NDEF_DISCOVERED
        ) {
            val tag: Tag? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
            }
            if (tag != null) {
                onTagDiscovered(tag)
            }
        }
    }

    /**
     * Invoked when an NFC [Tag] enters the RF field. If an `IsoDep` interface is present and a
     * sender payload is armed (or waiting for reconnect), executes or resumes the transfer on [ioDispatcher].
     */
    fun onTagDiscovered(tag: Tag) {
        val payload = armedPayload ?: return
        val isoDep = IsoDep.get(tag) ?: return
        scope.launch {
            AndroidIsoDepTransceiver(isoDep, config.isoDepTimeoutMs).use { transceiver ->
                senderEngine.executeOrResumeTransfer(payload, transceiver)
            }
        }
    }

    /**
     * Executes or resumes the currently armed sender payload over a custom [ApduTransceiver].
     */
    fun executeWithTransceiver(transceiver: ApduTransceiver): TransferState {
        val payload = requireNotNull(armedPayload) { "No sender payload armed; call prepareSend() first" }
        return senderEngine.executeOrResumeTransfer(payload, transceiver)
    }

    /**
     * Runs a complete deterministic Sender <-> Receiver transfer over an in-memory [VirtualApduLink]
     * with optional [faultConfig] (byte corruption, burst errors, and mid-transfer disconnects/reconnects).
     */
    fun runSimulatedTransfer(
        payload: TransferPayload,
        expectation: ReceiveExpectation = ReceiveExpectation(),
        faultConfig: LinkFaultConfig = LinkFaultConfig()
    ): SimulationReport {
        val startMs = System.currentTimeMillis()
        var lastReceiverState: TransferState = TransferState.Idle

        val simReceiverStore = ReceiverSessionStore(File(storageDirectory, "sim_receiver_sessions"))
        val simReceiverProcessor = ApduCommandProcessor(config, simReceiverStore) { recvState ->
            lastReceiverState = recvState
            emitState(recvState)
        }.also {
            it.currentExpectation = expectation
        }

        val simSenderEngine = NfcSenderProtocolEngine(config, stagingDirectory) { sendState ->
            emitState(sendState)
        }

        val virtualLink = VirtualApduLink(simReceiverProcessor, faultConfig)
        simSenderEngine.prepareTransfer(payload)

        var senderState = simSenderEngine.executeOrResumeTransfer(payload, virtualLink)
        var safetyReconnectLoops = 0
        while ((senderState is TransferState.PausedWaitingReconnect || senderState is TransferState.WaitingForPeer) &&
            safetyReconnectLoops <= faultConfig.disconnectAtFrameCounts.size + 2
        ) {
            safetyReconnectLoops++
            virtualLink.reconnect()
            senderState = simSenderEngine.executeOrResumeTransfer(payload, virtualLink)
        }

        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        return SimulationReport(
            finalSenderState = senderState,
            finalReceiverState = lastReceiverState,
            totalApduFramesExchanged = virtualLink.totalFramesTransceived,
            elapsedMs = elapsedMs
        )
    }

    private fun emitState(newState: TransferState) {
        _state.value = newState
        for (listener in listeners) {
            listener.onStateChanged(newState)
        }
    }

    companion object {
        @Volatile
        internal var activeInstance: NfcDataLink? = null

        /**
         * Returns `true` if the Android device has NFC hardware.
         */
        @JvmStatic
        fun isNfcSupported(context: Context): Boolean {
            return NfcAdapter.getDefaultAdapter(context) != null
        }

        /**
         * Returns `true` if the Android device has NFC hardware and NFC is currently enabled by the user.
         */
        @JvmStatic
        fun isNfcEnabled(context: Context): Boolean {
            return NfcAdapter.getDefaultAdapter(context)?.isEnabled == true
        }

        /**
         * Opens the system NFC settings screen so the user can enable NFC.
         */
        @JvmStatic
        fun openNfcSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NFC_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}

