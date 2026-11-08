# NFCDataLink API & Wire Protocol Guide

This document details the public API of the `:nfc-datalink` module and the underlying ISO 7816-4 APDU wire protocol, security architecture, Forward Error Correction (FEC), and session resumption mechanics.

---

## 1. Public API Reference (`de.hartz.software.nfcdatalink.core`)

### 1.1 `NfcDataLink`
The central coordinator class for all NFC operations.

| Method | Description |
| :--- | :--- |
| `prepareSend(payload: TransferPayload)` | Arms the engine as a Sender (`IsoDep` Reader Mode) for a custom `TransferPayload`. |
| `prepareSendText(text, intentAction, customMetadata)` | Arms a UTF-8 `DataFormat.PLAIN_TEXT` payload. |
| `prepareSendJson(json, intentAction, customMetadata)` | Arms a UTF-8 `DataFormat.UTF8_JSON` payload. |
| `prepareSendBytes(bytes, format, mimeType, fileName, intentAction, customMetadata)` | Arms an in-memory `ByteArray` payload. |
| `prepareSendFile(file, mimeType, intentAction, customMetadata)` | Arms a disk `File` payload using `RandomAccessFile` streaming (supports 1 GB+ with constant heap memory). |
| `prepareSendStream(inputStream, fileName, mimeType, intentAction, customMetadata)` | Spools an `InputStream` to staging storage while computing its SHA-256 digest in a single pass, then arms the transfer. |
| `prepareReceive(expectation: ReceiveExpectation)` | Arms the engine as a Receiver (`HostApduService` HCE mode) enforcing the specified filter expectation. |
| `syncActivityNfcMode(activity: Activity)` | Enables `NfcAdapter.enableReaderMode` when in `SENDER` role or disables it in `RECEIVER` role so HCE receives RF frames. |
| `onActivityPaused(activity: Activity)` | Disables Reader Mode cleanly when the foreground activity pauses. |
| `handleIntent(intent: Intent)` | Optional fallback handler for `ACTION_TECH_DISCOVERED` / `ACTION_TAG_DISCOVERED` intents. |
| `runSimulatedTransfer(payload, expectation, faultConfig)` | Runs an in-memory deterministic transfer over `VirtualApduLink` with configurable fault injection. |
| `cancelAndReset()` | Aborts any active or paused transfer and resets state to `TransferState.Idle`. |

### 1.2 `ReceiveExpectation` (Filtering & Validation)
Receivers use `ReceiveExpectation` to validate incoming handshakes before any payload chunks are accepted:

```kotlin
val expectation = ReceiveExpectation(
    allowedFormats = setOf(DataFormat.PLAIN_TEXT, DataFormat.UTF8_JSON),
    allowedMimeTypes = setOf("text/*", "application/json"),
    allowedApplicationIds = setOf("de.hartz.software.nfcdatalink"),
    requiredIntentAction = "de.hartz.software.nfcdatalink.SYNC",
    expectedExactBytes = null, // Or exact expected byte count, e.g. 4096L
    minExpectedBytes = 1L,
    maxExpectedBytes = 10L * 1024 * 1024 * 1024, // 10 GiB
    customValidator = { descriptor ->
        if (descriptor.customMetadata["schema"] == "v2") {
            FilterDecision.Accepted
        } else {
            FilterDecision.Rejected(RejectionReason.CUSTOM_VALIDATOR_REJECTED, "Unsupported schema")
        }
    }
)
```

If any check fails, the receiver immediately responds with ISO 7816-4 status word `0x6985` (`SW_FILTER_REJECTED`) and a structured `RejectionReason`:
- `FORMAT_NOT_ALLOWED`
- `MIME_TYPE_NOT_ALLOWED`
- `APPLICATION_ID_MISMATCH`
- `INTENT_ACTION_MISMATCH`
- `EXACT_SIZE_MISMATCH`
- `SIZE_TOO_SMALL`
- `SIZE_EXCEEDS_MAXIMUM`
- `INSUFFICIENT_DISK_SPACE`
- `SECURITY_POLICY_VIOLATION`
- `CUSTOM_VALIDATOR_REJECTED`

---

## 2. Wire Protocol Architecture (ISO 7816-4 APDU)

### 2.1 Protocol Phases & Instructions (`INS`)

```mermaid
sequenceDiagram
    participant S as Sender (IsoDep Reader)
    participant R as Receiver (HostApduService)

    S->>R: SELECT AID (CLA=0x00, INS=0xA4)
    R-->>S: 0x9000 + SelectAidBanner (Version, ExtAPDU, MaxMTU)

    alt New Session
        S->>R: INS_HANDSHAKE_INIT (0x10) [Descriptor, ECDH PubKey_S, Config]
        R->>R: Evaluate ReceiveExpectation & Disk Space
        R->>R: Derive ECDH + HKDF-SHA256 Keys
        R-->>S: 0x9000 + HandshakeAccept [NegotiatedMTU, TotalChunks, ECDH PubKey_R, SessionMAC]
    else Resuming Interrupted Session
        S->>R: INS_RESUME_SESSION (0x12) [SessionId, ChallengeNonce, ResumeMAC]
        R->>R: Load .nfcjournal & Verify ResumeMAC
        R-->>S: 0x9000 + ResumeResponse [NextMissingChunkIndex, ChunksCompleted, ResponseMAC]
    end

    loop For each missing chunk i
        S->>R: INS_TRANSFER_CHUNK (0x20) [OuterHeader + RS_FEC(InnerEnvelope + AES_GCM(CompressedChunk))]
        R->>R: Reed-Solomon GF(256) Repair -> CRC-32C -> AES-GCM Decrypt -> Decompress -> Write .nfcpart
        alt Frame Valid or Repaired by FEC
            R-->>S: 0x9000 + ChunkAck [AckIndex, NextMissingIndex, FecRepairedBytes]
        else Unrecoverable Burst Corruption
            R-->>S: 0x6A80 (SW_CORRUPTED_RETRANSMIT)
            S->>R: Retransmit Chunk i (attempt + 1)
        end
    end

    S->>R: INS_COMPLETE_VERIFY (0x30)
    R->>R: Streaming Full-File SHA-256 Verification
    R-->>S: 0x9000 + CompletionMAC
```

### 2.2 Extended Length APDUs & Automatic Short APDU Chaining
- Modern Android NFC controllers support **Extended Length APDUs** (`IsoDep.isExtendedLengthApduSupported == true`), allowing single APDU frames up to 64 KB.
- Older or budget NFC controllers restrict `maxTransceiveLength` to 261 bytes (Short APDUs).
- `NFCDataLink` automatically probes `isExtendedLengthApduSupported` and `maxTransceiveLength` during `SELECT AID`. When a frame exceeds the hardware's single-APDU limit, `NfcSenderProtocolEngine` transparently fragments the command using **ISO 7816-4 Command Chaining (`CLA = 0x90` for non-final fragments, `CLA = 0x80` for the final fragment)**, and `ApduCommandProcessor` reassembles the fragments before executing the instruction.

### 2.3 Reed-Solomon $\text{GF}(2^8)$ Forward Error Correction & Interleaving
- Each chunk envelope is protected by an inner `CRC-32C` checksum and then encoded with a systematic **Reed-Solomon code over $\text{GF}(2^8)$** (primitive polynomial $x^8 + x^4 + x^3 + x^2 + 1$, `0x11D`).
- To protect against contiguous RF burst noise on the NFC interface, data bytes are striped across codewords (cross-block byte interleaving) before transmission.
- Upon reception, syndromes $S_0 \dots S_{2t-1}$ are evaluated:
  - If all syndromes are zero, the frame is error-free ($O(n)$ fast path).
  - If syndromes are non-zero, **Berlekamp-Massey** locates the error polynomial $\Lambda(x)$, **Chien search** finds the corrupted byte positions, and **Forney's algorithm** repairs up to $t = \text{parityBytes}/2$ corrupted bytes per codeword block in-place—saving a costly NFC round-trip retransmission.

