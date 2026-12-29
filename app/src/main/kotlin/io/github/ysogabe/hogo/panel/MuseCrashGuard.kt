package io.github.ysogabe.hogo.panel

object MuseCrashGuard {
    const val MAX_CONSECUTIVE_CRASHES = 2
    const val STABLE_WINDOW_MS = 15_000L

    fun onAppStart(prefs: PanelPrefs): Boolean {
        if (prefs.voiceRoute != VoiceRoute.MUSE) return false
        if (prefs.crashCount >= MAX_CONSECUTIVE_CRASHES) {
            prefs.voiceRoute = VoiceRoute.OFF
            prefs.autoDisabledAfterCrash = true
            prefs.crashCount = 0
            return false
        }
        prefs.crashCount++
        return true
    }

    fun markStable(prefs: PanelPrefs) { prefs.crashCount = 0 }

    fun onCleanPause(prefs: PanelPrefs) { prefs.crashCount = 0 }
}
