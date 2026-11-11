package de.hartz.software.nfcdatalink.core.protocol

import de.hartz.software.nfcdatalink.core.compression.ChunkCompressor
import de.hartz.software.nfcdatalink.core.crypto.NfcCryptoEngine
import de.hartz.software.nfcdatalink.core.model.NfcTransferException
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import de.hartz.software.nfcdatalink.core.model.TransferResult
import de.hartz.software.nfcdatalink.core.model.TransferRole
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.model.TransferTelemetry
import de.hartz.software.nfcdatalink.core.storage.TransferPayload
import de.hartz.software.nfcdatalink.core.transport.ApduTransceiver
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Sender-side NFC transfer state machine and ISO 7816-4 APDU initiator engine.
 *
 * Supports:
 * - Automatic Extended Length vs. Short APDU probing and ISO 7816-4 command chaining
 * - Ephemeral ECDH (`secp256r1`) + `HKDF-SHA256` + `AES-256-GCM` encryption
 * - Adaptive per-chunk compression and Reed-Solomon GF(256) Forward Error Correction
 * - Selective-Repeat ARQ retransmission on corrupted frames
 * - Seamless session checkpointing and `INS_RESUME_SESSION` reconnection when NFC contact is lost
 */
class NfcSenderProtocolEngine(
    private val config: TransferConfig,
    private val stagingDirectory: File,
    private val onStateChanged: (TransferState) -> Unit
) {
    private data class SenderSessionContext(
        val payload: TransferPayload,
        val negotiatedChunkSize: Int,
        val totalChunks: Int,
        val extendedApduActive: Boolean,
        val cryptoEngine: NfcCryptoEngine?,
        val startedAtMs: Long,
        var chunksCompleted: Int = 0,
        var nextChunkIndex: Int = 0,
        var wireBytesSent: Long = 0L,
        var fecRepairsReportedByPeer: Int = 0,
        var crcRetransmissionsCount: Int = 0,
        var reconnectCount: Int = 0
    )

    private var activeSession: SenderSessionContext? = null
    private var handshakeReconnectCount: Int = 0
    private val secureRandom = SecureRandom()

    /**
     * Resets any active or paused sender session.
     */
    @Synchronized
    fun resetSession() {
        activeSession = null
        handshakeReconnectCount = 0
        onStateChanged(TransferState.Idle)
    }

    /**
     * Arms the engine to send [payload] as soon as an NFC peer connects, or resumes if [payload]
     * matches an existing paused session.
     */
    @Synchronized
    fun prepareTransfer(payload: TransferPayload) {
        val current = activeSession
        if (current == null || current.payload.descriptor.sessionId != payload.descriptor.sessionId) {
            activeSession = null
            handshakeReconnectCount = 0
            onStateChanged(
                TransferState.WaitingForPeer(
                    role = TransferRole.SENDER,
                    descriptor = payload.descriptor
                )
            )
        }
    }

    /**
     * Executes or resumes the transfer of [payload] over the connected [transceiver].
     *
     * If the physical NFC link is interrupted mid-transfer (`IOException` / `TagLostException`),
     * the session state is preserved in [activeSession] and [TransferState.PausedWaitingReconnect]
     * is emitted so calling [executeOrResumeTransfer] again upon re-tapping continues seamlessly
     * from the exact unacknowledged chunk.
     */
    @Synchronized
    fun executeOrResumeTransfer(
        payload: TransferPayload,
        transceiver: ApduTransceiver
    ): TransferState {
        return try {
            // 1. Select AID (primary, fallback to secondary if needed)
            var selectApdu = ApduConstants.buildSelectAidApdu(config.aidHex)
            var selectResp = transceiver.transceive(selectApdu)
            var selectSw = ApduConstants.extractStatusWord(selectResp)
            if (selectSw != ApduConstants.SW_OK && config.aidHex != de.hartz.software.nfcdatalink.core.model.TransferConfig.SECONDARY_AID_HEX) {
                val secondaryApdu = ApduConstants.buildSelectAidApdu(de.hartz.software.nfcdatalink.core.model.TransferConfig.SECONDARY_AID_HEX)
                val secondaryResp = transceiver.transceive(secondaryApdu)
                val secondarySw = ApduConstants.extractStatusWord(secondaryResp)
                if (secondarySw == ApduConstants.SW_OK) {
                    selectResp = secondaryResp
                    selectSw = secondarySw
                }
            }
            if (selectSw != ApduConstants.SW_OK) {
                return failUnrecoverable(
                    NfcTransferException.ErrorCode.HANDSHAKE_FAILED,
                    "SELECT AID failed with status word 0x${selectSw.toString(16)}"
                )
            }
            val peerBanner = ProtocolSerializer.decodeSelectBanner(
                ApduConstants.extractResponseBody(selectResp)
            )
            if (peerBanner.protocolVersion != ApduConstants.PROTOCOL_VERSION) {
                return failUnrecoverable(
                    NfcTransferException.ErrorCode.PROTOCOL_VERSION_MISMATCH,
                    "Unsupported peer protocol version: ${peerBanner.protocolVersion}"
                )
            }

            val canUseExtendedApdu = transceiver.isExtendedLengthApduSupported &&
                peerBanner.extendedApduSupported &&
                transceiver.maxTransceiveLength > 512

            // 2. Check if we can resume an interrupted session
            var session = activeSession?.takeIf {
                it.payload.descriptor.sessionId == payload.descriptor.sessionId
            }

            if (session != null) {
                val resumed = tryResumeSession(session, transceiver, canUseExtendedApdu)
                if (!resumed) {
                    session = null
                    activeSession = null
                }
            }

            // 3. Perform fresh handshake if not resuming
            if (session == null) {
                val newSession = performFreshHandshake(
                    payload = payload,
                    transceiver = transceiver,
                    canUseExtendedApdu = canUseExtendedApdu,
                    peerMaxApdu = peerBanner.maxApduBytes
                ) ?: return currentTerminalState
                session = newSession
                activeSession = newSession
            }

            // 4. Stream chunks from `session.nextChunkIndex`
            while (session.nextChunkIndex in 0 until session.totalChunks) {
                val chunkIdx = session.nextChunkIndex
                val rawChunk = payload.readChunk(chunkIdx, session.negotiatedChunkSize)
                val compressed = ChunkCompressor.compress(rawChunk, config.compressionMode)

                var delivered = false
                val sessionCrypto = session.cryptoEngine
                for (attempt in 0 until config.maxRetriesPerChunk) {
                    val encryptedOrCompressed = if (config.securityConfig.encryptionEnabled && sessionCrypto != null) {
                        val aad = ProtocolSerializer.buildChunkAssociatedData(
                            sessionId = payload.descriptor.sessionId,
                            chunkIndex = chunkIdx,
                            uncompressedLength = rawChunk.size,
                            isCompressed = compressed.isCompressed,
                            compressionMode = compressed.effectiveMode
                        )
                        sessionCrypto.encryptChunk(
                            plaintext = compressed.payload,
                            chunkIndex = chunkIdx,
                            attempt = attempt,
                            associatedData = aad
                        )
                    } else {
                        compressed.payload
                    }

                    val envelope = ProtocolSerializer.ChunkWireEnvelope(
                        chunkIndex = chunkIdx,
                        attempt = attempt,
                        uncompressedLength = rawChunk.size,
                        isCompressed = compressed.isCompressed,
                        compressionMode = compressed.effectiveMode,
                        payloadBytes = encryptedOrCompressed
                    )
                    val wireFrame = ProtocolSerializer.encodeChunkFrame(envelope, config.fecLevel)
                    val resp = sendCommandWithChaining(
                        transceiver = transceiver,
                        ins = ApduConstants.INS_TRANSFER_CHUNK,
                        payload = wireFrame,
                        useExtendedApdu = canUseExtendedApdu
                    )
                    val sw = ApduConstants.extractStatusWord(resp)
                    if (sw == ApduConstants.SW_OK) {
                        val ack = ProtocolSerializer.decodeChunkAck(ApduConstants.extractResponseBody(resp))
                        session.wireBytesSent += wireFrame.size
                        session.chunksCompleted = ack.chunksCompleted
                        session.nextChunkIndex = ack.nextMissingChunkIndex
                        session.fecRepairsReportedByPeer += ack.fecRepairedBytesInChunk
                        onStateChanged(TransferState.Transferring(buildTelemetry(session)))
                        delivered = true
                        break
                    } else if (sw == ApduConstants.SW_CORRUPTED_RETRANSMIT) {
                        session.crcRetransmissionsCount++
                        onStateChanged(TransferState.Transferring(buildTelemetry(session)))
                    } else {
                        return failUnrecoverable(
                            NfcTransferException.ErrorCode.CORRUPTED_FRAME_UNRECOVERABLE,
                            "Chunk #$chunkIdx failed with status word 0x${sw.toString(16)}"
                        )
                    }
                }

                if (!delivered) {
                    return failUnrecoverable(
                        NfcTransferException.ErrorCode.CORRUPTED_FRAME_UNRECOVERABLE,
                        "Chunk #$chunkIdx exceeded max retries (${config.maxRetriesPerChunk})"
                    )
                }
            }

            // 5. Finalize and verify end-to-end SHA-256
            val finalTelemetry = buildTelemetry(session)
            onStateChanged(TransferState.VerifyingIntegrity(finalTelemetry))

            val completeResp = sendCommandWithChaining(
                transceiver = transceiver,
                ins = ApduConstants.INS_COMPLETE_VERIFY,
                payload = ByteArray(0),
                useExtendedApdu = false
            )
            val completeSw = ApduConstants.extractStatusWord(completeResp)
            if (completeSw != ApduConstants.SW_OK) {
                return failUnrecoverable(
                    NfcTransferException.ErrorCode.INTEGRITY_DIGEST_MISMATCH,
                    "Receiver reported integrity verification failure (0x${completeSw.toString(16)})"
                )
            }

            val peerCompletionMac = ProtocolSerializer.verifyAndStripCrc32c(
                ApduConstants.extractResponseBody(completeResp)
            )
            val finalSessionCrypto = session.cryptoEngine
            if (config.securityConfig.encryptionEnabled && finalSessionCrypto != null) {
                val expectedMac = finalSessionCrypto.computeSessionMac(
                    ("COMPLETE:" + payload.descriptor.sessionId + ":" + payload.descriptor.sha256Hex)
                        .toByteArray(Charsets.UTF_8)
                )
                if (!MessageDigest.isEqual(expectedMac, peerCompletionMac)) {
                    return failUnrecoverable(
                        NfcTransferException.ErrorCode.SECURITY_AUTH_FAILED,
                        "Completion MAC verification failed"
                    )
                }
            }

            val resultFile = payload.backingFile ?: run {
                if (!stagingDirectory.exists()) stagingDirectory.mkdirs()
                val out = File(stagingDirectory, "sent_${payload.descriptor.sessionId}.bin")
                out.writeBytes(payload.readChunk(0, payload.descriptor.totalBytes.toInt()))
                out
            }

            val durationMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(1L)
            val completedState = TransferState.Completed(
                TransferResult(
                    descriptor = payload.descriptor,
                    role = TransferRole.SENDER,
                    payloadFile = resultFile,
                    telemetry = finalTelemetry,
                    durationMs = durationMs
                )
            )
            activeSession = null
            onStateChanged(completedState)
            completedState
        } catch (ioe: IOException) {
            // Link interrupted (e.g. TagLostException when phones drift apart)
            val session = activeSession
            if (session != null) {
                session.reconnectCount++
                val paused = TransferState.PausedWaitingReconnect(
                    telemetry = buildTelemetry(session),
                    reason = ioe.message ?: "NFC connection interrupted; bring devices together to resume"
                )
                onStateChanged(paused)
                paused
            } else {
                handshakeReconnectCount++
                val paused = TransferState.PausedWaitingReconnect(
                    telemetry = TransferTelemetry(
                        sessionId = payload.descriptor.sessionId,
                        role = TransferRole.SENDER,
                        descriptor = payload.descriptor,
                        bytesTransferred = 0L,
                        totalBytes = payload.descriptor.totalBytes,
                        chunksCompleted = 0,
                        totalChunks = 1,
                        negotiatedChunkBytes = config.fallbackShortChunkBytes,
                        extendedApduActive = false,
                        throughputBytesPerSec = 0L,
                        estimatedRemainingMs = 0L,
                        compressionRatio = 1.0f,
                        fecRepairsCount = 0,
                        crcRetransmissionsCount = 0,
                        reconnectCount = handshakeReconnectCount,
                        encrypted = config.securityConfig.encryptionEnabled
                    ),
                    reason = "Handshake interrupted (${ioe.message ?: "Tag lost"}); hold devices still to reconnect"
                )
                onStateChanged(paused)
                paused
            }
        }
    }

    private var currentTerminalState: TransferState = TransferState.Idle

    private fun performFreshHandshake(
        payload: TransferPayload,
        transceiver: ApduTransceiver,
        canUseExtendedApdu: Boolean,
        peerMaxApdu: Int
    ): SenderSessionContext? {
        onStateChanged(TransferState.Handshaking(TransferRole.SENDER, payload.descriptor.sessionId))

        val maxHardwareFrame = minOf(transceiver.maxTransceiveLength, peerMaxApdu)
        val proposedChunkSize = if (canUseExtendedApdu) {
            minOf(config.preferredExtendedChunkBytes, (maxHardwareFrame - 512).coerceAtLeast(256))
        } else {
            config.fallbackShortChunkBytes
        }

        val senderKeyPair = if (config.securityConfig.encryptionEnabled) {
            NfcCryptoEngine.generateEphemeralKeyPair()
        } else {
            null
        }
        val senderPubKeyBytes = senderKeyPair?.public?.encoded ?: ByteArray(0)

        val initFrame = ProtocolSerializer.HandshakeInitFrame(
            protocolVersion = ApduConstants.PROTOCOL_VERSION,
            descriptor = payload.descriptor,
            proposedChunkSize = proposedChunkSize,
            compressionMode = config.compressionMode,
            fecLevel = config.fecLevel,
            encryptionEnabled = config.securityConfig.encryptionEnabled,
            senderPublicKeyBytes = senderPubKeyBytes
        )

        val resp = sendCommandWithChaining(
            transceiver = transceiver,
            ins = ApduConstants.INS_HANDSHAKE_INIT,
            payload = ProtocolSerializer.encodeHandshakeInit(initFrame),
            useExtendedApdu = false
        )
        val sw = ApduConstants.extractStatusWord(resp)
        val respBody = ApduConstants.extractResponseBody(resp)

        if (sw == ApduConstants.SW_FILTER_REJECTED) {
            val reject = ProtocolSerializer.decodeHandshakeReject(respBody)
            val rejectedState = TransferState.RejectedByFilter(
                descriptor = payload.descriptor,
                reason = reject.reason,
                message = reject.message
            )
            currentTerminalState = rejectedState
            onStateChanged(rejectedState)
            return null
        }

        if (sw != ApduConstants.SW_OK) {
            currentTerminalState = failUnrecoverable(
                NfcTransferException.ErrorCode.HANDSHAKE_FAILED,
                "Handshake rejected with status word 0x${sw.toString(16)}"
            )
            return null
        }

        val accept = ProtocolSerializer.decodeHandshakeAccept(respBody)
        val cryptoEngine = if (config.securityConfig.encryptionEnabled && senderKeyPair != null) {
            val engine = try {
                NfcCryptoEngine.establishSession(
                    localKeyPair = senderKeyPair,
                    peerPublicKeyBytes = accept.receiverPublicKeyBytes,
                    senderPublicKeyBytes = senderPubKeyBytes,
                    receiverPublicKeyBytes = accept.receiverPublicKeyBytes,
                    sessionId = payload.descriptor.sessionId,
                    sharedPassphrase = config.securityConfig.sharedPassphrase
                )
            } catch (e: Exception) {
                currentTerminalState = failUnrecoverable(
                    NfcTransferException.ErrorCode.SECURITY_AUTH_FAILED,
                    "ECDH key establishment failed: ${e.message}"
                )
                return null
            }

            val macContext = ApduCommandProcessor.buildHandshakeMacContext(
                sessionId = payload.descriptor.sessionId,
                negotiatedChunkSize = accept.negotiatedChunkSize,
                totalChunks = accept.totalChunks,
                sha256Hex = payload.descriptor.sha256Hex
            )
            if (!engine.verifySessionMac(macContext, accept.sessionMac)) {
                currentTerminalState = failUnrecoverable(
                    NfcTransferException.ErrorCode.SECURITY_AUTH_FAILED,
                    "Handshake authentication MAC mismatch (invalid passphrase or MITM detected)"
                )
                return null
            }
            engine
        } else {
            null
        }

        val session = SenderSessionContext(
            payload = payload,
            negotiatedChunkSize = accept.negotiatedChunkSize,
            totalChunks = accept.totalChunks,
            extendedApduActive = canUseExtendedApdu,
            cryptoEngine = cryptoEngine,
            startedAtMs = System.currentTimeMillis(),
            reconnectCount = handshakeReconnectCount
        )
        onStateChanged(TransferState.Transferring(buildTelemetry(session)))
        return session
    }

    private fun tryResumeSession(
        session: SenderSessionContext,
        transceiver: ApduTransceiver,
        canUseExtendedApdu: Boolean
    ): Boolean {
        val challengeNonce = secureRandom.nextLong()
        val reqMac = if (config.securityConfig.encryptionEnabled && session.cryptoEngine != null) {
            val reqContext = ApduCommandProcessor.buildResumeMacContext(
                "REQ",
                session.payload.descriptor.sessionId,
                challengeNonce,
                0
            )
            session.cryptoEngine.computeSessionMac(reqContext)
        } else {
            ByteArray(0)
        }

        val reqFrame = ProtocolSerializer.ResumeRequestFrame(
            sessionId = session.payload.descriptor.sessionId,
            challengeNonce = challengeNonce,
            resumeMac = reqMac
        )
        val resp = sendCommandWithChaining(
            transceiver = transceiver,
            ins = ApduConstants.INS_RESUME_SESSION,
            payload = ProtocolSerializer.encodeResumeRequest(reqFrame),
            useExtendedApdu = false
        )
        val sw = ApduConstants.extractStatusWord(resp)
        if (sw != ApduConstants.SW_OK) {
            return false
        }

        val resumeResp = ProtocolSerializer.decodeResumeResponse(ApduConstants.extractResponseBody(resp))
        if (config.securityConfig.encryptionEnabled && session.cryptoEngine != null) {
            val respContext = ApduCommandProcessor.buildResumeMacContext(
                "RESP",
                session.payload.descriptor.sessionId,
                challengeNonce,
                resumeResp.nextMissingChunkIndex
            )
            if (!session.cryptoEngine.verifySessionMac(respContext, resumeResp.responseMac)) {
                return false
            }
        }

        session.reconnectCount++
        session.chunksCompleted = resumeResp.chunksCompleted
        session.nextChunkIndex = resumeResp.nextMissingChunkIndex
        onStateChanged(TransferState.Transferring(buildTelemetry(session)))
        return true
    }

    /**
     * Sends a command instruction and payload, automatically utilizing a single Extended APDU
     * when supported and fitting within `maxTransceiveLength`, or splitting into ISO 7816-4
     * Chained Short APDUs (`CLA = 0x90` for non-final fragments, `CLA = 0x80` for final fragment).
     */
    private fun sendCommandWithChaining(
        transceiver: ApduTransceiver,
        ins: Byte,
        payload: ByteArray,
        useExtendedApdu: Boolean
    ): ByteArray {
        val maxSinglePayload = if (useExtendedApdu) {
            (transceiver.maxTransceiveLength - 9).coerceIn(240, 65_500)
        } else {
            240
        }

        if (payload.size <= maxSinglePayload) {
            val apdu = ApduConstants.buildCommandApdu(
                cla = ApduConstants.CLA_PROPRIETARY,
                ins = ins,
                payload = payload
            )
            return transceiver.transceive(apdu)
        }

        var offset = 0
        var lastResponse = ByteArray(0)
        while (offset < payload.size) {
            val end = minOf(offset + maxSinglePayload, payload.size)
            val isFinal = (end == payload.size)
            val cla = if (isFinal) ApduConstants.CLA_PROPRIETARY else ApduConstants.CLA_PROPRIETARY_CHAINING
            val slice = payload.copyOfRange(offset, end)
            val apdu = ApduConstants.buildCommandApdu(
                cla = cla,
                ins = ins,
                payload = slice
            )
            lastResponse = transceiver.transceive(apdu)
            val sw = ApduConstants.extractStatusWord(lastResponse)
            if (!isFinal && sw != ApduConstants.SW_CHAIN_CONTINUE && sw != ApduConstants.SW_OK) {
                return lastResponse
            }
            offset = end
        }
        return lastResponse
    }

    private fun buildTelemetry(session: SenderSessionContext): TransferTelemetry {
        val elapsedMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(1L)
        val totalBytes = session.payload.descriptor.totalBytes
        val bytesDone = if (session.chunksCompleted >= session.totalChunks) {
            totalBytes
        } else {
            (session.chunksCompleted.toLong() * session.negotiatedChunkSize.toLong()).coerceAtMost(totalBytes)
        }
        val throughput = (bytesDone * 1000L) / elapsedMs
        val remainingBytes = (totalBytes - bytesDone).coerceAtLeast(0L)
        val etaMs = if (throughput > 0L) (remainingBytes * 1000L) / throughput else 0L
        val ratio = if (bytesDone > 0L && session.wireBytesSent > 0L) {
            session.wireBytesSent.toFloat() / bytesDone.toFloat()
        } else {
            1.0f
        }

        return TransferTelemetry(
            sessionId = session.payload.descriptor.sessionId,
            role = TransferRole.SENDER,
            descriptor = session.payload.descriptor,
            bytesTransferred = bytesDone,
            totalBytes = totalBytes,
            chunksCompleted = session.chunksCompleted,
            totalChunks = session.totalChunks,
            negotiatedChunkBytes = session.negotiatedChunkSize,
            extendedApduActive = session.extendedApduActive,
            throughputBytesPerSec = throughput,
            estimatedRemainingMs = etaMs,
            compressionRatio = ratio,
            fecRepairsCount = session.fecRepairsReportedByPeer,
            crcRetransmissionsCount = session.crcRetransmissionsCount,
            reconnectCount = session.reconnectCount,
            encrypted = config.securityConfig.encryptionEnabled
        )
    }

    private fun failUnrecoverable(
        code: NfcTransferException.ErrorCode,
        message: String
    ): TransferState.Failed {
        val state = TransferState.Failed(
            error = NfcTransferException(code, message),
            canRetryOrResume = false
        )
        currentTerminalState = state
        activeSession = null
        onStateChanged(state)
        return state
    }
}

