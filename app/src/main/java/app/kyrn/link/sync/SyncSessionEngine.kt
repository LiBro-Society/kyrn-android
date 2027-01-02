package app.kyrn.link.sync

import app.kyrn.link.crypto.LinkCipherChannel
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.LinkCryptoException
import app.kyrn.link.crypto.LinkRole
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.toHexString
import app.kyrn.protocol.KaspaHandoffPacket

data class SyncBurstSummary(
    val receivedEnvelopesAccepted: Int,
    val receivedEnvelopesRejected: Int,
    val receivedEnvelopesSkipped: Int,
    val sentEnvelopes: Int,
    val receivedFrames: Int,
    val receivedBytes: Int,
    val unknownFramesSkipped: Int,
    val abortedByViolation: Boolean = false,
    val timedOut: Boolean = false,
    val flushResult: FlushResult? = null
) {
    val totalNewEnvelopes: Int
        get() = receivedEnvelopesAccepted + sentEnvelopes
}

interface SyncSessionCallbacks {
    fun onPqPrekeyAccepted(authorPubkeyHex: String, prekey: PqPrekey.Result.Accepted) {}

    fun onEnvelopeAccepted(accepted: EnvelopeValidationResult.Accepted) {}

    fun onPlayEnvelopeAccepted(accepted: EnvelopeValidationResult.Accepted): Boolean {
        onEnvelopeAccepted(accepted)
        return true
    }

    fun onControlReceived(control: ControlPayload) {}

    fun shouldMarkNoReGossip(accepted: EnvelopeValidationResult.Accepted): Boolean = false

    fun outgoingControlFrames(): List<ControlPayload> = emptyList()

    fun awaitKaspaReceipt(
        txIdHex: String,
        handoff: KaspaHandoffPacket.Handoff?,
        graceTimeoutMs: Long
    ): StoredEnvelope? = null
}

class SyncSessionEngine(
    private val queue: EnvelopeQueue,
    private val validator: LinkEnvelopeValidator = LinkEnvelopeValidator(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val maxBurstBytes: Int = MAX_BURST_BYTES,
    private val maxBurstFrames: Int = MAX_BURST_FRAMES,
    private val burstTimeoutMs: Long = BURST_TIMEOUT_MS,
    private val kaspaGraceMs: Long = KASPA_WAIT_GRACE_MS
) {
    fun runSession(
        channel: LinkCipherChannel,
        localRole: LinkRole,
        callbacks: SyncSessionCallbacks = object : SyncSessionCallbacks {},
        explicitSendIds: Set<String> = emptySet(),
        graceTxIdsToWait: Set<String> = emptySet(),
        remotePeerId: String? = null
    ): SyncBurstSummary {
        val startMs = clockMs()
        val deadlineMs = startMs + burstTimeoutMs
        val nowSec = clockSec()
        val staging = queue.openStagingSession(nowSec)
        val pendingAcceptedDetails = LinkedHashMap<String, EnvelopeValidationResult.Accepted>()
        val pendingPlayEnvelopes = LinkedHashMap<String, EnvelopeValidationResult.Accepted>()
        val playDedupIds = HashSet<String>()
        val graceDispatchedTxIds = HashSet<String>()

        var receivedFrames = 0
        var receivedBytes = 0
        var unknownFramesSkipped = 0
        var receivedRejected = 0
        var receivedSkipped = 0
        var sentEnvelopes = 0
        var abortedByViolation = false
        var timedOut = false
        var flushResult: FlushResult? = null
        val requestedGraceTxIds = LinkedHashSet<String>()

        fun checkDeadline(): Boolean {
            if (clockMs() - deadlineMs >= 0L) {
                timedOut = true
                channel.close()
                return false
            }
            return true
        }

        fun sendFrame(frame: LinkFrame) {
            if (!checkDeadline()) return
            channel.sendRecord(LinkFrameCodec.encode(frame))
        }

        fun recvFrame(): LinkFrame? {
            if (!checkDeadline()) return null
            val raw = channel.recvRecord()
            receivedFrames++
            receivedBytes += raw.size
            if (receivedFrames > maxBurstFrames || receivedBytes > maxBurstBytes) {
                abortedByViolation = true
                staging.clear()
                pendingAcceptedDetails.clear()
                pendingPlayEnvelopes.clear()
                channel.close()
                throw LinkBurstLimitException("Sync burst budget exceeded")
            }
            val frame = try {
                LinkFrameCodec.decode(raw)
            } catch (e: LinkFrameException) {
                abortedByViolation = true
                staging.clear()
                pendingAcceptedDetails.clear()
                pendingPlayEnvelopes.clear()
                channel.close()
                throw e
            }
            if (frame is LinkFrame.Hello) {
                abortedByViolation = true
                staging.clear()
                pendingAcceptedDetails.clear()
                pendingPlayEnvelopes.clear()
                channel.close()
                throw LinkFrameException("Post-seq-0 HELLO frame rejected during sync")
            }
            return frame
        }

        fun recvHave(): LinkFrame.Have? {
            while (true) {
                val frame = recvFrame() ?: return null
                when (frame) {
                    is LinkFrame.Have -> return frame
                    is LinkFrame.Unknown -> unknownFramesSkipped++
                    is LinkFrame.Control -> callbacks.onControlReceived(frame.payload)
                    else -> {
                        abortedByViolation = true
                        staging.clear()
                        pendingAcceptedDetails.clear()
                        channel.close()
                        throw LinkFrameException("Expected HAVE frame")
                    }
                }
            }
        }

        fun recvWant(): LinkFrame.Want? {
            while (true) {
                val frame = recvFrame() ?: return null
                when (frame) {
                    is LinkFrame.Want -> return frame
                    is LinkFrame.Unknown -> unknownFramesSkipped++
                    is LinkFrame.Control -> callbacks.onControlReceived(frame.payload)
                    else -> {
                        abortedByViolation = true
                        staging.clear()
                        pendingAcceptedDetails.clear()
                        channel.close()
                        throw LinkFrameException("Expected WANT frame")
                    }
                }
            }
        }

        fun receiveUntilDone(
            expectedWantHex: Set<String>,
            allowedGraceTxIds: Set<String> = emptySet(),
            onGrace: ((String) -> Unit)? = null
        ) {
            val remainingWantHex = HashSet<String>(expectedWantHex)
            while (true) {
                val frame = recvFrame() ?: return
                when (frame) {
                    is LinkFrame.Envelope -> {
                        val envIdHex = frame.envId.toHexString()
                        val solicitedByWant = remainingWantHex.remove(envIdHex)
                        val maybeGraceReceipt = !solicitedByWant &&
                            localRole == LinkRole.INITIATOR &&
                            frame.envType == LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT &&
                            allowedGraceTxIds.isNotEmpty()
                        if (!solicitedByWant && !maybeGraceReceipt) {
                            abortedByViolation = true
                            staging.clear()
                            pendingAcceptedDetails.clear()
                            channel.close()
                            throw LinkFrameException("Unsolicited ENVELOPE frame not in WANT")
                        }
                        when (val result = validator.validate(frame, nowSec)) {
                            is EnvelopeValidationResult.Accepted -> {
                                if (maybeGraceReceipt) {
                                    val detail = result.detail
                                    if (detail !is EnvelopeDetail.KaspaResult ||
                                        detail.result.normTxId !in allowedGraceTxIds
                                    ) {
                                        abortedByViolation = true
                                        staging.clear()
                                        pendingAcceptedDetails.clear()
                                        channel.close()
                                        throw LinkFrameException("Unsolicited 0x04 ENVELOPE frame not matching grace txId")
                                    }
                                }
                                if (result.detail is EnvelopeDetail.PlayEphemeral) {
                                    val playEnv = result.envelope.withRouting(noReGossip = true)
                                    val playId = playEnv.envIdHex
                                    if (!playDedupIds.add(playId)) {
                                    } else if (pendingPlayEnvelopes.size >= MAX_PLAY_ENVELOPES_PER_BURST) {
                                        receivedRejected++
                                    } else {
                                        pendingPlayEnvelopes[playId] = result.copy(envelope = playEnv)
                                    }
                                    continue
                                }
                                val envelopeToStage = if (
                                    result.detail is EnvelopeDetail.KaspaHandoff ||
                                    callbacks.shouldMarkNoReGossip(result)
                                ) {
                                    result.envelope.withRouting(noReGossip = true)
                                } else {
                                    result.envelope
                                }
                                when (staging.stage(envelopeToStage, nowSec)) {
                                    StageOutcome.STAGED -> {
                                        pendingAcceptedDetails[envelopeToStage.envIdHex] =
                                            result.copy(envelope = envelopeToStage)
                                    }
                                    StageOutcome.DUPLICATE -> Unit
                                    StageOutcome.EXPIRED,
                                    StageOutcome.RATE_LIMITED,
                                    StageOutcome.BUFFER_FULL,
                                    StageOutcome.WIPE_STALE -> receivedRejected++
                                }
                            }
                            is EnvelopeValidationResult.SkipReserved -> receivedSkipped++
                            is EnvelopeValidationResult.Rejected -> {
                                if (maybeGraceReceipt) {
                                    abortedByViolation = true
                                    staging.clear()
                                    pendingAcceptedDetails.clear()
                                    channel.close()
                                    throw LinkFrameException("Rejected unsolicited 0x04 ENVELOPE frame")
                                }
                                receivedRejected++
                            }
                        }
                    }
                    is LinkFrame.Control -> {
                        val payload = frame.payload
                        if (payload is ControlPayload.KaspaWaitGrace && onGrace != null) {
                            onGrace(payload.txId.toHexString())
                        }
                        callbacks.onControlReceived(payload)
                    }
                    is LinkFrame.Unknown -> unknownFramesSkipped++
                    LinkFrame.Done -> return
                    else -> {
                        abortedByViolation = true
                        staging.clear()
                        pendingAcceptedDetails.clear()
                        channel.close()
                        throw LinkFrameException("Unexpected frame in ENVELOPE phase")
                    }
                }
            }
        }

        fun buildOfferedIds(): Pair<List<ByteArray>, Set<String>> {
            val offered = ArrayList<ByteArray>(LinkFrameCodec.MAX_ID_COUNT)
            val offeredHex = LinkedHashSet<String>()
            val normRemote = remotePeerId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            for (hex in explicitSendIds) {
                if (offered.size >= LinkFrameCodec.MAX_ID_COUNT) break
                val env = queue.getEnvelopeByIdHex(hex, nowSec) ?: continue
                val isLocalPlay = env.envType == LinkEnvelope.ENV_PLAY_EPHEMERAL_05 &&
                    queue.isLocalPlayEnvelope(env.envIdHex, nowSec)
                if (env.noReGossip && !isLocalPlay) continue
                if (env.targetPeerId != null && env.targetPeerId != normRemote) continue
                if (offeredHex.add(env.envIdHex)) {
                    offered.add(env.envId)
                }
            }
            val queued = queue.listOfferedIds(LinkFrameCodec.MAX_ID_COUNT, nowSec, remotePeerId = normRemote)
            for (id in queued) {
                if (offered.size >= LinkFrameCodec.MAX_ID_COUNT) break
                val hex = id.toHexString()
                if (offeredHex.add(hex)) {
                    offered.add(id)
                }
            }
            return offered to offeredHex
        }

        fun computeWantIds(remoteHave: LinkFrame.Have): List<ByteArray> {
            val want = ArrayList<ByteArray>()
            for (id in remoteHave.ids) {
                if (want.size >= LinkFrameCodec.MAX_ID_COUNT) break
                if (!queue.containsId(id, nowSec)) {
                    want.add(id)
                }
            }
            return want
        }

        fun sendRequestedEnvelopes(
            offeredHex: Set<String>,
            remoteWant: LinkFrame.Want,
            extraGraceEnvelopes: List<StoredEnvelope> = emptyList(),
            extraControlFrames: List<ControlPayload> = emptyList()
        ) {
            val sentHex = HashSet<String>()
            for (wantId in remoteWant.ids) {
                if (!checkDeadline()) return
                val hex = wantId.toHexString()
                if (hex !in offeredHex || !sentHex.add(hex)) continue
                val env = queue.getEnvelopeById(wantId, nowSec) ?: continue
                sendFrame(env.toFrame())
                sentEnvelopes++
            }
            for (graceEnv in extraGraceEnvelopes) {
                if (!checkDeadline()) return
                if (graceEnv.envType == LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT &&
                    sentHex.add(graceEnv.envIdHex)
                ) {
                    sendFrame(graceEnv.toFrame())
                    sentEnvelopes++
                }
            }
            for (ctrl in extraControlFrames) {
                if (!checkDeadline()) return
                sendFrame(LinkFrame.Control(ctrl))
            }
            sendFrame(LinkFrame.Done)
        }

        fun buildGraceControls(): List<ControlPayload> {
            if (graceTxIdsToWait.isEmpty()) return emptyList()
            val out = ArrayList<ControlPayload>(graceTxIdsToWait.size)
            for (hex in graceTxIdsToWait) {
                val bytes = hexToBytes32OrNull(hex) ?: continue
                out.add(ControlPayload.KaspaWaitGrace(bytes))
            }
            return out
        }

        try {
            val (offeredIds, offeredHex) = buildOfferedIds()

            if (localRole == LinkRole.INITIATOR) {
                sendFrame(LinkFrame.Have(offeredIds))
                val remoteHave = recvHave() ?: return@runSession SyncBurstSummary(
                    0, receivedRejected, receivedSkipped, sentEnvelopes,
                    receivedFrames, receivedBytes, unknownFramesSkipped, abortedByViolation, timedOut
                )
                val localWantIds = computeWantIds(remoteHave)
                val expectedWantHex = localWantIds.mapTo(HashSet(localWantIds.size)) { it.toHexString() }
                val normalizedGraceTxIds = graceTxIdsToWait.mapTo(HashSet(graceTxIdsToWait.size)) {
                    it.trim().lowercase()
                }
                sendFrame(LinkFrame.Want(localWantIds))
                val remoteWant = recvWant() ?: return@runSession SyncBurstSummary(
                    0, receivedRejected, receivedSkipped, sentEnvelopes,
                    receivedFrames, receivedBytes, unknownFramesSkipped, abortedByViolation, timedOut
                )
                val controls = buildGraceControls() + callbacks.outgoingControlFrames()
                sendRequestedEnvelopes(offeredHex, remoteWant, extraControlFrames = controls)
                if (timedOut) return@runSession SyncBurstSummary(
                    0, receivedRejected, receivedSkipped, sentEnvelopes,
                    receivedFrames, receivedBytes, unknownFramesSkipped, abortedByViolation, timedOut
                )
                receiveUntilDone(
                    expectedWantHex = expectedWantHex,
                    allowedGraceTxIds = normalizedGraceTxIds
                )
            } else {
                val remoteHave = recvHave() ?: return@runSession SyncBurstSummary(
                    0, receivedRejected, receivedSkipped, sentEnvelopes,
                    receivedFrames, receivedBytes, unknownFramesSkipped, abortedByViolation, timedOut
                )
                sendFrame(LinkFrame.Have(offeredIds))
                val remoteWant = recvWant() ?: return@runSession SyncBurstSummary(
                    0, receivedRejected, receivedSkipped, sentEnvelopes,
                    receivedFrames, receivedBytes, unknownFramesSkipped, abortedByViolation, timedOut
                )
                val localWantIds = computeWantIds(remoteHave)
                val expectedWantHex = localWantIds.mapTo(HashSet(localWantIds.size)) { it.toHexString() }
                sendFrame(LinkFrame.Want(localWantIds))
                receiveUntilDone(expectedWantHex = expectedWantHex) { txIdHex ->
                    if (requestedGraceTxIds.size < MAX_GRACE_WAIT_PER_BURST) {
                        requestedGraceTxIds.add(txIdHex)
                    }
                }
                if (timedOut || abortedByViolation) return@runSession SyncBurstSummary(
                    0, receivedRejected, receivedSkipped, sentEnvelopes,
                    receivedFrames, receivedBytes, unknownFramesSkipped, abortedByViolation, timedOut
                )

                val graceEnvelopes = ArrayList<StoredEnvelope>()
                if (requestedGraceTxIds.isNotEmpty()) {
                    val stagedHandoffsByTxId = HashMap<String, KaspaHandoffPacket.Handoff>()
                    for (accepted in pendingAcceptedDetails.values) {
                        val detail = accepted.detail
                        if (detail is EnvelopeDetail.KaspaHandoff) {
                            stagedHandoffsByTxId[detail.handoff.normTxId] = detail.handoff
                        }
                    }
                    val graceDeadlineMs = minOf(deadlineMs, clockMs() + kaspaGraceMs)
                    for (txIdHex in requestedGraceTxIds) {
                        val now = clockMs()
                        if (now - deadlineMs >= 0L) {
                            timedOut = true
                            channel.close()
                            break
                        }
                        val waitMs = (graceDeadlineMs - now).coerceAtLeast(0L)
                        if (waitMs <= 0L) break
                        val stagedHandoff = stagedHandoffsByTxId[txIdHex]
                        var callbackSucceeded = false
                        val receiptEnv = try {
                            callbacks.awaitKaspaReceipt(txIdHex, stagedHandoff, waitMs).also {
                                callbackSucceeded = true
                            }
                        } catch (_: Exception) {
                            null
                        }
                        if (stagedHandoff != null && callbackSucceeded && receiptEnv != null) {
                            graceDispatchedTxIds.add(txIdHex)
                        }
                        if (receiptEnv != null && isMatchingKaspaResult(receiptEnv, txIdHex)) {
                            graceEnvelopes.add(receiptEnv)
                        }
                    }
                }
                if (!timedOut) {
                    sendRequestedEnvelopes(
                        offeredHex = offeredHex,
                        remoteWant = remoteWant,
                        extraGraceEnvelopes = graceEnvelopes,
                        extraControlFrames = callbacks.outgoingControlFrames()
                    )
                }
            }
        } catch (_: LinkBurstLimitException) {
            abortedByViolation = true
        } catch (_: LinkFrameException) {
            abortedByViolation = true
        } catch (_: LinkCryptoException) {
        } finally {
            if (abortedByViolation) {
                staging.clear()
                pendingAcceptedDetails.clear()
                pendingPlayEnvelopes.clear()
            } else {
                flushResult = queue.flushSession(staging, clockSec())
            }
        }

        val flushedIds = flushResult?.flushedIds.orEmpty()
        var acceptedCount = 0
        if (flushResult != null && !flushResult.stale && flushedIds.isNotEmpty()) {
            for (idHex in flushedIds) {
                val accepted = pendingAcceptedDetails[idHex] ?: continue
                acceptedCount++
                val detail = accepted.detail
                if (detail is EnvelopeDetail.PqPrekeyAccepted) {
                    callbacks.onPqPrekeyAccepted(detail.authorPubkeyHex, detail.prekey)
                }
                if (detail is EnvelopeDetail.KaspaHandoff && detail.handoff.normTxId in graceDispatchedTxIds) {
                    continue
                }
                callbacks.onEnvelopeAccepted(accepted)
            }
        }
        if (!abortedByViolation && flushResult?.stale != true && pendingPlayEnvelopes.isNotEmpty()) {
            val orderedPlay = pendingPlayEnvelopes.values.sortedWith(
                compareBy<EnvelopeValidationResult.Accepted>(
                    { isPrivatePlayDetail(it.detail) },
                    { (it.detail as? EnvelopeDetail.PlayEphemeral)?.envelope?.seq ?: Long.MAX_VALUE },
                    { (it.detail as? EnvelopeDetail.PlayEphemeral)?.envelope?.op?.ordinal ?: Int.MAX_VALUE },
                    { it.envelope.envIdHex }
                )
            )
            val dedupEntries = HashMap<String, Long>(orderedPlay.size)
            val nowPlaySec = clockSec()
            for (accepted in orderedPlay) {
                acceptedCount++
                if (callbacks.onPlayEnvelopeAccepted(accepted)) {
                    dedupEntries[accepted.envelope.envIdHex] = accepted.envelope.expiresAtSec
                } else {
                    queue.recordTransientPlayMiss(
                        envIdHex = accepted.envelope.envIdHex,
                        expiresAtSec = accepted.envelope.expiresAtSec,
                        nowSec = nowPlaySec
                    )
                }
            }
            if (dedupEntries.isNotEmpty()) {
                queue.recordReceivedPlayIds(dedupEntries, nowPlaySec)
            }
        }

        return SyncBurstSummary(
            receivedEnvelopesAccepted = acceptedCount,
            receivedEnvelopesRejected = receivedRejected,
            receivedEnvelopesSkipped = receivedSkipped,
            sentEnvelopes = sentEnvelopes,
            receivedFrames = receivedFrames,
            receivedBytes = receivedBytes,
            unknownFramesSkipped = unknownFramesSkipped,
            abortedByViolation = abortedByViolation,
            timedOut = timedOut,
            flushResult = flushResult
        )
    }

    private fun isPrivatePlayDetail(detail: EnvelopeDetail): Boolean {
        val env = (detail as? EnvelopeDetail.PlayEphemeral)?.envelope ?: return false
        if (env.op != app.kyrn.play.core.GameOp.MOVE) return false
        val kind = env.payload["kind"] ?: return false
        return (env.game == app.kyrn.play.core.GameKind.IMPOSTOR && kind == "role") ||
            (env.game == app.kyrn.play.core.GameKind.WILD_8S && (kind == "hand_deal" || kind == "draw_cards"))
    }

    private fun isMatchingKaspaResult(env: StoredEnvelope, expectedTxIdHex: String): Boolean {
        if (env.envType != LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT) return false
        val body = env.body
        if (body.size < 2 || body[0].toUByte() != LinkEnvelope.KASPA_SUB_RESULT) return false
        val result = KaspaHandoffPacket.decodeResult(body.copyOfRange(1, body.size)) ?: return false
        return result.isValid() && result.normTxId == expectedTxIdHex
    }

    private fun hexToBytes32OrNull(hex: String): ByteArray? {
        if (hex.length != LinkFrameCodec.ID_BYTES * 2) return null
        val out = ByteArray(LinkFrameCodec.ID_BYTES)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private class LinkBurstLimitException(message: String) : LinkCryptoException(message)

    companion object {
        const val MAX_BURST_BYTES = 512 * 1024
        const val MAX_BURST_FRAMES = 128
        const val BURST_TIMEOUT_MS = LinkCryptoConstants.BURST_TIMEOUT_MS
        const val KASPA_WAIT_GRACE_MS = 3_000L
        const val MAX_GRACE_WAIT_PER_BURST = 4
        const val MAX_PLAY_ENVELOPES_PER_BURST = EnvelopeQueue.MAX_PLAY_RAM_ENVELOPES
    }
}
