package io.github.ysogabe.hogo.panel.muse

import io.github.ysogabe.hogo.panel.MuseText
import io.github.ysogabe.hogo.panel.VoiceOverlayState
import io.github.ysogabe.hogo.panel.VoicePhase
import java.util.PriorityQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.*
import org.junit.Test

class MuseCallTest {
    private class FakeClock : MuseCallClock {
        private class Task(val at: Long, val order: Long, val run: Runnable) {
            var cancelled = false
        }

        private val tasks = PriorityQueue(compareBy<Task> { it.at }.thenBy { it.order })
        private var nextOrder = 0L
        private var now = 0L

        override fun nowMs() = now

        override fun schedule(delayMs: Long, task: Runnable): Cancelable {
            val scheduled = Task(now + delayMs, nextOrder++, task)
            tasks += scheduled
            return Cancelable { scheduled.cancelled = true }
        }

        override fun postMain(task: Runnable) = task.run()

        fun advance(ms: Long) {
            val target = now + ms
            while (tasks.peek()?.let { it.at <= target } == true) {
                val task = tasks.remove()
                now = task.at
                if (!task.cancelled) task.run.run()
            }
            now = target
        }
    }

    private class FakeAudio : MuseCallAudio {
        var opens = 0
        var closes = 0
        var flushes = 0
        var throwOnClose = false
        var chime: (() -> Unit)? = null
        var frame: ((ByteArray) -> Unit)? = null
        var played: (() -> Unit)? = null

        override fun openMic(onFrame: (ByteArray) -> Unit) {
            opens++
            frame = onFrame
        }

        override fun closeMicNow() {
            closes++
            if (throwOnClose) error("test close failure")
        }

        override fun playPcm(chunk: VoicePcmChunk, onPlayed: () -> Unit) {
            played = onPlayed
        }

        override fun stopPlaybackAndFlush() { flushes++ }
        override fun playChime(onComplete: () -> Unit) { chime = onComplete }
    }

    private class FakeBackend : MuseCallBackend, MuseCallSession {
        var sent = 0
        var interrupted = 0
        var stopped = 0
        var hang = false
        var failPrepare = false
        var failStop = false
        lateinit var events: (MuseCallEvent) -> Unit

        override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit): MuseCallSession {
            if (failPrepare) error("test prepare failure")
            if (hang) suspendCancellableCoroutine<Unit> {}
            events = onEvent
            return this
        }

        override fun start() = Unit
        override fun sendPcm(pcm: ByteArray) { sent++ }
        override fun bargeIn() { interrupted++ }
        override suspend fun stop() {
            stopped++
            if (failStop) error("test stop failure")
        }
    }

    private class Fixture {
        val clock = FakeClock()
        val audio = FakeAudio()
        val backend = FakeBackend()
        val states = mutableListOf<VoiceOverlayState>()
        val call = MuseCall(backend, audio, clock, states::add, Dispatchers.Unconfined)
        val state get() = states.last()

        fun listen() {
            call.start()
            call.onNoticeDrawn(state.noticeToken)
            checkNotNull(audio.chime).invoke()
            clock.advance(300)
            assertEquals(VoicePhase.LISTENING, state.phase)
        }

        fun voice(event: VoiceCallEvent) = backend.events(MuseCallEvent.Voice(event))

        fun reply(id: String, text: String) {
            voice(VoiceCallEvent.TranscriptDone(id, text))
            backend.events(MuseCallEvent.Audio(VoicePcmChunk(id, byteArrayOf(1))))
        }
    }

    @Test fun noticeIsMandatoryAndTimesOut() = with(Fixture()) {
        call.start()
        call.onNoticeDrawn(state.noticeToken + 1)
        clock.advance(1_499)
        assertEquals(VoicePhase.NOTICE_WAIT, state.phase)
        assertEquals(0, audio.opens)
        clock.advance(1)
        assertEquals(VoicePhase.ERROR, state.phase)
        assertEquals(MuseText.MIC_UNAVAILABLE, state.errorText)
    }

    @Test fun errorDismissesAfterEightSecondsOrOnTapOrStop() = with(Fixture()) {
        call.start()
        clock.advance(1_500)
        clock.advance(7_999)
        assertEquals(VoicePhase.ERROR, state.phase)
        clock.advance(1)
        assertEquals(VoicePhase.IDLE, state.phase)

        call.showError("unexpected detail")
        assertEquals(MuseText.CONNECTION_FAILED, state.errorText)
        call.onOverlayTapped()
        assertEquals(VoicePhase.IDLE, state.phase)

        call.showError(MuseText.OFF)
        assertEquals(MuseText.OFF, state.errorText)
        call.stopImmediately()
        assertEquals(VoicePhase.IDLE, state.phase)
        call.start()
        clock.advance(100)
        assertEquals(VoicePhase.NOTICE_WAIT, state.phase)
    }

    @Test fun chimeSettleAndMicWarmupAreSeparate() = with(Fixture()) {
        call.start()
        call.onNoticeDrawn(state.noticeToken)
        clock.advance(500)
        assertEquals(0, audio.opens)
        checkNotNull(audio.chime).invoke()
        clock.advance(299)
        assertEquals(0, audio.opens)
        clock.advance(1)
        assertEquals(1, audio.opens)
        checkNotNull(audio.frame).invoke(byteArrayOf(1))
        assertEquals(0, backend.sent)
        clock.advance(200)
        checkNotNull(audio.frame).invoke(byteArrayOf(1))
        assertEquals(1, backend.sent)
    }

    @Test fun halfDuplexInterruptionAndTwoTurnLimit() = with(Fixture()) {
        listen()
        clock.advance(200)
        reply("one", "first")
        assertEquals(VoicePhase.REPLYING, state.phase)
        checkNotNull(audio.frame).invoke(byteArrayOf(1))
        assertEquals(0, backend.sent)
        val late = checkNotNull(audio.played)
        call.onOverlayTapped()
        assertEquals(1, audio.flushes)
        assertEquals(1, backend.interrupted)
        assertEquals(VoicePhase.LISTENING, state.phase)
        late()
        voice(VoiceCallEvent.ResponseDone("one"))
        checkNotNull(audio.frame).invoke(byteArrayOf(1))
        assertEquals(1, backend.sent)
        reply("two", "second")
        voice(VoiceCallEvent.ResponseDone("two"))
        assertEquals(VoicePhase.REPLYING, state.phase)
        checkNotNull(audio.played).invoke()
        assertEquals(VoicePhase.IDLE, state.phase)
    }

    @Test fun silenceLimits() {
        with(Fixture()) {
            listen()
            clock.advance(9_999)
            assertEquals(VoicePhase.LISTENING, state.phase)
            clock.advance(1)
            assertEquals(VoicePhase.IDLE, state.phase)
        }
        with(Fixture()) {
            listen()
            voice(VoiceCallEvent.AudioLevel(100, true))
            clock.advance(10_000)
            voice(VoiceCallEvent.AudioLevel(0, false))
            clock.advance(14_999)
            assertEquals(VoicePhase.LISTENING, state.phase)
            clock.advance(1)
            assertEquals(VoicePhase.IDLE, state.phase)
        }
        with(Fixture()) {
            listen()
            voice(VoiceCallEvent.TranscriptDone("one", "どうですか？"))
            voice(VoiceCallEvent.ResponseDone("one"))
            clock.advance(29_999)
            assertEquals(VoicePhase.LISTENING, state.phase)
            clock.advance(1)
            assertEquals(VoicePhase.IDLE, state.phase)
        }
    }

    @Test fun preparationAndReplyWaitTimeouts() {
        with(Fixture()) {
            backend.hang = true
            call.start()
            call.onNoticeDrawn(state.noticeToken)
            clock.advance(59_999)
            assertEquals(VoicePhase.CONNECTING, state.phase)
            clock.advance(1)
            assertEquals(MuseText.TIMEOUT, state.errorText)
        }
        with(Fixture()) {
            listen()
            voice(VoiceCallEvent.WorkingChanged(true))
            clock.advance(44_999)
            assertEquals(VoicePhase.WAITING, state.phase)
            clock.advance(1)
            assertEquals(MuseText.TIMEOUT, state.errorText)
        }
    }

    @Test fun overallTimeoutClosesListeningWaitingAndReplying() {
        for (phase in listOf(VoicePhase.LISTENING, VoicePhase.WAITING, VoicePhase.REPLYING)) {
            with(Fixture()) {
                listen()
                voice(VoiceCallEvent.AudioLevel(100, true))
                clock.advance(119_699)
                when (phase) {
                    VoicePhase.WAITING -> voice(VoiceCallEvent.WorkingChanged(true))
                    VoicePhase.REPLYING -> reply("one", "first")
                    else -> Unit
                }
                assertEquals(phase, state.phase)
                clock.advance(1)
                assertEquals(VoicePhase.IDLE, state.phase)
                assertEquals(1, audio.closes)
                assertEquals(1, backend.stopped)
            }
        }
    }

    @Test fun stopSynchronouslyClosesAudioAndDiscardsLateEventsEvenWhenCleanupThrows() = with(Fixture()) {
        listen()
        val id = state.noticeToken
        val lateEvent = backend.events
        audio.throwOnClose = true
        backend.failStop = true
        call.stopImmediately()
        assertEquals(1, audio.closes)
        assertEquals(1, audio.flushes)
        assertEquals(1, backend.stopped)
        assertEquals(VoicePhase.IDLE, state.phase)
        call.start()
        val newNotice = state.noticeToken
        call.onNoticeDrawn(id)
        call.onError(id)
        lateEvent(MuseCallEvent.Voice(VoiceCallEvent.WorkingChanged(true)))
        assertEquals(VoicePhase.NOTICE_WAIT, state.phase)
        assertEquals(newNotice, state.noticeToken)
        assertEquals(1, audio.opens)
    }

    @Test fun backendFailureBecomesFixedError() = with(Fixture()) {
        backend.failPrepare = true
        call.start()
        call.onNoticeDrawn(state.noticeToken)
        assertEquals(MuseText.CONNECTION_FAILED, state.errorText)
        assertEquals(0, audio.opens)
    }

    @Test fun transcriptsCoalesceFor200MsAndFinalPublishesImmediately() = with(Fixture()) {
        listen()
        voice(VoiceCallEvent.TranscriptDelta("one", "a"))
        assertEquals("a", state.replyText)
        val count = states.size
        voice(VoiceCallEvent.TranscriptDelta("one", "b"))
        voice(VoiceCallEvent.TranscriptDelta("one", "c"))
        clock.advance(199)
        assertEquals(count, states.size)
        clock.advance(1)
        assertEquals("abc", state.replyText)
        voice(VoiceCallEvent.TranscriptDone("one", "final"))
        assertEquals("final", state.replyText)
    }
}
