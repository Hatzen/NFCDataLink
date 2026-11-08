# NFCDataLink — Agentic Coding Guide & Architecture Reference

`NFCDataLink` is a production-grade, high-reliability Android NFC data transfer framework and Google Play Store application. It enables transferring payloads of any size—from short text/JSON messages to multi-gigabyte binary files—purely over NFC between any two Android devices across all supported Android API versions (`minSdk = 21` through `targetSdk = 35`).

---

## 1. Module Architecture

The repository is structured as a multi-module Gradle project:

| Module | Type | Namespace | Responsibility |
| :--- | :--- | :--- | :--- |
| **`:nfc-datalink`** | `com.android.library` | `de.hartz.software.nfcdatalink.core` | Reusable, zero-UI library module that can be embedded in any Android application. Provides the public `NfcDataLink` API, ISO-DEP/HCE transport, handshake negotiation, ECDH+AES-256-GCM encryption, streaming compression, Reed-Solomon GF(256) FEC + CRC-32C + ARQ error recovery, application/intent filtering, and disk-backed resumable session storage. |
| **`:app`** | `com.android.application` | `de.hartz.software.nfcdatalink` | Production-ready Google Play Store showcase & utility app built with Jetpack Compose (Material 3). Provides interactive modes for sending/receiving text, structured JSON, binary payloads, and large files, real-time link telemetry, filter & security configuration, and an interactive NFC link simulator/diagnostics suite. |

---

## 2. Quick Commands (Windows PowerShell)

Always run Gradle via the wrapper from the repository root:

- **Run all unit & protocol simulation tests**:
  `.\gradlew.bat test`
- **Run `:nfc-datalink` library unit tests only**:
  `.\gradlew.bat :nfc-datalink:testDebugUnitTest`
- **Run Android Lint across all modules**:
  `.\gradlew.bat lintDebug`
- **Build library AAR and app APKs (Debug + R8 Minified Release)**:
  `.\gradlew.bat :nfc-datalink:assembleRelease :app:assembleDebug :app:assembleRelease`
- **Full verification suite (Skill script)**:
  `powershell -ExecutionPolicy Bypass -File .agents\skills\verify-workspace\scripts\verify.ps1`

---

## 3. Core Technical Invariants

1. **Universal Android API Compatibility (`minSdk 21` to `targetSdk 35`)**:
   - Android Beam (`NfcAdapter.setNdefPushMessage`) was deprecated in API 29 and removed in API 34.
   - `NFCDataLink` uses **ISO-DEP Reader Mode (`NfcAdapter.enableReaderMode` + `IsoDep`)** paired with **Host Card Emulation (`HostApduService`)**, which is supported universally across all Android versions since API 19.
   - Dynamically negotiates APDU frame size (`maxTransceiveLength` and `isExtendedLengthApduSupported`), supporting up to 64 KB Extended APDUs where hardware permits and seamlessly falling back to standard 255-byte Short APDUs with ISO 7816-4 chaining.

2. **Gigabyte-Scale Streaming without Heap Exhaustion**:
   - Never load entire payloads into `ByteArray` in memory when transferring large payloads (`FILE` or `STREAM`).
   - All large transfers use `PayloadStorage` backed by random-access disk files (`RandomAccessFile` / chunked file store) with bounded in-memory chunk buffers and a persisted `BitSet` completion journal.

3. **100% Secure by Default**:
   - Every session performs an **Ephemeral ECDH (`secp256r1`)** key exchange during the `HANDSHAKE` phase, derives session keys via **HKDF-SHA256** (bound to session ID, protocol version, and optional pre-shared authentication token/PIN), and encrypts every payload chunk with **AES-256-GCM** using deterministic, non-repeating 96-bit nonces (`sessionSalt xor (direction || chunkIndex || attempt)`).
   - End-to-end payload integrity is verified via streaming **SHA-256** digest comparison upon transfer completion.

4. **Multi-Layer Error Detection, Forward Error Correction (FEC), and ARQ**:
   - **Layer 1 (Frame Integrity)**: CRC-32C checksum + AES-256-GCM 128-bit authentication tag on every frame.
   - **Layer 2 (Intra-Chunk Byte-Level FEC)**: Reed-Solomon / Vandermonde GF(256) parity encoding capable of correcting corrupted sub-blocks in-place without requiring an NFC round-trip retransmission.
   - **Layer 3 (Sliding-Window / Selective-Repeat ARQ)**: Corrupted or lost frames that exceed FEC capacity trigger immediate `NACK` / selective retransmission with adaptive chunk sizing if link quality degrades.

5. **Seamless Interruption Handling & Anytime Reconnect**:
   - Physical separation (`TagLostException`, `IOException`, or `HostApduService.onDeactivated`) never aborts an active transfer; the session transitions to `TransferState.PausedWaitingReconnect`.
   - Session metadata and the received-chunk bitmap are journaled to disk. When the devices touch again (even after app restart if configured with persistent session directory), the `RESUME` handshake verifies the session HMAC and resumes from the exact missing chunk index.

