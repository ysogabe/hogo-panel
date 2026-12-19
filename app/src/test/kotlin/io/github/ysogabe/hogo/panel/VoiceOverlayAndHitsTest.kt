package io.github.ysogabe.hogo.panel

import org.junit.Assert.*
import org.junit.Test

class VoiceOverlayAndHitsTest {
    @Test fun sanitizerCountsKeptCodePointsAndRemovesControls() {
        assertEquals("A😀", VoiceTextSanitizer.sanitize("\u0000A\u200D😀\uD800B", 2))
        assertEquals("AB", VoiceTextSanitizer.sanitize("A\uD800\n\u2028\u2029\uE000\u2066\uDC00B", 10))
        assertEquals("", VoiceTextSanitizer.sanitize("A", 0))
        assertEquals("", VoiceTextSanitizer.sanitizeVmName(" \u2066 "))
        assertEquals("😀".repeat(40), VoiceTextSanitizer.sanitizeVmName("😀".repeat(41)))
    }

    @Test fun stateStringsOmitPrivateValues() {
        val state = VoiceOverlayState(VoicePhase.ERROR, "user", "reply", "error", 42)
        assertEquals("VoiceOverlayState(phase=ERROR, active=true)", state.toString())
        assertFalse(VoiceOverlayState().active)
        assertEquals(MuseText.CONNECTION_FAILED, MuseText.errorLabel(state.errorText))
        assertEquals(MuseText.TIMEOUT, MuseText.errorLabel(MuseText.TIMEOUT))
        val snapshot = MuseSettingsSnapshot(tokenFingerprint = "fingerprint", vmName = "name")
        assertEquals("MuseSettingsSnapshot(partnerState=UNREGISTERED)", snapshot.toString())
    }

    @Test fun headerButtonsTakePriorityOverHold() {
        val model = PanelModel(0)
        assertEquals(Hit.HeaderHold, PanelHits.at(model, 820f, 38f, 0))
        assertEquals(Hit.SettingsButton, PanelHits.at(model, 820f, 38f, 0, settingsVisible = true))
        assertEquals(Hit.MicButton, PanelHits.at(model, 750f, 38f, 0, micVisible = true))
    }

    @Test fun overlaySwallowsBackgroundAndHasTwoTargets() {
        val model = PanelModel(0)
        assertEquals(Hit.Swallow, PanelHits.at(model, 900f, 38f, 0, voiceActive = true))
        assertEquals(Hit.VoiceOverlayBody, PanelHits.at(model, 44f, 390f, 0, voiceActive = true))
        assertEquals(Hit.VoiceEndButton, PanelHits.at(model, 840f, 390f, 0, voiceActive = true))
        model.enterClock()
        assertNull(PanelHits.at(model, 840f, 390f, 0, voiceActive = true))
    }

    private class Host : PanelHost {
        val timers = mutableSetOf<PanelTimer>()
        val events = mutableListOf<String>()
        override fun requestRedraw() {}
        override fun schedule(timer: PanelTimer, delayMs: Long) { timers.add(timer) }
        override fun cancel(timer: PanelTimer) { timers.remove(timer) }
        override fun onClockChanged(clockOn: Boolean) { events.add(if (clockOn) "clock" else "home") }
        override fun updateClockBadges() {}
        override fun onVoiceStopRequired() { events.add("stop") }
        override fun onOpenSettings() { events.add("settings") }
        override fun onVoiceEndTapped() { events.add("end") }
    }

    @Test fun activeVoicePreventsIdleClockAndVoiceEndRestartsIdle() {
        val host = Host()
        var now = 0L
        val controller = PanelController(PanelModel(now), host, { now }, { 0L })
        controller.resume()
        assertTrue(PanelTimer.IDLE in host.timers)
        controller.onVoiceStarted()
        assertFalse(PanelTimer.IDLE in host.timers)
        now = 180_001L
        controller.onTimer(PanelTimer.IDLE)
        controller.onDown(100f, 200f)
        controller.onUp(100f, 200f)
        assertEquals(Screen.HOME, controller.model.screen)
        assertFalse(PanelTimer.IDLE in host.timers)
        assertTrue(controller.onBack())
        assertEquals("end", host.events.last())
        controller.onVoiceEnded()
        assertTrue(PanelTimer.IDLE in host.timers)
        controller.onTimer(PanelTimer.IDLE)
        assertEquals(Screen.HOME, controller.model.screen)
    }

    @Test fun explicitTransitionsStopVoiceSynchronouslyAndResetActive() {
        val host = Host()
        val controller = PanelController(PanelModel(0), host, { 0L }, { 0L })
        controller.onVoiceStarted()
        controller.perform(Hit.SettingsButton, 0)
        assertEquals(listOf("stop", "settings"), host.events)
        assertFalse(controller.voiceActive)
        host.events.clear()
        controller.onVoiceStarted()
        controller.perform(Hit.ClockButton, 0)
        assertEquals(listOf("stop", "clock"), host.events)
        assertFalse(controller.voiceActive)
        host.events.clear()
        controller.onVoiceStarted()
        controller.pause()
        assertEquals(listOf("stop", "home"), host.events)
        assertFalse(controller.voiceActive)
        host.events.clear()
        controller.onVoiceStarted()
        controller.stopVoiceImmediately()
        controller.stopVoiceImmediately() // 冪等
        assertEquals(listOf("stop"), host.events)
        assertFalse(controller.voiceActive)
    }

    @Test fun statusAndTimeLeaveSpaceForTheHeaderButtons() {
        val positions = listOf(
            Triple(false, false, PanelLayout.clockButton),
            Triple(true, false, PanelLayout.settingsButton),
            Triple(true, true, PanelLayout.micButton),
        )
        for ((settings, mic, firstButton) in positions) {
            val time = PanelLayout.headerTimeRight(settings, mic)
            val status = PanelLayout.statusRight(settings, mic)
            assertEquals(100f, time - status, 0f)
            assertTrue(time < firstButton.left)
        }
    }
}
