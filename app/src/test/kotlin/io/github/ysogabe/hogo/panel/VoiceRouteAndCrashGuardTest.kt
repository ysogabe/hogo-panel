package io.github.ysogabe.hogo.panel

import org.junit.Assert.*
import org.junit.Test

class VoiceRouteAndCrashGuardTest {
    private class Prefs : PanelPrefs {
        override var voiceRoute = VoiceRoute.OFF
        override var btNameBackup: String? = null
        override var crashCount = 0
        override var autoDisabledAfterCrash = false
        override var sdkTokenError: String? = null
    }

    @Test fun onlyMuseOptsIn() {
        for (raw in listOf(null, "off", "", "MUSE", "unknown")) {
            assertEquals(VoiceRoute.OFF, VoiceRoute.fromStored(raw))
        }
        for (route in VoiceRoute.entries) assertEquals(route, VoiceRoute.fromStored(route.toStored()))
        assertFalse(MuseCrashGuard.onAppStart(Prefs()))
    }

    @Test fun twoInterruptedStartsDisableMuse() {
        val prefs = Prefs().apply { voiceRoute = VoiceRoute.MUSE }
        repeat(2) {
            assertTrue(MuseCrashGuard.onAppStart(prefs))
            assertEquals(it + 1, prefs.crashCount)
        }
        assertFalse(MuseCrashGuard.onAppStart(prefs))
        assertEquals(VoiceRoute.OFF, prefs.voiceRoute)
        assertEquals(0, prefs.crashCount)
        assertTrue(prefs.autoDisabledAfterCrash)
    }

    @Test fun stableWindowAndCleanPauseResetTheCount() {
        val prefs = Prefs().apply { voiceRoute = VoiceRoute.MUSE }
        assertTrue(MuseCrashGuard.onAppStart(prefs))
        MuseCrashGuard.markStable(prefs)
        assertEquals(0, prefs.crashCount)
        assertTrue(MuseCrashGuard.onAppStart(prefs))
        MuseCrashGuard.onCleanPause(prefs)
        assertEquals(0, prefs.crashCount)
    }
}
