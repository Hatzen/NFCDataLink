package de.hartz.software.nfcdatalink.core.protocol

import de.hartz.software.nfcdatalink.core.compression.ChunkCompressor
import de.hartz.software.nfcdatalink.core.crypto.NfcCryptoEngine
import de.hartz.software.nfcdatalink.core.model.FilterDecision
import de.hartz.software.nfcdatalink.core.model.NfcTransferException
import de.hartz.software.nfcdatalink.core.model.ReceiveExpectation
import de.hartz.software.nfcdatalink.core.model.RejectionReason
import de.hartz.software.nfcdatalink.core.model.TransferConfig
import de.hartz.software.nfcdatalink.core.model.TransferResult
import de.hartz.software.nfcdatalink.core.model.TransferRole
import de.hartz.software.nfcdatalink.core.model.TransferState
import de.hartz.software.nfcdatalink.core.model.TransferTelemetry
import de.hartz.software.nfcdatalink.core.storage.ActiveReceiverSession
import de.hartz.software.nfcdatalink.core.storage.ReceiverSessionStore
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Receiver-side ISO 7816-4 APDU command processor.
 *
 * Processes incoming APDUs from Android's `HostApduService` (or `VirtualApduLink`), managing:
 * - Transparent ISO 7816-4 command chaining reassembly
 * - Handshake negotiation, ECDH key agreement, and [ReceiveExpectation] filtering
 * - Authenticated session resumption (`INS_RESUME_SESSION`) after link interruptions
 * - Reed-Solomon GF(256) FEC repair, CRC-32C verification, AES-256-GCM decryption, and decompression
 * - Full-stream SHA-256 integrity verification upon completion
 */
class ApduCommandProcessor(
    private val config: TransferConfig,
    private val sessionStore: ReceiverSessionStore,
    private val onStateChanged: (TransferState) -> Unit
) {
    @Volatile
    var currentExpectation: ReceiveExpectation = ReceiveExpectation()

    private val chainingBuffer = ByteArrayOutputStream()
    private var chainingIns: Byte = 0
    private var currentSessionId: String? = null
    private var sessionStartTimeMs: Long = 0L

    /**
     * Processes a single raw command APDU and returns the response APDU (including trailing SW1-SW2).
     */
    @Synchronized
    fun processCommandApdu(commandApdu: ByteArray): ByteArray {
        return try {
            val parsed = ApduConstants.parseCommandApdu(commandApdu)

            // Handle ISO 7816-4 SELECT AID
            if (parsed.cla == ApduConstants.CLA_ISO && parsed.ins == ApduConstants.INS_SELECT_AID) {
                chainingBuffer.reset()
                val banner = ProtocolSerializer.SelectAidBanner(
                    protocolVersion = ApduConstants.PROTOCOL_VERSION,
                    extendedApduSupported = config.extendedApduSupported,
                    maxApduBytes = if (config.extendedApduSupported) 65_535 else 255
                )
                return ApduConstants.buildResponse(
                    ProtocolSerializer.encodeSelectBanner(banner),
                    ApduConstants.SW_OK
                )
            }

            // Handle ISO 7816-4 Command Chaining (CLA bit 0x10 set)
            val isChainedFragment = (parsed.cla.toInt() and 0x10) != 0
            if (isChainedFragment) {
                if (chainingBuffer.size() == 0) {
                    chainingIns = parsed.ins
                } else if (chainingIns != parsed.ins) {
                    chainingBuffer.reset()
                    return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
                }
                if (chainingBuffer.size() + parsed.data.size > MAX_REASSEMBLED_FRAME_BYTES) {
                    chainingBuffer.reset()
                    return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
                }
                chainingBuffer.write(parsed.data)
                return ApduConstants.buildResponse(sw = ApduConstants.SW_CHAIN_CONTINUE)
            }

            val fullData = if (chainingBuffer.size() > 0) {
                if (chainingIns != parsed.ins) {
                    chainingBuffer.reset()
                    return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
                }
                chainingBuffer.write(parsed.data)
                val combined = chainingBuffer.toByteArray()
                chainingBuffer.reset()
                combined
            } else {
                parsed.data
            }

            when (parsed.ins) {
                ApduConstants.INS_HANDSHAKE_INIT -> handleHandshakeInit(fullData)
                ApduConstants.INS_RESUME_SESSION -> handleResumeSession(fullData)
                ApduConstants.INS_TRANSFER_CHUNK -> handleTransferChunk(fullData)
                ApduConstants.INS_COMPLETE_VERIFY -> handleCompleteVerify()
                ApduConstants.INS_ABORT_SESSION -> {
                    currentSessionId?.let { sessionStore.removeSession(it) }
                    currentSessionId = null
                    onStateChanged(TransferState.Idle)
                    ApduConstants.buildResponse(sw = ApduConstants.SW_OK)
                }
                else -> ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
            }
        } catch (e: Exception) {
            ApduConstants.buildResponse(sw = ApduConstants.SW_INTERNAL_ERROR)
        }
    }

    /**
     * Invoked when the physical NFC link is lost (`HostApduService.onDeactivated`).
     * Transitions active transfers to [TransferState.PausedWaitingReconnect] without losing progress.
     */
    @Synchronized
    fun onLinkDeactivated() {
        chainingBuffer.reset()
        val sessionId = currentSessionId ?: return
        val session = sessionStore.getOrLoadSession(sessionId) ?: return
        if (!session.isAllChunksReceived()) {
            session.saveJournal()
            onStateChanged(
                TransferState.PausedWaitingReconnect(
                    telemetry = buildTelemetry(session),
                    reason = "NFC RF field interrupted; touch devices again at any time to resume"
                )
            )
        }
    }

    private fun handleHandshakeInit(data: ByteArray): ByteArray {
        val initFrame = try {
            ProtocolSerializer.decodeHandshakeInit(data)
        } catch (e: Exception) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_CORRUPTED_RETRANSMIT)
        }

        if (initFrame.protocolVersion != ApduConstants.PROTOCOL_VERSION) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
        }

        // Enforce security policy
        if (config.securityConfig.encryptionEnabled && !initFrame.encryptionEnabled) {
            val reject = ProtocolSerializer.HandshakeRejectFrame(
                reason = RejectionReason.SECURITY_POLICY_VIOLATION,
                message = "Receiver requires ECDH+AES-256-GCM encryption"
            )
            onStateChanged(
                TransferState.RejectedByFilter(
                    descriptor = initFrame.descriptor,
                    reason = RejectionReason.SECURITY_POLICY_VIOLATION,
                    message = reject.message
                )
            )
            return ApduConstants.buildResponse(
                ProtocolSerializer.encodeHandshakeReject(reject),
                ApduConstants.SW_FILTER_REJECTED
            )
        }

        // Evaluate application, intent, format, MIME, and byte-size filters
        val filterDecision = currentExpectation.evaluate(
            descriptor = initFrame.descriptor,
            availableDiskBytes = sessionStore.availableDiskBytes
        )
        if (filterDecision is FilterDecision.Rejected) {
            val reject = ProtocolSerializer.HandshakeRejectFrame(
                reason = filterDecision.reason,
                message = filterDecision.message
            )
            onStateChanged(
                TransferState.RejectedByFilter(
                    descriptor = initFrame.descriptor,
                    reason = filterDecision.reason,
                    message = filterDecision.message
                )
            )
            return ApduConstants.buildResponse(
                ProtocolSerializer.encodeHandshakeReject(reject),
                ApduConstants.SW_FILTER_REJECTED
            )
        }

        onStateChanged(TransferState.Handshaking(TransferRole.RECEIVER, initFrame.descriptor.sessionId))

        val negotiatedChunkSize = initFrame.proposedChunkSize.coerceIn(32, config.preferredExtendedChunkBytes)
        val totalBytes = initFrame.descriptor.totalBytes
        val totalChunks = if (totalBytes == 0L) {
            1
        } else {
            ((totalBytes + negotiatedChunkSize - 1L) / negotiatedChunkSize).toInt()
        }

        val receiverPubKeyBytes: ByteArray
        val cryptoEngine: NfcCryptoEngine?
        val sessionMac: ByteArray

        if (initFrame.encryptionEnabled) {
            val receiverKeyPair = NfcCryptoEngine.generateEphemeralKeyPair()
            receiverPubKeyBytes = receiverKeyPair.public.encoded
            val establishedCrypto = try {
                NfcCryptoEngine.establishSession(
                    localKeyPair = receiverKeyPair,
                    peerPublicKeyBytes = initFrame.senderPublicKeyBytes,
                    senderPublicKeyBytes = initFrame.senderPublicKeyBytes,
                    receiverPublicKeyBytes = receiverPubKeyBytes,
                    sessionId = initFrame.descriptor.sessionId,
                    sharedPassphrase = config.securityConfig.sharedPassphrase
                )
            } catch (e: Exception) {
                return ApduConstants.buildResponse(sw = ApduConstants.SW_SECURITY_NOT_SATISFIED)
            }
            val macContext = buildHandshakeMacContext(
                sessionId = initFrame.descriptor.sessionId,
                negotiatedChunkSize = negotiatedChunkSize,
                totalChunks = totalChunks,
                sha256Hex = initFrame.descriptor.sha256Hex
            )
            cryptoEngine = establishedCrypto
            sessionMac = establishedCrypto.computeSessionMac(macContext)
        } else {
            receiverPubKeyBytes = ByteArray(0)
            cryptoEngine = null
            sessionMac = ByteArray(0)
        }

        val session = sessionStore.createOrReplaceSession(
            descriptor = initFrame.descriptor,
            chunkSize = negotiatedChunkSize,
            totalChunks = totalChunks,
            compressionMode = initFrame.compressionMode,
            fecLevel = initFrame.fecLevel,
            encrypted = initFrame.encryptionEnabled,
            cryptoEngine = cryptoEngine
        )

        currentSessionId = initFrame.descriptor.sessionId
        sessionStartTimeMs = System.currentTimeMillis()
        onStateChanged(TransferState.Transferring(buildTelemetry(session)))

        val acceptFrame = ProtocolSerializer.HandshakeAcceptFrame(
            negotiatedChunkSize = negotiatedChunkSize,
            totalChunks = totalChunks,
            receiverPublicKeyBytes = receiverPubKeyBytes,
            sessionMac = sessionMac
        )
        return ApduConstants.buildResponse(
            ProtocolSerializer.encodeHandshakeAccept(acceptFrame),
            ApduConstants.SW_OK
        )
    }

    private fun handleResumeSession(data: ByteArray): ByteArray {
        val resumeReq = try {
            ProtocolSerializer.decodeResumeRequest(data)
        } catch (e: Exception) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_CORRUPTED_RETRANSMIT)
        }

        val session = sessionStore.getOrLoadSession(resumeReq.sessionId)
            ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SESSION_NOT_FOUND)

        if (session.encrypted) {
            val engine = session.cryptoEngine
                ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SECURITY_NOT_SATISFIED)
            val reqContext = buildResumeMacContext("REQ", resumeReq.sessionId, resumeReq.challengeNonce, 0)
            if (!engine.verifySessionMac(reqContext, resumeReq.resumeMac)) {
                return ApduConstants.buildResponse(sw = ApduConstants.SW_SECURITY_NOT_SATISFIED)
            }
        }

        currentSessionId = session.descriptor.sessionId
        if (sessionStartTimeMs == 0L) {
            sessionStartTimeMs = System.currentTimeMillis()
        }
        session.recordReconnect()
        val nextMissing = session.nextMissingChunkIndex(0)
        val respMac = if (session.encrypted && session.cryptoEngine != null) {
            val respContext = buildResumeMacContext(
                "RESP",
                session.descriptor.sessionId,
                resumeReq.challengeNonce,
                nextMissing
            )
            session.cryptoEngine.computeSessionMac(respContext)
        } else {
            ByteArray(0)
        }

        onStateChanged(TransferState.Transferring(buildTelemetry(session)))

        val respFrame = ProtocolSerializer.ResumeResponseFrame(
            sessionId = session.descriptor.sessionId,
            nextMissingChunkIndex = nextMissing,
            chunksCompleted = session.chunksCompleted(),
            bytesCompleted = session.bytesCompleted(),
            responseMac = respMac
        )
        return ApduConstants.buildResponse(
            ProtocolSerializer.encodeResumeResponse(respFrame),
            ApduConstants.SW_OK
        )
    }

    private fun handleTransferChunk(data: ByteArray): ByteArray {
        val sessionId = currentSessionId
            ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SESSION_NOT_FOUND)
        val session = sessionStore.getOrLoadSession(sessionId)
            ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SESSION_NOT_FOUND)

        val decoded = try {
            ProtocolSerializer.decodeChunkFrame(data)
        } catch (e: Exception) {
            session.recordCrcRetransmission()
            onStateChanged(TransferState.Transferring(buildTelemetry(session)))
            return ApduConstants.buildResponse(sw = ApduConstants.SW_CORRUPTED_RETRANSMIT)
        }

        val env = decoded.envelope
        if (decoded.fecRepairedBytes > 0) {
            session.recordFecRepairs(decoded.fecRepairedBytes)
        }

        if (env.chunkIndex !in 0 until session.totalChunks) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
        }

        val expectedRawLen = session.expectedChunkLength(env.chunkIndex)
        if (env.uncompressedLength != expectedRawLen) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
        }

        if (!session.isChunkReceived(env.chunkIndex)) {
            val decryptedBytes = if (session.encrypted) {
                val engine = session.cryptoEngine
                    ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SECURITY_NOT_SATISFIED)
                val aad = ProtocolSerializer.buildChunkAssociatedData(
                    sessionId = session.descriptor.sessionId,
                    chunkIndex = env.chunkIndex,
                    uncompressedLength = env.uncompressedLength,
                    isCompressed = env.isCompressed,
                    compressionMode = env.compressionMode
                )
                try {
                    engine.decryptChunk(env.payloadBytes, env.chunkIndex, env.attempt, aad)
                } catch (e: Exception) {
                    session.recordCrcRetransmission()
                    return ApduConstants.buildResponse(sw = ApduConstants.SW_CORRUPTED_RETRANSMIT)
                }
            } else {
                env.payloadBytes
            }

            val rawChunk = try {
                ChunkCompressor.decompress(
                    data = decryptedBytes,
                    isCompressed = env.isCompressed,
                    mode = env.compressionMode,
                    maxDecompressedBytes = expectedRawLen
                )
            } catch (e: Exception) {
                session.recordCrcRetransmission()
                return ApduConstants.buildResponse(sw = ApduConstants.SW_CORRUPTED_RETRANSMIT)
            }

            session.writeChunk(env.chunkIndex, rawChunk, data.size)
        }

        onStateChanged(TransferState.Transferring(buildTelemetry(session)))

        val nextMissing = session.nextMissingChunkIndex(env.chunkIndex + 1).let {
            if (it == -1) session.nextMissingChunkIndex(0) else it
        }
        val ack = ProtocolSerializer.ChunkAckFrame(
            acknowledgedChunkIndex = env.chunkIndex,
            nextMissingChunkIndex = nextMissing,
            chunksCompleted = session.chunksCompleted(),
            fecRepairedBytesInChunk = decoded.fecRepairedBytes
        )
        return ApduConstants.buildResponse(
            ProtocolSerializer.encodeChunkAck(ack),
            ApduConstants.SW_OK
        )
    }

    private fun handleCompleteVerify(): ByteArray {
        val sessionId = currentSessionId
            ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SESSION_NOT_FOUND)
        val session = sessionStore.getOrLoadSession(sessionId)
            ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SESSION_NOT_FOUND)

        if (!session.isAllChunksReceived()) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
        }

        val finalTelemetry = buildTelemetry(session)
        onStateChanged(TransferState.VerifyingIntegrity(finalTelemetry))

        val verifiedFile = try {
            session.verifyAndFinalize()
        } catch (e: Exception) {
            onStateChanged(
                TransferState.Failed(
                    error = NfcTransferException(
                        NfcTransferException.ErrorCode.INTEGRITY_DIGEST_MISMATCH,
                        e.message ?: "SHA-256 verification failed",
                        e
                    ),
                    canRetryOrResume = false
                )
            )
            return ApduConstants.buildResponse(sw = ApduConstants.SW_SECURITY_NOT_SATISFIED)
        }

        val durationMs = (System.currentTimeMillis() - sessionStartTimeMs).coerceAtLeast(1L)
        val result = TransferResult(
            descriptor = session.descriptor,
            role = TransferRole.RECEIVER,
            payloadFile = verifiedFile,
            telemetry = finalTelemetry,
            durationMs = durationMs
        )
        sessionStore.removeSession(sessionId)
        currentSessionId = null
        onStateChanged(TransferState.Completed(result))

        val completionMac = if (session.encrypted && session.cryptoEngine != null) {
            session.cryptoEngine.computeSessionMac(
                ("COMPLETE:" + session.descriptor.sessionId + ":" + session.descriptor.sha256Hex)
                    .toByteArray(Charsets.UTF_8)
            )
        } else {
            ByteArray(0)
        }
        return ApduConstants.buildResponse(
            ProtocolSerializer.appendCrc32c(completionMac),
            ApduConstants.SW_OK
        )
    }

    private fun buildTelemetry(session: ActiveReceiverSession): TransferTelemetry {
        val elapsedMs = (System.currentTimeMillis() - sessionStartTimeMs).coerceAtLeast(1L)
        val bytesDone = session.bytesCompleted()
        val totalBytes = session.descriptor.totalBytes
        val throughput = (bytesDone * 1000L) / elapsedMs
        val remainingBytes = (totalBytes - bytesDone).coerceAtLeast(0L)
        val etaMs = if (throughput > 0L) (remainingBytes * 1000L) / throughput else 0L
        val ratio = if (bytesDone > 0L && session.wireBytesReceived > 0L) {
            (session.wireBytesReceived.toFloat() / bytesDone.toFloat())
        } else {
            1.0f
        }

        return TransferTelemetry(
            sessionId = session.descriptor.sessionId,
            role = TransferRole.RECEIVER,
            descriptor = session.descriptor,
            bytesTransferred = bytesDone,
            totalBytes = totalBytes,
            chunksCompleted = session.chunksCompleted(),
            totalChunks = session.totalChunks,
            negotiatedChunkBytes = session.chunkSize,
            extendedApduActive = session.chunkSize > 240,
            throughputBytesPerSec = throughput,
            estimatedRemainingMs = etaMs,
            compressionRatio = ratio,
            fecRepairsCount = session.fecRepairsCount,
            crcRetransmissionsCount = session.crcRetransmissionsCount,
            reconnectCount = session.reconnectCount,
            encrypted = session.encrypted
        )
    }

    companion object {
        private const val MAX_REASSEMBLED_FRAME_BYTES = 256 * 1024

        internal fun buildHandshakeMacContext(
            sessionId: String,
            negotiatedChunkSize: Int,
            totalChunks: Int,
            sha256Hex: String
        ): ByteArray {
            val idBytes = sessionId.toByteArray(Charsets.UTF_8)
            val hashBytes = sha256Hex.toByteArray(Charsets.US_ASCII)
            return ByteBuffer.allocate(8 + idBytes.size + hashBytes.size)
                .putInt(negotiatedChunkSize)
                .putInt(totalChunks)
                .put(idBytes)
                .put(hashBytes)
                .array()
        }

        internal fun buildResumeMacContext(
            phase: String,
            sessionId: String,
            challengeNonce: Long,
            nextMissingChunkIndex: Int
        ): ByteArray {
            val prefix = "$phase:$sessionId".toByteArray(Charsets.UTF_8)
            return ByteBuffer.allocate(prefix.size + 12)
                .put(prefix)
                .putLong(challengeNonce)
                .putInt(nextMissingChunkIndex)
                .array()
        }
    }
}

