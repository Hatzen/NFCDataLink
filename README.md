# NFCDataLink

**Production-ready, universal Android NFC large-data transfer library (`:nfc-datalink`) and Google Play Store application (`:app`).**

`NFCDataLink` enables transferring payloads of any size—from simple text and JSON to **multi-gigabyte (`1 GB+`) binary files and streams**—purely over NFC between any two Android devices across **every Android API version (`minSdk 19` through `targetSdk 35+`)**.

---

## Why NFCDataLink?

Android Beam (P2P / LLCP / SNEP) was deprecated in Android 10 (API 29) and completely removed in Android 14 (API 34). Standard NDEF tags only hold a few kilobytes.

`NFCDataLink` solves bidirectional, arbitrary-size NFC transport across all Android versions by pairing:
1. **NFC Reader Mode (`NfcAdapter.enableReaderMode` + `IsoDep`)** on the Sender device.
2. **Host Card Emulation (`HostApduService`)** on the Receiver device.
3. **Extended Length APDU Negotiation (up to 64 KB per frame)** with automatic fallback to **ISO 7816-4 Command Chaining (240-byte fragments)** for legacy NFC controllers.
4. **Disk-Backed Random-Access Chunk Streaming (`RandomAccessFile`)**, ensuring a **1 GB+ transfer** uses flat $O(1)$ heap memory without risking `OutOfMemoryError`.

---

## Key Features

- **Reusable Standalone Module (`:nfc-datalink`)**: Drop `:nfc-datalink` into any Android app with zero UI dependencies.
- **Universal Data Formats & Expectations**: Send and receive `PLAIN_TEXT`, `UTF8_JSON`, `BINARY`, `FILE`, `STREAM`, or `CUSTOM_MIME`. Receivers define strict `ReceiveExpectation` contracts (exact expected byte count, min/max size bounds, allowed `DataFormat`s, MIME wildcards, sender `applicationId`, and `intentAction`).
- **100% Secure by Default**:
  - Ephemeral **ECDH (`secp256r1`)** key agreement during handshake.
  - **HKDF-SHA256** session key derivation with optional shared passphrase/PIN authentication.
  - **AES-256-GCM** authenticated encryption (128-bit auth tag + unique non-repeating 96-bit nonces) per chunk.
  - End-to-end streaming **SHA-256** full-payload verification before completion.
- **Multi-Layer Error Correction & Resilience**:
  - **Reed-Solomon $\text{GF}(2^8)$ Forward Error Correction (`FecLevel.LIGHT`, `MEDIUM`, `HIGH`)** with cross-block byte interleaving repairs corrupted bytes in-place without retransmission.
  - **CRC-32C** frame checksums + **Selective-Repeat ARQ** retransmit frames when burst noise exceeds FEC capacity.
- **Adaptive Per-Chunk Compression**:
  - Supports `AUTO`, `DEFLATE_FAST`, `DEFLATE_MAX`, `GZIP`, and `NONE`. `AUTO` mode compresses each chunk only when it reduces byte size, preventing expansion on incompressible binary data, with strict zip-bomb protection on decompression.
- **Seamless Interruption Handling & Anytime Reconnect**:
  - Moving phones apart mid-transfer transitions smoothly to `TransferState.PausedWaitingReconnect`.
  - Progress and cryptographic state are checkpointed to `.nfcjournal` on disk. Re-tapping devices at any time executes an HMAC-authenticated `INS_RESUME_SESSION` handshake and resumes from the exact missing chunk index.

---

## Quick Start: Using `:nfc-datalink` in Another App

### 1. Add the Module Dependency

```kotlin
// settings.gradle.kts
include(":nfc-datalink")

// app/build.gradle.kts
dependencies {
    implementation(project(":nfc-datalink"))
}
```

### 2. Register the Host Card Emulation Service in `AndroidManifest.xml`

```xml
<uses-permission android:name="android.permission.NFC" />
<uses-feature android:name="android.hardware.nfc" android:required="true" />
<uses-feature android:name="android.hardware.nfc.hce" android:required="true" />

<application ...>
    <service
        android:name="de.hartz.software.nfcdatalink.core.NfcDataLinkApduService"
        android:exported="true"
        android:permission="android.permission.BIND_NFC_SERVICE">
        <intent-filter>
            <action android:name="android.nfc.cardemulation.action.HOST_APDU_SERVICE" />
            <category android:name="android.intent.category.DEFAULT" />
        </intent-filter>
        <meta-data
            android:name="android.nfc.cardemulation.host_apdu_service"
            android:resource="@xml/apdu_service_config" />
    </service>
</application>
```

### 3. Initialize `NfcDataLink` & Observe State

```kotlin
val nfcDataLink = NfcDataLink(
    storageDirectory = File(context.filesDir, "nfc_transfers"),
    config = TransferConfig(
        applicationId = context.packageName,
        compressionMode = CompressionMode.AUTO,
        fecLevel = FecLevel.MEDIUM,
        securityConfig = SecurityConfig(
            encryptionEnabled = true,
            sharedPassphrase = "optional-pin-or-secret"
        )
    )
)

// Observe progress, pause/reconnect events, and completion via Kotlin StateFlow:
lifecycleScope.launch {
    nfcDataLink.state.collect { state ->
        when (state) {
            is TransferState.Transferring -> {
                Log.d("NFC", "Progress: ${state.telemetry.progressPercent}% (${state.telemetry.throughputBytesPerSec} B/s)")
            }
            is TransferState.PausedWaitingReconnect -> {
                Log.w("NFC", "Link interrupted at ${state.telemetry.progressPercent}% — touch devices again to resume!")
            }
            is TransferState.Completed -> {
                val result = state.result
                Log.i("NFC", "Verified SHA-256: ${result.descriptor.sha256Hex}, file: ${result.payloadFile}")
            }
            is TransferState.RejectedByFilter -> {
                Log.e("NFC", "Rejected (${state.reason}): ${state.message}")
            }
            else -> Unit
        }
    }
}
```

### 4. Sending Data (Text, JSON, Binary, or 1 GB+ Files)

```kotlin
// Send UTF-8 Text
nfcDataLink.prepareSendText(
    text = "Hello World!",
    intentAction = "com.mycompany.ACTION_RECEIVE_NOTE"
)

// Or send a 1 GB+ File with O(1) memory footprint
nfcDataLink.prepareSendFile(
    file = File("/sdcard/Download/large_dataset_1gb.bin"),
    mimeType = "application/octet-stream",
    intentAction = "com.mycompany.ACTION_SYNC_DATASET"
)

// Sync Activity Reader Mode in onResume():
nfcDataLink.syncActivityNfcMode(activity)
```

### 5. Receiving Data with Expected Size, Format & Application Filters

```kotlin
nfcDataLink.prepareReceive(
    ReceiveExpectation(
        allowedFormats = setOf(DataFormat.FILE, DataFormat.BINARY),
        allowedApplicationIds = setOf("com.mycompany.senderapp"),
        requiredIntentAction = "com.mycompany.ACTION_SYNC_DATASET",
        expectedExactBytes = 1_073_741_824L, // Optional exact expected byte count (e.g. 1 GiB)
        maxExpectedBytes = 2L * 1024 * 1024 * 1024 // 2 GiB ceiling
    )
)
nfcDataLink.syncActivityNfcMode(activity)
```

---

## Documentation

- **[Full API & Wire Protocol Specification](docs/API_AND_PROTOCOL_GUIDE.md)**
- **[Agentic Coding & Architecture Guide](AGENTS.md)**

