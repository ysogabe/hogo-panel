package io.github.ysogabe.hogo.panel

enum class MusePartnerState { UNREGISTERED, TOKEN_SAVED, PAIRING, PENDING_CONFIRM, READY, INVALIDATED }

/** Status and SDK error messages are local UI strings supplied by the bridge. */
class MuseSettingsSnapshot(
    val partnerState: MusePartnerState = MusePartnerState.UNREGISTERED,
    val tokenFingerprint: String? = null,
    val advName: String? = null,
    val remainingSeconds: Int = 0,
    val connectedDeviceCount: Int = 0,
    val vmName: String? = null,
    val statusMessage: String? = null,
    val invalidatedWithin24h: Boolean = false,
    val sdkTokenError: String? = null,
) {
    override fun toString(): String = "MuseSettingsSnapshot(partnerState=$partnerState)"
}

interface MuseSettingsBridge {
    fun snapshot(): MuseSettingsSnapshot
    fun setListener(listener: ((MuseSettingsSnapshot) -> Unit)?)
    fun onRouteChanged(route: VoiceRoute)
    fun startPairing(): Boolean
    fun stopPairing()
    fun confirmPartner()
    fun rejectPartner()
    fun unpair()
    /** Reports a local UI message. */
    fun testConnection(onResult: (ok: Boolean, message: String) -> Unit)
}

object NoOpMuseSettingsBridge : MuseSettingsBridge {
    override fun snapshot() = MuseSettingsSnapshot()
    override fun setListener(listener: ((MuseSettingsSnapshot) -> Unit)?) = Unit
    override fun onRouteChanged(route: VoiceRoute) = Unit
    override fun startPairing() = false
    override fun stopPairing() = Unit
    override fun confirmPartner() = Unit
    override fun rejectPartner() = Unit
    override fun unpair() = Unit
    override fun testConnection(onResult: (ok: Boolean, message: String) -> Unit) {
        onResult(false, MuseText.UNREGISTERED)
    }
}

object MuseSettingsBridgeHolder {
    @Volatile var activator: (() -> MuseSettingsBridge)? = null
    @Volatile var deactivator: (() -> Unit)? = null

    fun activate(): MuseSettingsBridge = activator?.invoke()?.also { current = it } ?: current

    fun teardownIfOff() {
        deactivator?.invoke()
    }

    @Volatile var current: MuseSettingsBridge = NoOpMuseSettingsBridge
}
