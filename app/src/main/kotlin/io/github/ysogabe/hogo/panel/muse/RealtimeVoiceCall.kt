// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45), MIT License.
// Copyright (c) 2026 Atsushi Nakamura. Adapted for hogo-panel.
package io.github.ysogabe.hogo.panel.muse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import kotlin.math.sqrt

sealed class VoiceCallEvent {
    data object Ready : VoiceCallEvent()
    data class WorkingChanged(val working: Boolean) : VoiceCallEvent()
    data class TranscriptDelta(val responseId: String?, val text: String) : VoiceCallEvent() {
        override fun toString() = "TranscriptDelta([redacted])"
    }
    data class TranscriptDone(val responseId: String?, val text: String) : VoiceCallEvent() {
        override fun toString() = "TranscriptDone([redacted])"
    }
    data class UserTranscript(val text: String, val final: Boolean) : VoiceCallEvent() {
        override fun toString() = "UserTranscript([redacted])"
    }
    data class ResponseDone(val responseId: String?) : VoiceCallEvent() {
        override fun toString() = "ResponseDone([redacted])"
    }
    data class AudioLevel(val micRms: Int, val speaking: Boolean) : VoiceCallEvent()
    data object PlaybackFlushed : VoiceCallEvent()
    data object InputSuppressed : VoiceCallEvent()
}

interface VoicePcmSource {
    /** Reads the next 24 kHz mono PCM16LE frame (up to 1920 bytes = 960 samples). Null = EOF. */
    suspend fun nextFrame(): ByteArray?
    /** Queued pre-roll / startup backlog bytes, or null if live unqueued capture. */
    fun backlogBytes(): Int? = null
}

data class VoicePcmChunk(val responseId: String?, val pcm: ByteArray) {
    override fun toString() = "VoicePcmChunk(${pcm.size} bytes)"
}

enum class VoiceCallEnd {
    USER_HANGUP, REMOTE_END, REMOTE_STOP, ERROR, OVERALL_TIMEOUT, READY_TIMEOUT, IDLE_TIMEOUT,
}

interface VoicePcmSink {
    /** Maximum bytes the hardware/playback queue holds. */
    val queueCapacityBytes: Int
    /** Currently queued unplayed bytes. */
    val queuedBytes: Int
    /** Enqueues 24 kHz mono PCM16LE bytes and returns total bytes currently queued. */
    fun writePcm(chunk: VoicePcmChunk): Int
    /** Immediately stops and discards queued audio, returning discarded byte count. */
    fun flushPcm(): Int
}

class ReplyGate {
    companion object {
        const val MAX_IDS = 128
        const val STALE = 0
        const val WAITING = 1
        const val PLAYING = 2
        const val CONTINUING = 3

        const val VERDICT_DROP = 0
        const val VERDICT_HOLD = 1
        const val VERDICT_PLAY = 2

        fun identifier(value: Any?): String? {
            val s = value as? String ?: return null
            if (s.isEmpty() || '\u0000' in s) return null
            return if (s.toByteArray(Charsets.UTF_8).size <= 128) s else null
        }

        fun providerId(event: JSONObject): String? {
            if (event.optString("type", "") != "continuous_audio_video.delta") return null
            return identifier(event.opt("response_id"))
        }
    }

    val ids = LinkedHashMap<String, Int>()
    private val items = HashSet<String>()
    var fenced = false
        private set
    var item: String? = null
        private set
    var confirmed = false
        private set
    var blocked = false
        private set
    private var turnFresh = false
    private var flushPlaying = false
    private var flushWaiting = false
    var openResponse: String? = null
        private set
    private var wordsFenced = false
    var wordsIds = mutableListOf<String>()
        private set

    val waiting: Boolean
        get() = ids.values.any { it == WAITING }

    val playing: Boolean
        get() = ids.values.any { it == PLAYING || it == CONTINUING }

    val holding: Boolean
        get() = fenced && item != null && !blocked && !confirmed

    fun interrupt(newItem: String? = null) {
        fenced = true
        wordsFenced = true
        for (k in ids.keys.toList()) {
            ids[k] = STALE
        }
        item = newItem
        confirmed = false
        blocked = false
        turnFresh = false
        openResponse = null
        flushPlaying = true
        flushWaiting = true
    }

    private fun replaceStates(targets: Set<Int>, replacement: Int) {
        for ((k, v) in ids.entries) {
            if (v in targets) ids[k] = replacement
        }
    }

    fun takeFlush(): Pair<Boolean, Boolean> {
        val res = flushPlaying to flushWaiting
        flushPlaying = false
        flushWaiting = false
        return res
    }

    fun onEvent(event: JSONObject, replying: Boolean = false, responseId: String? = null) {
        when (event.optString("type", "")) {
            "input_audio_buffer.speech_started" -> {
                if (replying) return
                val itId = identifier(event.opt("item_id"))
                if (itId != null) {
                    if (itId in items) return
                    check(items.size < MAX_IDS) { "Too many caller input identities" }
                    items.add(itId)
                }
                interrupt(itId)
            }
            "hatch.voice.turn_started" -> {
                val itId = identifier(event.opt("item_id"))
                val curItem = item
                if (curItem == null || itId == null || identifier(event.opt("submission_message_id")) == null) {
                    return
                }
                if (itId != curItem) {
                    flushWaiting = flushWaiting || waiting
                    flushPlaying = flushPlaying || ids.values.any { it == CONTINUING }
                    replaceStates(setOf(WAITING, CONTINUING), STALE)
                    blocked = true
                    turnFresh = false
                    return
                }
                val hadReply = waiting || playing
                replaceStates(setOf(WAITING, CONTINUING), PLAYING)
                confirmed = true
                blocked = false
                turnFresh = !hadReply
            }
            "hatch.voice.input_suppressed" -> {
                if (item != null && identifier(event.opt("item_id")) == item) {
                    interrupt(null)
                }
            }
            "response.created", "response.done", "response.completed" -> {
                val kind = event.optString("type", "")
                if (kind == "response.created") {
                    wordsFenced = false
                    wordsIds = mutableListOf()
                }
                val respId = responseId ?: identifier(event.optJSONObject("response")?.opt("id"))
                if (respId != null) {
                    if (kind == "response.created") {
                        openResponse = respId
                    } else if (respId == openResponse) {
                        openResponse = null
                    }
                }
            }
        }
    }

    fun wordsVerdict(): Int {
        if (wordsFenced) return VERDICT_DROP
        if (wordsIds.isNotEmpty()) {
            val states = wordsIds.mapNotNull { ids[it] }.toSet()
            if (PLAYING in states || CONTINUING in states) return VERDICT_PLAY
            return if (WAITING in states) VERDICT_HOLD else VERDICT_DROP
        }
        if (fenced && (item == null || blocked)) return VERDICT_DROP
        return if (holding) VERDICT_HOLD else VERDICT_PLAY
    }

    fun audioVerdict(event: JSONObject, responseId: String? = null): Int {
        val respId = providerId(event) ?: responseId ?: return if (fenced) VERDICT_DROP else VERDICT_PLAY
        val existing = ids[respId]
        if (existing != null) {
            return when (existing) {
                WAITING -> VERDICT_HOLD
                STALE -> VERDICT_DROP
                else -> VERDICT_PLAY
            }
        }
        check(ids.size < MAX_IDS) { "Too many provider response identities" }
        val state = when {
            !fenced -> PLAYING
            item == null || blocked -> STALE
            confirmed -> {
                flushPlaying = flushPlaying || playing
                replaceStates(setOf(PLAYING, CONTINUING), STALE)
                val s = if (turnFresh) PLAYING else CONTINUING
                turnFresh = false
                s
            }
            else -> {
                flushWaiting = flushWaiting || waiting
                replaceStates(setOf(WAITING), STALE)
                WAITING
            }
        }
        ids[respId] = state
        wordsIds.add(respId)
        return when (state) {
            WAITING -> VERDICT_HOLD
            STALE -> VERDICT_DROP
            else -> VERDICT_PLAY
        }
    }
}

internal class RealtimeVoiceCall(
    private val session: LinkSession,
    private val deviceId: String,
    private val silenceTimer: CallSilenceTimer,
    private val screen: Boolean = true,
    private val overallTimeoutSec: Double = 300.0,
    private val onRemoteCleanupFailed: ((callId: String, bodyBytes: ByteArray) -> Unit)? = null,
    private val directAudioDelivery: Boolean = false,
    private val manageSilence: Boolean = true,
    private val externalMicGated: () -> Boolean = { false },
    private val onEvent: (VoiceCallEvent) -> Unit = {},
) {
    companion object {
        const val SAMPLE_RATE = 24000
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2 // 1920 bytes = 40 ms
        const val FRAME_MS = 40L
        const val CATCH_UP_RATE = 3.0
        const val MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4
        const val MAX_PLAYBACK_BYTES = SAMPLE_RATE * 2 * 5
        const val MAX_TURN_ENTRIES = 128
        const val SETTLE_MS = 250L

        private val ISO_MS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC)

        fun pcmRms(pcm: ByteArray): Int {
            if (pcm.size < 2) return 0
            val count = pcm.size / 2
            var sumSq = 0.0
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                val s = bb.short.toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count).toInt()
        }

        fun extractAudioFromEvent(event: JSONObject): ByteArray? {
            val kind = event.optString("type", "")
            val encoded: String = when (kind) {
                "continuous_audio_video.delta" -> {
                    val audio = event.optJSONObject("audio_delta") ?: return null
                    val fmt = audio.optJSONObject("format")
                    if (fmt != null) {
                        val t = fmt.optString("type", "")
                        if (t.isNotEmpty() && t != "audio/pcm") throw IllegalArgumentException("Unsupported audio format")
                        if (fmt.optInt("rate", SAMPLE_RATE) != SAMPLE_RATE) throw IllegalArgumentException("Expected 24 kHz")
                    }
                    if (audio.optInt("num_channels", 1) != 1) throw IllegalArgumentException("Expected mono")
                    audio.optString("audio_frames", "")
                }
                "response.output_audio.delta", "response.audio.delta" -> event.optString("delta", "")
                else -> return null
            }
            if (encoded.isEmpty()) return null
            val pcm = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid Muse audio encoding")
            }
            require(pcm.size % 2 == 0 && pcm.size <= MAX_AUDIO_BYTES) { "Invalid PCM16 length" }
            return pcm
        }
    }

    val callId: String = UUID.randomUUID().toString()
    private val startedAt: Instant = Instant.now()
    private val ready = CompletableDeferred<Unit>()
    private val stopRequested = CompletableDeferred<VoiceCallEnd>()
    private val replyGate = ReplyGate()
    private val lock = Any()

    private var stream: DuplexNoiseStream? = null
    private var admissionSent = false

    @Volatile
    private var remoteEnded = false

    @Volatile
    private var heldByServer = false

    @Volatile
    private var micEpoch = 0

    @Volatile
    private var playingUntilMs = 0L

    private val activeTurns = LinkedHashMap<String, String>()
    private val settledTurns = LinkedHashMap<String, String>()
    private val responses = VoiceResponses()
    private var working = false

    private data class QueuedFrame(val chunk: VoicePcmChunk, val audible: Boolean)
    private val playbackQueue = ArrayDeque<QueuedFrame>()
    private var playbackBytes = 0
    private var audibleFrames = 0

    private sealed class HeldItem {
        data class Audio(val chunk: VoicePcmChunk) : HeldItem()
        data class Event(val ev: VoiceCallEvent) : HeldItem()
    }
    private val waitingItems = mutableListOf<HeldItem>()
    private var waitingBytes = 0
    private val completedResponses = LinkedHashSet<String>()
    private val heldResponseDone = LinkedHashSet<String?>()

    private lateinit var sinkRef: VoicePcmSink

    private class InputGatedException : Exception()

    fun requestHangup(reason: VoiceCallEnd = VoiceCallEnd.USER_HANGUP) {
        stopRequested.complete(reason)
    }

    fun interruptSync(): String? {
        synchronized(lock) {
            val openResp = replyGate.openResponse
            replyGate.interrupt(null)
            applyReplyFlushLocked()
            heldResponseDone.clear()
            micEpoch += 1
            return openResp
        }
    }

    suspend fun sendResponseCancel(openResp: String?) {
        if (openResp != null && !remoteEnded) {
            try {
                withTimeout(1000L) {
                    sendEvent(JSONObject().put("type", "response.cancel").put("response_id", openResp))
                }
            } catch (_: Exception) {
            }
        }
    }

    suspend fun bargeIn() {
        sendResponseCancel(interruptSync())
    }

    suspend fun run(source: VoicePcmSource, sink: VoicePcmSink): VoiceCallEnd {
        sinkRef = sink
        val startedMonoMs = System.currentTimeMillis()
        var endReason = VoiceCallEnd.REMOTE_END

        try {
            coroutineScope {
                val recvJob = launch { receiveLoop() }
                val inputJob = launch { inputLoop(source) }
                val playJob = if (directAudioDelivery) null else launch { playLoop() }
                val watchdogJob = launch { watchdogLoop(startedMonoMs) }

                endReason = stopRequested.await()
                remoteEnded = true
                recvJob.cancel()
                inputJob.cancel()
                playJob?.cancel()
                watchdogJob.cancel()
                withTimeoutOrNull(400L) {
                    recvJob.join()
                    inputJob.join()
                    playJob?.join()
                    watchdogJob.join()
                }
            }
        } catch (e: CancellationException) {
            remoteEnded = true
            throw e
        } catch (_: Exception) {
            endReason = VoiceCallEnd.ERROR
        } finally {
            remoteEnded = true
            withContext(NonCancellable) {
                flushAllPlayback()
                cleanupRemoteCall()
            }
        }
        return endReason
    }

    private suspend fun startStream() {
        val encodedId = URLEncoder.encode(callId, "UTF-8")
        val s = session.openStreamRequest(
            "POST",
            "/voice/realtime?call_id=$encodedId",
            headers = listOf(NoiseHeader("Content-Type", "application/x-ndjson; charset=utf-8")),
        )
        stream = s
        val startRecord = JSONObject()
            .put("type", "hatch.voice.call.start")
            .put("call_id", callId)
            .put("device_id", deviceId)
            .put("call_media_type", "audio")
            .put("proactive_greeting_enabled", false)
            .apply {
                if (!screen) put("screen", false)
            }
        admissionSent = true
        sendEvent(startRecord)
        sendEvent(JSONObject().put("type", "hatch.voice.capability.offer").put("end_call_stop", 1))
        s.waitResponse()
    }

    private suspend fun sendEvent(event: JSONObject, isMicInput: Boolean = false) {
        val s = stream ?: throw IOException("Voice stream not open")
        val bytes = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
        val epochSnap = micEpoch
        val checkFn: (() -> Unit)? = if (isMicInput) {
            {
                if (isMicGated() || epochSnap != micEpoch) {
                    throw InputGatedException()
                }
            }
        } else {
            null
        }
        s.sendBody(bytes, endBody = false, beforeEncryptCheck = checkFn)
    }

    private fun isMicGated(): Boolean {
        if (remoteEnded || heldByServer || externalMicGated()) return true
        val hasQueuedAudible = synchronized(lock) { audibleFrames > 0 }
        val sinkActive = sinkRef.queuedBytes > 0
        return hasQueuedAudible || sinkActive || System.currentTimeMillis() < playingUntilMs
    }

    private suspend fun receiveLoop() {
        try {
            startStream()
            val s = stream ?: return
            val lineBuf = ByteArrayOutputStream()
            while (true) {
                val chunk = s.readChunk() ?: break
                var offset = 0
                while (offset < chunk.size) {
                    val nl = chunk.indexOf('\n'.code.toByte(), offset)
                    val end = if (nl < 0) chunk.size else nl + 1
                    if (lineBuf.size() + (end - offset) > 1024 * 1024) {
                        throw IOException("NDJSON line exceeded 1 MiB")
                    }
                    lineBuf.write(chunk, offset, end - offset)
                    offset = end
                    if (nl >= 0) {
                        val line = String(lineBuf.toByteArray(), Charsets.UTF_8).trim()
                        lineBuf.reset()
                        if (line.isNotEmpty()) {
                            handleNdjsonEvent(parseMuseJson(line))
                        }
                    }
                }
            }
            if (!ready.isCompleted) {
                throw IOException("Voice stream ended before readiness")
            }
            drainPlayback()
            stopRequested.complete(VoiceCallEnd.REMOTE_END)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!ready.isCompleted) ready.completeExceptionally(IOException("Muse voice stream failed"))
            stopRequested.complete(VoiceCallEnd.ERROR)
        }
    }

    private fun ByteArray.indexOf(target: Byte, fromIndex: Int): Int {
        for (i in fromIndex until size) {
            if (this[i] == target) return i
        }
        return -1
    }

    internal suspend fun handleNdjsonEvent(event: JSONObject) {
        val kind = event.optString("type", "")
        val responseId = responses.track(event)
        when (kind) {
            "error" -> {
                val code = event.optJSONObject("error")?.optString("code", "")
                if (!ready.isCompleted || code == "session_dead") {
                    throw IOException("Voice session failed")
                }
                return
            }
            "hatch.voice.session" -> {
                if (ready.isCompleted || event.optString("call_id", "") != callId) {
                    throw IOException("Mismatched voice call identity")
                }
                val sid = event.optString("session_id", "").trim()
                if (sid.isEmpty()) throw IOException("Missing voice session_id")
                ready.complete(Unit)
                onEvent(VoiceCallEvent.Ready)
            }
            "hatch.voice.switch_input_hold" -> {
                val h = event.optBoolean("held", false)
                if (heldByServer != h) micEpoch += 1
                heldByServer = h
            }
            "input_audio_buffer.speech_started" -> {
                silenceTimer.speech()
            }
            "conversation.item.added" -> {
                val item = event.optJSONObject("item")
                val ctrlId = item?.optString("call_id", "") ?: ""
                if (item != null &&
                    item.optString("type", "") == "session_control" &&
                    ctrlId.length in 1..128 &&
                    item.optString("name", "").trim().lowercase() == "stop"
                ) {
                    drainPlayback()
                    stopRequested.complete(VoiceCallEnd.REMOTE_STOP)
                    return
                }
            }
            "hatch.voice.turn_started" -> {
                val subId = ReplyGate.identifier(event.opt("submission_message_id"))
                val itemId = ReplyGate.identifier(event.opt("item_id"))
                if (subId != null && itemId != null) {
                    silenceTimer.speech()
                    synchronized(lock) {
                        if (subId !in activeTurns && subId !in settledTurns) {
                            if (activeTurns.size >= MAX_TURN_ENTRIES) {
                                activeTurns.entries.firstOrNull()?.let { activeTurns.remove(it.key) }
                            }
                            activeTurns[subId] = itemId
                        }
                        updateWorkingLocked(workingNow = true)
                    }
                }
            }
            "hatch.voice.turn_settled" -> {
                val msgId = ReplyGate.identifier(event.opt("response_message_id"))
                val pending = event.optInt("async_handoffs_pending", 0)
                synchronized(lock) {
                    if (msgId != null) {
                        val itemId = activeTurns[msgId]
                        if (itemId != null) {
                            val toSettle = mutableListOf<String>()
                            for ((k, it) in activeTurns) {
                                if (it == itemId) toSettle.add(k)
                                if (k == msgId) break
                            }
                            for (k in toSettle) {
                                if (settledTurns.size >= MAX_TURN_ENTRIES) {
                                    settledTurns.entries.firstOrNull()?.let { settledTurns.remove(it.key) }
                                }
                                settledTurns[k] = activeTurns.remove(k)!!
                            }
                        }
                    } else if (pending == 0) {
                        activeTurns.clear()
                    }
                    updateWorkingLocked(workingNow = pending == 0 && activeTurns.isNotEmpty())
                }
            }
            "response.done", "response.completed" -> {
                if (!directAudioDelivery) onEvent(VoiceCallEvent.ResponseDone(responseId))
                synchronized(lock) {
                    if (activeTurns.isEmpty()) updateWorkingLocked(false)
                }
            }
            "conversation.item.input_audio_transcription.delta" -> {
                val delta = event.optString("delta")
                if (delta.isNotEmpty()) onEvent(VoiceCallEvent.UserTranscript(delta, false))
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val transcript = event.optString("transcript")
                if (transcript.isNotEmpty()) onEvent(VoiceCallEvent.UserTranscript(transcript, true))
            }
            "response.output_audio_transcript.delta" -> {
                val delta = event.optString("delta", "")
                if (delta.isNotEmpty()) {
                    handleWords(VoiceCallEvent.TranscriptDelta(responseId, delta))
                }
            }
            "response.output_audio_transcript.done" -> {
                if (event.has("transcript")) {
                    handleWords(VoiceCallEvent.TranscriptDone(responseId, event.optString("transcript", "")))
                }
            }
        }

        val responseFinished = directAudioDelivery && (kind == "response.done" || kind == "response.completed")
        var suppressed = false
        val toEmit = mutableListOf<HeldItem>()
        fun accept(chunk: VoicePcmChunk) {
            if (directAudioDelivery) {
                if (pcmRms(chunk.pcm) >= 300) micEpoch++
                toEmit.add(HeldItem.Audio(chunk))
            } else queuePcmLocked(chunk)
        }
        synchronized(lock) {
            val wasHolding = replyGate.holding
            val prevItem = replyGate.item
            val replying = replyGate.openResponse != null || playbackBytes > 0 || waitingBytes > 0 ||
                (this::sinkRef.isInitialized && sinkRef.queuedBytes > 0) ||
                System.currentTimeMillis() < playingUntilMs
            replyGate.onEvent(event, replying, responseId)
            applyReplyFlushLocked()
            if (wasHolding && !replyGate.holding) {
                if (replyGate.confirmed && (waitingItems.isNotEmpty() || heldResponseDone.isNotEmpty())) {
                    // Emit all held audio first, then transcript/other events, then held ResponseDone.
                    for (h in waitingItems) if (h is HeldItem.Audio) accept(h.chunk)
                    for (h in waitingItems) if (h is HeldItem.Event) toEmit.add(h)
                    for (doneId in heldResponseDone) toEmit.add(HeldItem.Event(VoiceCallEvent.ResponseDone(doneId)))
                }
                waitingItems.clear()
                waitingBytes = 0
                heldResponseDone.clear()
            }
            if (responseFinished) {
                if (responseId != null) {
                    if (completedResponses.size >= ReplyGate.MAX_IDS && responseId !in completedResponses) {
                        completedResponses.firstOrNull()?.let(completedResponses::remove)
                    }
                    completedResponses.add(responseId)
                }
                when (replyGate.wordsVerdict()) {
                    ReplyGate.VERDICT_HOLD -> heldResponseDone.add(responseId)
                    ReplyGate.VERDICT_PLAY -> toEmit.add(HeldItem.Event(VoiceCallEvent.ResponseDone(responseId)))
                    else -> Unit
                }
            }
            if (kind == "hatch.voice.input_suppressed" && prevItem != null && replyGate.item == null) {
                suppressed = true
            }
        }
        fun deliver() {
            for (item in toEmit) when (item) {
                is HeldItem.Audio -> if (this::sinkRef.isInitialized) sinkRef.writePcm(item.chunk) else Unit
                is HeldItem.Event -> onEvent(item.ev)
            }
            toEmit.clear()
        }
        deliver()
        if (suppressed) onEvent(VoiceCallEvent.InputSuppressed)

        val pcm = extractAudioFromEvent(event)
        if (pcm != null && pcm.isNotEmpty()) {
            val allZero = pcm.all { it == 0.toByte() }
            synchronized(lock) {
                if (directAudioDelivery && responseId != null && responseId in completedResponses) {
                    return
                }
                if (allZero && playbackBytes == 0 && waitingBytes == 0) {
                    if (ready.isCompleted) {
                        replyGate.audioVerdict(event, responseId)
                        applyReplyFlushLocked()
                    }
                    return
                }
                val verdict = replyGate.audioVerdict(event, responseId)
                applyReplyFlushLocked()
                when (verdict) {
                    ReplyGate.VERDICT_DROP -> Unit
                    ReplyGate.VERDICT_HOLD -> {
                        if (waitingBytes + pcm.size <= MAX_PLAYBACK_BYTES) {
                            waitingItems.add(HeldItem.Audio(VoicePcmChunk(responseId, pcm)))
                            waitingBytes += pcm.size
                        }
                    }
                    else -> accept(VoicePcmChunk(responseId, pcm))
                }
            }
        }
        deliver()
    }

    private fun updateWorkingLocked(workingNow: Boolean) {
        if (working != workingNow) {
            working = workingNow
            onEvent(VoiceCallEvent.WorkingChanged(workingNow))
        }
    }

    private fun handleWords(ev: VoiceCallEvent) {
        var emitNow = false
        synchronized(lock) {
            when (replyGate.wordsVerdict()) {
                ReplyGate.VERDICT_HOLD -> if (waitingItems.size < MAX_TURN_ENTRIES) waitingItems.add(HeldItem.Event(ev))
                ReplyGate.VERDICT_PLAY -> emitNow = true
                else -> Unit
            }
        }
        if (emitNow) onEvent(ev)
    }

    internal fun queuedPcm(): List<VoicePcmChunk> = synchronized(lock) { playbackQueue.map { it.chunk } }

    private fun queuePcmLocked(chunk: VoicePcmChunk) {
        val pcm = chunk.pcm
        if (playbackBytes + pcm.size > MAX_PLAYBACK_BYTES) return
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + FRAME_BYTES, pcm.size)
            val part = pcm.copyOfRange(offset, end)
            val audible = pcmRms(part) >= 300
            playbackQueue.addLast(QueuedFrame(chunk.copy(pcm = part), audible))
            if (audible) {
                audibleFrames += 1
                micEpoch += 1
            }
            offset = end
        }
        playbackBytes += pcm.size
    }

    private fun applyReplyFlushLocked() {
        val (flushPlay, flushWait) = replyGate.takeFlush()
        if (flushPlay) {
            flushAllPlaybackLocked()
        } else if (flushWait) {
            waitingItems.clear()
            waitingBytes = 0
            heldResponseDone.clear()
        }
    }

    private fun flushAllPlayback() {
        var flushed = false
        synchronized(lock) {
            flushed = playbackQueue.isNotEmpty() || sinkRef.queuedBytes > 0
            flushAllPlaybackLocked()
        }
        if (flushed) onEvent(VoiceCallEvent.PlaybackFlushed)
    }

    private fun flushAllPlaybackLocked() {
        waitingItems.clear()
        waitingBytes = 0
        heldResponseDone.clear()
        playbackQueue.clear()
        playbackBytes = 0
        audibleFrames = 0
        playingUntilMs = 0L
        try {
            sinkRef.flushPcm()
        } catch (_: Exception) {
        }
    }

    private suspend fun drainPlayback() {
        remoteEnded = true
        val deadline = System.currentTimeMillis() + 5200L
        while (System.currentTimeMillis() < deadline) {
            val hasWork = synchronized(lock) { playbackQueue.isNotEmpty() } ||
                sinkRef.queuedBytes > 0 ||
                System.currentTimeMillis() < playingUntilMs
            if (!hasWork) break
            delay(FRAME_MS)
        }
    }

    private fun isSpeakingOrResponseOpen(): Boolean {
        val hasOpenOrQueued = synchronized(lock) {
            audibleFrames > 0 || replyGate.openResponse != null
        }
        return hasOpenOrQueued || sinkRef.queuedBytes > 0 || System.currentTimeMillis() < playingUntilMs
    }

    private suspend fun inputLoop(source: VoicePcmSource) {
        ready.await()
        val activity = SpeechActivity(FRAME_MS)
        var nextSendMs = System.currentTimeMillis()
        var eof = false

        while (!remoteEnded) {
            val rawFrame = if (!eof) {
                val f = source.nextFrame()
                if (f == null) {
                    eof = true
                    ByteArray(FRAME_BYTES)
                } else {
                    f
                }
            } else {
                ByteArray(FRAME_BYTES)
            }

            if (!eof && isMicGated()) {
                activity.reset()
                onEvent(VoiceCallEvent.AudioLevel(0, speaking = true))
                continue
            }
            while (isMicGated() && !remoteEnded) {
                activity.reset()
                delay(FRAME_MS)
            }
            if (remoteEnded) break

            val epochSnap = micEpoch
            val rms = pcmRms(rawFrame)
            onEvent(VoiceCallEvent.AudioLevel(rms, speaking = isSpeakingOrResponseOpen()))

            if (activity.update(rms)) silenceTimer.speech()

            val backlog = source.backlogBytes()
            if (eof || backlog != null) {
                val sleepMs = nextSendMs - System.currentTimeMillis()
                if (sleepMs > 0) delay(sleepMs)
            }
            if (epochSnap != micEpoch || isMicGated()) continue

            try {
                val event = JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", Base64.getEncoder().encodeToString(rawFrame))
                    .put("send_timestamp_ms", System.currentTimeMillis())
                sendEvent(event, isMicInput = true)
            } catch (_: InputGatedException) {
                continue
            }

            val durMs = (rawFrame.size * 1000L) / (SAMPLE_RATE * 2)
            nextSendMs = if (backlog != null) {
                val step = if (backlog > FRAME_BYTES) (durMs / CATCH_UP_RATE).toLong() else durMs
                maxOf(nextSendMs + step, System.currentTimeMillis() - durMs)
            } else {
                System.currentTimeMillis() + durMs
            }
        }
    }

    private suspend fun playLoop() {
        var reportedSpeaking = false
        while (!remoteEnded || synchronized(lock) { playbackQueue.isNotEmpty() }) {
            val next = synchronized(lock) { playbackQueue.peekFirst() }
            if (next == null) {
                val now = System.currentTimeMillis()
                val stillSpeaking = isSpeakingOrResponseOpen()
                if (reportedSpeaking && !stillSpeaking) {
                    reportedSpeaking = false
                    onEvent(VoiceCallEvent.AudioLevel(0, speaking = false))
                }
                delay(10L)
                continue
            }
            if (sinkRef.queuedBytes + next.chunk.pcm.size > sinkRef.queueCapacityBytes) {
                delay(10L)
                continue
            }
            val pendingBytes = synchronized(lock) {
                if (playbackQueue.peekFirst() !== next) return@synchronized null
                playbackQueue.removeFirst()
                playbackBytes -= next.chunk.pcm.size
                if (next.audible) audibleFrames -= 1
                sinkRef.writePcm(next.chunk)
            } ?: continue
            val now = System.currentTimeMillis()
            val heldMs = (pendingBytes * 1000L) / (SAMPLE_RATE * 2)
            if (next.audible) {
                playingUntilMs = maxOf(playingUntilMs, now + heldMs + SETTLE_MS)
                reportedSpeaking = true
                onEvent(VoiceCallEvent.AudioLevel(0, speaking = true))
            }
        }
    }

    private suspend fun watchdogLoop(startedMonoMs: Long) {
        val readyDeadlineMs = startedMonoMs + 35_000L
        val overallMs = (overallTimeoutSec * 1000).toLong()
        while (!remoteEnded) {
            val now = System.currentTimeMillis()
            if (now - startedMonoMs >= overallMs) {
                stopRequested.complete(VoiceCallEnd.OVERALL_TIMEOUT)
                return
            }
            if (!ready.isCompleted && now >= readyDeadlineMs) {
                stopRequested.complete(VoiceCallEnd.READY_TIMEOUT)
                return
            }
            val thinking = synchronized(lock) { working || activeTurns.isNotEmpty() }
            if (manageSilence && ready.isCompleted && silenceTimer.expired(thinking || heldByServer || isSpeakingOrResponseOpen())) {
                stopRequested.complete(VoiceCallEnd.IDLE_TIMEOUT)
                return
            }
            delay(100L)
        }
    }

    private suspend fun cleanupRemoteCall() {
        var bodyBytes: ByteArray? = null
        var acknowledged = false
        try {
            withTimeout(6_000L) {
                if (admissionSent) {
                    val endedAt = maxOf(Instant.now(), startedAt.plusMillis(1))
                    bodyBytes = JSONObject()
                        .put("call_id", callId)
                        .put("call_started_at", ISO_MS_FMT.format(startedAt))
                        .put("call_ended_at", ISO_MS_FMT.format(endedAt))
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    try {
                        if (session.isReadyAndOpen) {
                            val (status, resp) = session.request(
                                "POST",
                                "/voice/end-call",
                                body = bodyBytes!!,
                                headers = listOf(NoiseHeader("Content-Type", "application/json")),
                                timeoutMs = 4_500L,
                            )
                            if (status in 200..299) {
                                val json = runCatching { parseMuseJson(String(resp, Charsets.UTF_8)) }.getOrNull()
                                val res = json?.optJSONObject("result")
                                if (json?.optBoolean("ok", false) == true && res?.optBoolean("ok", false) == true) {
                                    acknowledged = true
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                try {
                    stream?.close()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        if (admissionSent && !acknowledged && bodyBytes != null) {
            onRemoteCleanupFailed?.invoke(callId, bodyBytes!!)
        }
    }
}

internal class VoiceResponses {
    private var latest: String? = null

    fun track(event: JSONObject): String? {
        val explicit = ReplyGate.identifier(event.opt("response_id"))
            ?: ReplyGate.identifier(event.optJSONObject("response")?.opt("id"))
        if (event.optString("type") == "response.created") latest = explicit
        return explicit ?: latest
    }
}
