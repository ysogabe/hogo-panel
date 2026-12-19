package io.github.ysogabe.hogo.panel.muse

import io.github.ysogabe.hogo.panel.MuseText
import io.github.ysogabe.hogo.panel.VoiceOverlayState
import io.github.ysogabe.hogo.panel.VoicePhase
import io.github.ysogabe.hogo.panel.VoiceTextSanitizer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Start, input and interruption enqueue work without blocking the caller. */
interface MuseCallSession {
    fun start()
    fun sendPcm(pcm: ByteArray)
    fun bargeIn()
    fun setInputActive(active: Boolean) {}
    fun currentTurnEpoch(): Long = 0L
    suspend fun stop()
}

interface MuseCallAudio {
    fun openMic(onFrame: (ByteArray) -> Unit)
    fun closeMicNow()
    fun playPcm(chunk: VoicePcmChunk, onPlayed: () -> Unit)
    fun stopPlaybackAndFlush()
    fun playChime(onComplete: () -> Unit)
}

fun interface Cancelable {
    fun cancel()
}

interface MuseCallClock {
    fun nowMs(): Long
    fun schedule(delayMs: Long, task: Runnable): Cancelable
    fun postMain(task: Runnable)
}

interface MuseCallBackend {
    /** Returns a connected session. After start(), emit response audio before its ResponseDone. */
    suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit): MuseCallSession
}

sealed interface MuseCallEvent {
    data class Voice(val event: VoiceCallEvent) : MuseCallEvent
    data class Audio(val chunk: VoicePcmChunk) : MuseCallEvent
    data class UserTranscript(val text: String, val final: Boolean = false) : MuseCallEvent {
        override fun toString() = "UserTranscript([redacted])"
    }
    data class Ended(val reason: VoiceCallEnd) : MuseCallEvent
    data class Stamped(val turnEpoch: Long, val inner: MuseCallEvent) : MuseCallEvent
    data object RemoteCleanupFailed : MuseCallEvent
    data object Error : MuseCallEvent
}

class MuseCall(
    private val backend: MuseCallBackend,
    private val audio: MuseCallAudio,
    private val clock: MuseCallClock,
    private val onState: (VoiceOverlayState) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = ReentrantLock()
    private val scope = CoroutineScope(dispatcher + SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
    private var errorTimer: Cancelable? = null
    private var showingError = false
    private var generation = 0L
    private var active: Call? = null

    private class Call(val id: Long) {
        var phase = VoicePhase.NOTICE_WAIT
        var deadline: Cancelable? = null
        var phaseTimer: Cancelable? = null
        var timerGeneration = 0L
        var prepare: Job? = null
        var session: MuseCallSession? = null
        var micOpenedAt: Long? = null
        var turns = 0
        var speaking = false
        var silenceMs = INITIAL_SILENCE_MS
        var responseId: String? = null
        val discardedResponses = mutableSetOf<String>()
        var playbackGeneration = 0L
        var pendingAudio = 0
        var responseDone = false
        var userText = ""
        var replyText = ""
        var lastCaptionAt: Long? = null
        var captionTimer: Cancelable? = null
    }

    fun start(): Unit = lock.withLock {
        active?.let { finish(it) }
        errorTimer?.cancel()
        showingError = false
        val call = Call(++generation)
        active = call
        call.deadline = clock.schedule(CALL_TIMEOUT_MS) { dispatch(call.id) { finish(it) } }
        arm(call, NOTICE_WAIT_MS) { finish(it, MuseText.MIC_UNAVAILABLE) }
        publish(call)
    }

    fun onNoticeDrawn(token: Long) = dispatch(token) { call ->
        if (call.phase != VoicePhase.NOTICE_WAIT) return@dispatch
        call.phase = VoicePhase.CONNECTING
        arm(call, PREPARING_TIMEOUT_MS) { finish(it, MuseText.TIMEOUT) }
        publish(call)
        call.prepare = scope.launch {
            try {
                val session = backend.prepareAndOpen(call.id) { onEvent(call.id, it) }
                lock.withLock {
                    if (active !== call) stopSession(session)
                    else {
                        call.session = session
                        dispatch(call.id) { connected(it, session) }
                    }
                }
            } catch (_: Exception) {
                onError(call.id)
            }
        }
    }

    fun onEvent(sessionId: Long, event: MuseCallEvent) = dispatch(sessionId) { call ->
        val effective = when (event) {
            is MuseCallEvent.Stamped -> {
                val currentEpoch = call.session?.currentTurnEpoch()
                if (currentEpoch != null && event.turnEpoch != currentEpoch) return@dispatch
                event.inner
            }
            else -> event
        }
        when (effective) {
            is MuseCallEvent.Voice -> voiceEvent(call, effective.event)
            is MuseCallEvent.Audio -> play(call, effective.chunk)
            is MuseCallEvent.UserTranscript -> {
                call.userText = VoiceTextSanitizer.sanitize(effective.text, VoiceTextSanitizer.MAX_USER_CHARS)
                caption(call, effective.final)
            }
            is MuseCallEvent.Ended -> finish(call, when (effective.reason) {
                VoiceCallEnd.ERROR -> MuseText.DISCONNECTED
                VoiceCallEnd.READY_TIMEOUT -> MuseText.TIMEOUT
                else -> null
            })
            MuseCallEvent.Error -> finish(call, MuseText.CONNECTION_FAILED)
            MuseCallEvent.RemoteCleanupFailed -> Unit
            is MuseCallEvent.Stamped -> Unit
        }
    }

    fun onError(sessionId: Long) = onEvent(sessionId, MuseCallEvent.Error)

    fun onOverlayTapped(): Unit = lock.withLock {
        val id = active?.id ?: return dismissError()
        dispatch(id) { call ->
            if (call.phase != VoicePhase.REPLYING) return@dispatch
            call.playbackGeneration++
            audio.stopPlaybackAndFlush()
            call.session?.bargeIn()
            completeTurn(call)
        }
    }

    fun stopImmediately(): Unit = lock.withLock {
        active?.let { finish(it) } ?: dismissError()
    }

    private fun connected(call: Call, session: MuseCallSession) {
        session.start()
        if (active !== call) return
        audio.playChime {
            dispatch(call.id) {
                if (it.phase != VoicePhase.CONNECTING) return@dispatch
                clock.schedule(CHIME_SETTLE_MS) {
                    dispatch(call.id) { current ->
                        if (current.phase == VoicePhase.CONNECTING) openMic(current)
                    }
                }
            }
        }
    }

    private fun openMic(call: Call) {
        try {
            call.micOpenedAt = clock.nowMs()
            audio.openMic { pcm ->
                // A capture callback must not block audio shutdown while the call lock is held.
                if (lock.tryLock()) {
                    try {
                        if (active === call && (call.phase == VoicePhase.LISTENING || call.phase == VoicePhase.WAITING) &&
                            clock.nowMs() - checkNotNull(call.micOpenedAt) >= MIC_WARMUP_DROP_MS) {
                            runCatching { call.session?.sendPcm(pcm) }.onFailure { onError(call.id) }
                        }
                    } finally {
                        lock.unlock()
                    }
                }
            }
        } catch (_: Exception) {
            finish(call, MuseText.MIC_UNAVAILABLE)
            return
        }
        listen(call)
    }

    private fun listen(call: Call) {
        call.phase = VoicePhase.LISTENING
        call.session?.setInputActive(true)
        arm(call, call.silenceMs) { finish(it) }
        publish(call)
    }

    private fun voiceEvent(call: Call, event: VoiceCallEvent) {
        when (event) {
            is VoiceCallEvent.AudioLevel -> if (call.phase == VoicePhase.LISTENING && call.speaking != event.speaking) {
                call.speaking = event.speaking
                if (event.speaking) {
                    call.silenceMs = FOLLOW_UP_SILENCE_MS
                    cancelPhaseTimer(call)
                } else arm(call, call.silenceMs) { finish(it) }
            }
            is VoiceCallEvent.WorkingChanged -> when {
                event.working && call.phase == VoicePhase.LISTENING -> {
                    call.phase = VoicePhase.WAITING
                    arm(call, REPLY_TIMEOUT_MS) { finish(it, MuseText.TIMEOUT) }
                    publish(call)
                }
                !event.working && call.phase == VoicePhase.WAITING -> listen(call)
                else -> Unit
            }
            is VoiceCallEvent.TranscriptDelta -> replyText(call, event.responseId, event.text, false)
            is VoiceCallEvent.TranscriptDone -> replyText(call, event.responseId, event.text, true)
            is VoiceCallEvent.ResponseDone -> if (beginReply(call, event.responseId)) {
                call.responseDone = true
                caption(call, true)
                if (call.pendingAudio == 0) completeTurn(call)
            }
            else -> Unit
        }
    }

    private fun beginReply(call: Call, responseId: String?): Boolean {
        if (call.phase !in REPLY_PHASES || responseId in call.discardedResponses) return false
        if (call.phase == VoicePhase.REPLYING) {
            if (responseId != null && call.responseId != null && responseId != call.responseId) return false
            if (call.responseId == null) call.responseId = responseId
            return true
        }
        call.responseId = responseId
        call.replyText = ""
        call.phase = VoicePhase.REPLYING
        call.session?.setInputActive(false)
        cancelPhaseTimer(call)
        publish(call)
        return true
    }

    private fun replyText(call: Call, id: String?, text: String, final: Boolean) {
        if (!beginReply(call, id)) return
        call.replyText = VoiceTextSanitizer.sanitize(if (final) text else call.replyText + text, VoiceTextSanitizer.MAX_REPLY_CHARS)
        caption(call, final)
    }

    private fun play(call: Call, chunk: VoicePcmChunk) {
        if (!beginReply(call, chunk.responseId)) return
        val generation = call.playbackGeneration
        call.pendingAudio++
        audio.playPcm(chunk) {
            dispatch(call.id) {
                if (it.playbackGeneration != generation) return@dispatch
                it.pendingAudio--
                if (it.responseDone && it.pendingAudio == 0) completeTurn(it)
            }
        }
    }

    private fun completeTurn(call: Call) {
        call.responseId?.let(call.discardedResponses::add)
        call.playbackGeneration++
        call.pendingAudio = 0
        call.responseDone = false
        call.speaking = false
        if (++call.turns >= MAX_TURNS) {
            finish(call)
            return
        }
        val end = call.replyText.trimEnd { it.isWhitespace() || it in "。.!！…」』）”" }
        call.silenceMs = if (QUESTION_ENDINGS.any(end::endsWith)) QUESTION_SILENCE_MS else FOLLOW_UP_SILENCE_MS
        listen(call)
    }

    private fun caption(call: Call, immediate: Boolean) {
        val elapsed = call.lastCaptionAt?.let { clock.nowMs() - it } ?: TRANSCRIPT_THROTTLE_MS
        if (immediate || elapsed >= TRANSCRIPT_THROTTLE_MS) {
            call.captionTimer?.cancel()
            call.captionTimer = null
            call.lastCaptionAt = clock.nowMs()
            publish(call)
        } else if (call.captionTimer == null) {
            call.captionTimer = clock.schedule(TRANSCRIPT_THROTTLE_MS - elapsed) {
                dispatch(call.id) {
                    it.captionTimer = null
                    caption(it, false)
                }
            }
        }
    }

    private fun arm(call: Call, delay: Long, action: (Call) -> Unit) {
        cancelPhaseTimer(call)
        val ticket = call.timerGeneration
        call.phaseTimer = clock.schedule(delay) {
            dispatch(call.id) { if (it.timerGeneration == ticket) action(it) }
        }
    }

    private fun cancelPhaseTimer(call: Call) {
        call.timerGeneration++
        call.phaseTimer?.cancel()
        call.phaseTimer = null
    }

    private fun dispatch(id: Long, action: (Call) -> Unit) {
        clock.postMain {
            lock.withLock {
                val call = active?.takeIf { it.id == id } ?: return@withLock
                try {
                    action(call)
                } catch (_: Exception) {
                    if (active === call) finish(call, MuseText.CONNECTION_FAILED)
                }
            }
        }
    }

    private fun publish(call: Call) {
        val snapshot = VoiceOverlayState(call.phase, call.userText, call.replyText, noticeToken = call.id)
        clock.postMain { lock.withLock { if (active === call) runCatching { onState(snapshot) } } }
    }

    private fun finish(call: Call, error: String? = null) {
        active = null

        runCatching { audio.closeMicNow() }
        runCatching { audio.stopPlaybackAndFlush() }
        runCatching { call.session?.setInputActive(false) }
        runCatching { call.deadline?.cancel() }
        runCatching { call.phaseTimer?.cancel() }
        runCatching { call.captionTimer?.cancel() }
        call.prepare?.cancel()
        call.session?.let(::stopSession)
        publishEnd(error)
    }

    fun showError(errorText: String): Unit = lock.withLock {
        val label = MuseText.errorLabel(errorText)
        active?.let { finish(it, label) } ?: publishEnd(label)
    }

    private fun dismissError() {
        if (showingError) publishEnd(null)
    }

    private fun publishEnd(error: String?) {
        errorTimer?.cancel()
        showingError = error != null
        val stopped = ++generation
        val state = VoiceOverlayState(if (error == null) VoicePhase.IDLE else VoicePhase.ERROR, errorText = error)
        clock.postMain { lock.withLock { if (generation == stopped) runCatching { onState(state) } } }
        errorTimer = if (showingError) clock.schedule(ERROR_DISPLAY_MS) {
            clock.postMain { lock.withLock { if (generation == stopped) dismissError() } }
        } else null
    }

    private fun stopSession(session: MuseCallSession) {
        scope.launch { runCatching { session.stop() } }
    }

    companion object {
        const val ERROR_DISPLAY_MS = 8_000L
        const val HALF_DUPLEX = true
        const val REGISTER_DEVICE = false
        const val NOTICE_WAIT_MS = 1_500L
        const val PREPARING_TIMEOUT_MS = 60_000L
        const val INITIAL_SILENCE_MS = 10_000L
        const val FOLLOW_UP_SILENCE_MS = 15_000L
        const val QUESTION_SILENCE_MS = 30_000L
        const val REPLY_TIMEOUT_MS = 45_000L
        const val MAX_TURNS = 2
        const val CALL_TIMEOUT_MS = 120_000L
        const val TRANSCRIPT_THROTTLE_MS = 200L
        const val CHIME_SETTLE_MS = 300L
        const val MIC_WARMUP_DROP_MS = 200L
        private val QUESTION_ENDINGS = listOf("?", "？", "ですか", "ますか", "しょうか")
        private val REPLY_PHASES = setOf(VoicePhase.LISTENING, VoicePhase.WAITING, VoicePhase.REPLYING)
    }
}
