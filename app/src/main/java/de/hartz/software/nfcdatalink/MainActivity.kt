package de.hartz.software.nfcdatalink

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.hartz.software.nfcdatalink.core.SimulationReport
import de.hartz.software.nfcdatalink.core.model.CompressionMode
import de.hartz.software.nfcdatalink.core.model.DataFormat
import de.hartz.software.nfcdatalink.core.model.FecLevel
import de.hartz.software.nfcdatalink.core.model.ReceiveExpectation
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.model.TransferTelemetry
import de.hartz.software.nfcdatalink.helper.NFCWrapper
import de.hartz.software.nfcdatalink.ui.theme.NFCDataLinkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var nfcWrapper: NFCWrapper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nfcWrapper = NFCWrapper(this)

        setContent {
            NFCDataLinkTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    NfcDataLinkScreen(
                        nfcWrapper = nfcWrapper,
                        onSyncNfcMode = { nfcWrapper.syncActivityMode(this) }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        nfcWrapper.handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        nfcWrapper.syncActivityMode(this)
    }

    override fun onPause() {
        super.onPause()
        nfcWrapper.onActivityPaused(this)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NfcDataLinkScreen(
    nfcWrapper: NFCWrapper,
    onSyncNfcMode: () -> Unit
) {
    val transferState by nfcWrapper.state.collectAsState()
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("Send", "Receive", "Link Config", "Lab & Sim")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "NFCDataLink Pro",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "ISO-DEP + HCE • AES-256-GCM • Reed-Solomon FEC",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                },
                actions = {
                    OutlinedButton(
                        onClick = { nfcWrapper.openNfcSettings() },
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Text("NFC Settings")
                    }
                },
                colors = TopAppBarDefaults.smallTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title) }
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TransferStatusCard(
                    state = transferState,
                    onCancel = {
                        nfcWrapper.cancelTransfer()
                        onSyncNfcMode()
                    }
                )

                when (selectedTab) {
                    0 -> SendTabContent(nfcWrapper = nfcWrapper, onArmed = onSyncNfcMode)
                    1 -> ReceiveTabContent(nfcWrapper = nfcWrapper, onArmed = onSyncNfcMode)
                    2 -> ConfigTabContent(nfcWrapper = nfcWrapper)
                    3 -> SimulatorTabContent(nfcWrapper = nfcWrapper)
                }
            }
        }
    }
}

@Composable
fun TransferStatusCard(
    state: TransferState,
    onCancel: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (state) {
                is TransferState.Idle -> {
                    Text(
                        text = "Link State: Idle",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Arm a Sender payload or Receiver filter below, then hold two Android devices back-to-back.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                is TransferState.WaitingForPeer -> {
                    Text(
                        text = "Waiting for NFC Peer (${state.role})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    state.descriptor?.let { desc ->
                        Text(
                            text = "Armed Payload: ${desc.format} • ${formatBytes(desc.totalBytes)} • SHA-256: ${desc.sha256Hex.take(12)}…",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    state.expectation?.let { exp ->
                        Text(
                            text = "Receiver Filter: formats=${exp.allowedFormats.ifEmpty { "ALL" }}, max=${formatBytes(exp.maxExpectedBytes)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(onClick = onCancel) {
                        Text("Disarm / Cancel")
                    }
                }
                is TransferState.Handshaking -> {
                    Text(
                        text = "Handshaking (${state.role})…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = "Negotiating Extended APDU MTU, ECDH P-256 keys, and verifying application filters…",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                is TransferState.Transferring -> {
                    Text(
                        text = "Transferring (${state.telemetry.progressPercent}%)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    TelemetryView(telemetry = state.telemetry)
                    OutlinedButton(onClick = onCancel) {
                        Text("Abort Transfer")
                    }
                }
                is TransferState.PausedWaitingReconnect -> {
                    Text(
                        text = "Paused — Waiting for Reconnect (${state.telemetry.progressPercent}%)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                    Text(
                        text = state.reason,
                        style = MaterialTheme.typography.bodySmall
                    )
                    TelemetryView(telemetry = state.telemetry)
                    OutlinedButton(onClick = onCancel) {
                        Text("Discard Session")
                    }
                }
                is TransferState.VerifyingIntegrity -> {
                    Text(
                        text = "Verifying Full-Stream SHA-256 Digest…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                is TransferState.Completed -> {
                    val res = state.result
                    Text(
                        text = "Transfer Completed & Verified (${res.role})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Format: ${res.descriptor.format} (${res.descriptor.mimeType})\n" +
                            "Size: ${formatBytes(res.descriptor.totalBytes)} in ${res.durationMs} ms\n" +
                            "SHA-256: ${res.descriptor.sha256Hex.take(24)}…\n" +
                            "FEC In-Place Repairs: ${res.telemetry.fecRepairsCount} bytes • ARQ Retries: ${res.telemetry.crcRetransmissionsCount} • Reconnects: ${res.telemetry.reconnectCount}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                    if (res.descriptor.totalBytes <= 4096 &&
                        (res.descriptor.format == DataFormat.PLAIN_TEXT || res.descriptor.format == DataFormat.UTF8_JSON)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                                .padding(8.dp)
                        ) {
                            Text(
                                text = runCatching { res.asText() }.getOrDefault("(Saved to ${res.payloadFile.name})"),
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    } else {
                        Text(
                            text = "Saved to disk: ${res.payloadFile.absolutePath}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
                is TransferState.RejectedByFilter -> {
                    Text(
                        text = "Rejected by Filter (${state.reason})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                    Text(text = state.message, style = MaterialTheme.typography.bodySmall)
                }
                is TransferState.Failed -> {
                    Text(
                        text = "Transfer Failed (${state.error.errorCode})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                    Text(text = state.error.message, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun TelemetryView(telemetry: TransferTelemetry) {
    LinearProgressIndicator(
        progress = telemetry.progressFraction,
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        text = "${formatBytes(telemetry.bytesTransferred)} / ${formatBytes(telemetry.totalBytes)} " +
            "(Chunk ${telemetry.chunksCompleted}/${telemetry.totalChunks}, MTU ${telemetry.negotiatedChunkBytes}B)\n" +
            "Speed: ${formatBytes(telemetry.throughputBytesPerSec)}/s • " +
            "FEC Repairs: ${telemetry.fecRepairsCount} • " +
            "ARQ Retries: ${telemetry.crcRetransmissionsCount} • " +
            "Reconnects: ${telemetry.reconnectCount}",
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SendTabContent(
    nfcWrapper: NFCWrapper,
    onArmed: () -> Unit
) {
    var selectedFormat by remember { mutableStateOf(DataFormat.PLAIN_TEXT) }
    var textPayload by remember {
        mutableStateOf("Hello from NFCDataLink! Ready for secure, error-corrected transfer.")
    }
    var intentActionFilter by remember { mutableStateOf("") }
    var selectedFileUri by remember { mutableStateOf<Uri?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        selectedFileUri = uri
        if (uri != null) {
            selectedFormat = DataFormat.FILE
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "1. Select Outgoing Data Format",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    DataFormat.PLAIN_TEXT,
                    DataFormat.UTF8_JSON,
                    DataFormat.BINARY,
                    DataFormat.FILE
                ).forEach { fmt ->
                    FilterChip(
                        selected = selectedFormat == fmt,
                        onClick = { selectedFormat = fmt },
                        label = { Text(fmt.name) }
                    )
                }
            }

            if (selectedFormat == DataFormat.PLAIN_TEXT || selectedFormat == DataFormat.UTF8_JSON) {
                OutlinedTextField(
                    value = textPayload,
                    onValueChange = { textPayload = it },
                    label = {
                        Text(if (selectedFormat == DataFormat.UTF8_JSON) "JSON Payload" else "Text Payload")
                    },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 5
                )
            } else if (selectedFormat == DataFormat.FILE) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { filePicker.launch("*/*") }) {
                        Text("Pick File (Up to 1 GB+)")
                    }
                    Text(
                        text = selectedFileUri?.lastPathSegment ?: "No file selected",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            } else {
                Text(
                    text = "Binary test vector (64 KiB deterministic binary buffer)",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            OutlinedTextField(
                value = intentActionFilter,
                onValueChange = { intentActionFilter = it },
                label = { Text("Optional Target Intent Action (e.g. de.hartz.ACTION_SYNC)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Button(
                onClick = {
                    when (selectedFormat) {
                        DataFormat.PLAIN_TEXT, DataFormat.UTF8_JSON -> {
                            nfcWrapper.armSendText(textPayload, selectedFormat, intentActionFilter)
                        }
                        DataFormat.FILE -> {
                            selectedFileUri?.let { uri ->
                                nfcWrapper.armSendUri(uri, intentActionFilter)
                            }
                        }
                        else -> {
                            val bytes = ByteArray(64 * 1024) { (it and 0xFF).toByte() }
                            nfcWrapper.armSendBytes(bytes, "binary_payload_64kb.bin", intentActionFilter)
                        }
                    }
                    onArmed()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Arm NFC Sender (Enable Reader Mode)")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReceiveTabContent(
    nfcWrapper: NFCWrapper,
    onArmed: () -> Unit
) {
    var filterFormat by remember { mutableStateOf<DataFormat?>(null) }
    var expectedExactBytesText by remember { mutableStateOf("") }
    var maxExpectedMbText by remember { mutableStateOf("1024") } // Default 1024 MB (1 GB)
    var allowedAppId by remember { mutableStateOf("") }
    var requiredIntentAction by remember { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Configure Receiver Expectations & Intent/App Filters",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = filterFormat == null,
                    onClick = { filterFormat = null },
                    label = { Text("Accept All Formats") }
                )
                listOf(DataFormat.PLAIN_TEXT, DataFormat.UTF8_JSON, DataFormat.BINARY, DataFormat.FILE).forEach { fmt ->
                    FilterChip(
                        selected = filterFormat == fmt,
                        onClick = { filterFormat = fmt },
                        label = { Text(fmt.name) }
                    )
                }
            }

            OutlinedTextField(
                value = expectedExactBytesText,
                onValueChange = { expectedExactBytesText = it.filter { ch -> ch.isDigit() } },
                label = { Text("Expected Exact Size in Bytes (Blank = Any)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = maxExpectedMbText,
                onValueChange = { maxExpectedMbText = it.filter { ch -> ch.isDigit() } },
                label = { Text("Max Accepted Size (MiB, e.g. 1024 = 1 GiB)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = allowedAppId,
                onValueChange = { allowedAppId = it },
                label = { Text("Allowed Sender Application ID (Blank = Any)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = requiredIntentAction,
                onValueChange = { requiredIntentAction = it },
                label = { Text("Required Intent Action Filter (Blank = Any)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Button(
                onClick = {
                    val exactBytes = expectedExactBytesText.toLongOrNull()
                    val maxMb = maxExpectedMbText.toLongOrNull()?.coerceAtLeast(1L) ?: 1024L
                    val expectation = ReceiveExpectation(
                        allowedFormats = filterFormat?.let { setOf(it) } ?: emptySet(),
                        allowedApplicationIds = allowedAppId.takeIf { it.isNotBlank() }?.let { setOf(it.trim()) } ?: emptySet(),
                        requiredIntentAction = requiredIntentAction.takeIf { it.isNotBlank() }?.trim(),
                        expectedExactBytes = exactBytes,
                        maxExpectedBytes = maxMb * 1024L * 1024L
                    )
                    nfcWrapper.armReceive(expectation)
                    onArmed()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Arm NFC Receiver (Host Card Emulation)")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ConfigTabContent(nfcWrapper: NFCWrapper) {
    val currentConfig = nfcWrapper.dataLink.config
    var compressionMode by remember { mutableStateOf(currentConfig.compressionMode) }
    var fecLevel by remember { mutableStateOf(currentConfig.fecLevel) }
    var encryptionEnabled by remember { mutableStateOf(currentConfig.securityConfig.encryptionEnabled) }
    var passphrase by remember { mutableStateOf(currentConfig.securityConfig.sharedPassphrase ?: "") }
    var chunkSizeKb by remember { mutableStateOf((currentConfig.preferredExtendedChunkBytes / 1024).toString()) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Compression Mode",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompressionMode.values().forEach { mode ->
                    FilterChip(
                        selected = compressionMode == mode,
                        onClick = { compressionMode = mode },
                        label = { Text(mode.name) }
                    )
                }
            }

            Text(
                text = "Reed-Solomon GF(256) Forward Error Correction",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FecLevel.values().forEach { level ->
                    FilterChip(
                        selected = fecLevel == level,
                        onClick = { fecLevel = level },
                        label = { Text("${level.name} (${level.parityBytes}B)") }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("ECDH (P-256) + AES-256-GCM Encryption")
                Switch(checked = encryptionEnabled, onCheckedChange = { encryptionEnabled = it })
            }

            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text("Optional Shared Pairing Passphrase / PIN") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = chunkSizeKb,
                onValueChange = { chunkSizeKb = it.filter { ch -> ch.isDigit() } },
                label = { Text("Preferred Extended APDU Chunk Size (KiB, 1..32)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Button(
                onClick = {
                    val kb = (chunkSizeKb.toIntOrNull() ?: 16).coerceIn(1, 32)
                    nfcWrapper.updateSettings(
                        compressionMode = compressionMode,
                        fecLevel = fecLevel,
                        encryptionEnabled = encryptionEnabled,
                        sharedPassphrase = passphrase,
                        preferredChunkBytes = kb * 1024
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Apply Link Configuration")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimulatorTabContent(nfcWrapper: NFCWrapper) {
    val scope = rememberCoroutineScope()
    var payloadKb by remember { mutableStateOf("128") }
    var injectFecNoise by remember { mutableStateOf(true) }
    var injectArqBurst by remember { mutableStateOf(true) }
    var simulateDisconnects by remember { mutableStateOf(true) }
    var shortApduMode by remember { mutableStateOf(false) }
    var lastReport by remember { mutableStateOf<SimulationReport?>(null) }
    var isRunning by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Virtual ISO-DEP <-> HCE Fault-Injection Lab",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Verify handshake, ECDH+AES-256-GCM, Reed-Solomon FEC byte repair, ARQ retransmission, and TagLostException session resume right on this device.",
                style = MaterialTheme.typography.bodySmall
            )

            OutlinedTextField(
                value = payloadKb,
                onValueChange = { payloadKb = it.filter { ch -> ch.isDigit() } },
                label = { Text("Simulated Payload Size (KiB)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Inject Byte Noise (Tests In-Place RS FEC Repair)")
                Switch(checked = injectFecNoise, onCheckedChange = { injectFecNoise = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Inject Burst Wipeouts (Tests CRC-32C + ARQ)")
                Switch(checked = injectArqBurst, onCheckedChange = { injectArqBurst = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Simulate Mid-Transfer Disconnect & Reconnect")
                Switch(checked = simulateDisconnects, onCheckedChange = { simulateDisconnects = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Force Legacy 255-Byte Short APDU Chaining")
                Switch(checked = shortApduMode, onCheckedChange = { shortApduMode = it })
            }

            Button(
                onClick = {
                    val kb = (payloadKb.toIntOrNull() ?: 64).coerceIn(1, 4096)
                    isRunning = true
                    scope.launch {
                        val report = withContext(Dispatchers.Default) {
                            nfcWrapper.runDiagnosticsSimulation(
                                payloadSizeBytes = kb * 1024,
                                corruptBytesPerFrame = if (injectFecNoise) 4 else 0,
                                burstEveryNthFrame = if (injectArqBurst) 6 else 0,
                                simulateDisconnects = simulateDisconnects,
                                shortApduOnly = shortApduMode
                            )
                        }
                        lastReport = report
                        isRunning = false
                    }
                },
                enabled = !isRunning,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (isRunning) "Running Simulation…" else "Run End-to-End NFC Simulation")
            }

            lastReport?.let { rep ->
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Simulation finished in ${rep.elapsedMs} ms • Total APDUs Exchanged: ${rep.totalApduFramesExchanged}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes >= 1_073_741_824L -> String.format("%.2f GiB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> String.format("%.2f MiB", bytes / 1_048_576.0)
        bytes >= 1_024L -> String.format("%.1f KiB", bytes / 1_024.0)
        else -> "$bytes B"
    }
}
