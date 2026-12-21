package io.github.ysogabe.hogo.panel.muse

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.ysogabe.hogo.panel.*
import java.io.File
import java.util.concurrent.Executors

internal interface RuntimePairing {
    fun start(): GadgetIdentity
    fun stop()
}

internal fun interface RuntimePairingFactory {
    fun create(saved: () -> Unit, closed: (PairingEnd) -> Unit, peers: (Int) -> Unit): RuntimePairing
}

class MuseRuntimeController internal constructor(
    private val prefs: PanelPrefs,
    private val store: MuseStore,
    private val btNameGuard: BtNameGuard,
    private val tokenKeeper: MuseTokenKeeper,
    callFactory: ((VoiceOverlayState) -> Unit) -> MuseCall,
    private val pairingFactory: RuntimePairingFactory,
    private val connectionTester: (String, String) -> Pair<List<MuseVmEntry>, Int?>,
    private val clock: MuseCallClock,
    private val closeAudio: () -> Unit = {},
) : MuseSettingsBridge {
    constructor(appContext: Context, prefs: PanelPrefs) : this(prefs, Dependencies(appContext, prefs))

    private constructor(prefs: PanelPrefs, deps: Dependencies) : this(
        prefs, deps.store, deps.nameGuard, deps.keeper,
        { onState -> MuseCall(deps.backend, deps.audio, deps.clock, onState) },
        deps.pairingFactory, MuseApi::fetchVmsWithStatus, deps.clock, deps.audio::shutdown,
    ) {
        deps.onKeeperChanged = { clock.postMain { safe { publish() } } }
    }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "muse-runtime").apply { isDaemon = true } }
    private var listener: ((MuseSettingsSnapshot) -> Unit)? = null
    private var overlay: ((VoiceOverlayState) -> Unit)? = null
    private var micVisibility: ((Boolean) -> Unit)? = null
    private var pairing: RuntimePairing? = null
    private var pairingGeneration = 0L
    private var countdown: Cancelable? = null
    private var btRestoreRetry: Cancelable? = null
    private var pairingDeadline = 0L
    private var name: String? = null
    private var connected = 0
    private var status: String? = null
    private var panelForeground = false
    private var destroyed = false
    private val call = callFactory { state -> safe { overlay?.invoke(state) } }

    val micVisible: Boolean get() = runCatching { ready() }.getOrDefault(false)

    fun attachPanel(onStateChanged: (VoiceOverlayState) -> Unit, onMicVisibilityChanged: (Boolean) -> Unit) = safe {
        overlay = onStateChanged
        micVisibility = onMicVisibilityChanged
        onMicVisibilityChanged(micVisible)
    }

    fun detachPanel() = safe {
        overlay = null
        micVisibility = null
    }

    fun onPanelResume() = safe {
        panelForeground = true
        importAndPublish()
    }

    fun onPanelPause() = safe {
        panelForeground = false
        onVoiceStopRequired()
        tokenKeeper.stop()
        stopPairing()
    }

    fun onResume() = onPanelResume()

    fun onPause() = onPanelPause()

    fun onMicTapped(hasRecordPermission: Boolean, requestRecordPermission: () -> Unit) = safe {
        if (prefs.voiceRoute == VoiceRoute.OFF) call.showError(MuseText.OFF)
        else when (store.partnerState()) {
            MusePartnerState.READY -> if (hasRecordPermission) call.start() else requestRecordPermission()
            MusePartnerState.PENDING_CONFIRM -> call.showError(MuseText.PENDING_CONFIRM)
            MusePartnerState.INVALIDATED -> call.showError(
                if (store.invalidatedWithin24h()) MuseText.INVALIDATED_24H else MuseText.INVALIDATED,
            )
            else -> call.showError(MuseText.UNREGISTERED)
        }
    }

    fun onRecordPermissionResult(granted: Boolean) = safe {
        if (granted && ready()) call.start() else call.showError(MuseText.MIC_UNAVAILABLE)
    }

    fun onNoticeDrawn(token: Long) = safe { call.onNoticeDrawn(token) }
    fun onVoiceOverlayTapped() = safe { call.onOverlayTapped() }
    fun onVoiceEndTapped() = onVoiceStopRequired()
    fun onVoiceStopRequired() = safe { call.stopImmediately() }

    override fun snapshot(): MuseSettingsSnapshot = runCatching {
        MuseSettingsSnapshot(
            partnerState = if (pairing != null && name != null) MusePartnerState.PAIRING else store.partnerState(),
            tokenFingerprint = store.sdkTokenFingerprint(),
            advName = name,
            remainingSeconds = ((pairingDeadline - clock.nowMs() + 999) / 1000).coerceAtLeast(0).toInt(),
            connectedDeviceCount = connected,
            vmName = store.loadRecord()?.vmName,
            statusMessage = status,
            invalidatedWithin24h = store.invalidatedWithin24h(),
            sdkTokenError = prefs.sdkTokenError,
        )
    }.getOrDefault(MuseSettingsSnapshot())

    override fun setListener(listener: ((MuseSettingsSnapshot) -> Unit)?) = safe { this.listener = listener }

    override fun onRouteChanged(route: VoiceRoute) = safe {
        if (route == VoiceRoute.OFF) {
            onPanelPause()
        } else {
            // Do not start periodic tokenKeeper from SettingsActivity while MainActivity is paused.
            importAndPublish()
        }
        publish()
    }

    override fun startPairing(): Boolean = runCatching {
        if (destroyed || pairing != null || prefs.voiceRoute != VoiceRoute.MUSE ||
            store.partnerState() !in setOf(MusePartnerState.TOKEN_SAVED, MusePartnerState.INVALIDATED)) return false
        val generation = ++pairingGeneration
        try {
            val server = pairingFactory.create(
                { clock.postMain { safe {
                    if (generation == pairingGeneration) {
                        clearCountdown()
                        publish()
                    }
                } } },
                { reason -> clock.postMain { safe {
                    if (generation == pairingGeneration) {
                        pairing = null
                        clearCountdown()
                        restoreBtNameWithRetry()
                        status = when (reason) {
                            PairingEnd.COMPLETE -> "ペアリングを受信しました。"
                            PairingEnd.STOPPED -> "ペアリング受付を停止しました。"
                            PairingEnd.TIMEOUT -> "ペアリング受付が時間切れになりました。"
                            PairingEnd.SECOND_DEVICE -> "複数の機器から接続があったため中止しました。"
                            PairingEnd.DISCONNECTED_AFTER_SDK_TOKEN ->
                                "保存前に切断されました。Muse アプリで操作盤を削除し、SDK トークンを再発行してください。"
                            PairingEnd.START_FAILED ->
                                "ペアリングを開始できませんでした。Bluetooth の設定を確認してください。"
                            else -> "ペアリングできませんでした。"
                        }
                        publish()
                    }
                } } },
                { count -> clock.postMain { safe {
                    if (generation == pairingGeneration && pairing != null && name != null) {
                        connected = count
                        publish()
                    }
                } } },
            )
            pairing = server
            name = server.start().bleName
            status = "ペアリング受付中です。"
            pairingDeadline = clock.nowMs() + 180_000L
            tick(generation)
            true
        } catch (_: Exception) {
            stopPairing()
            status = "ペアリングを開始できませんでした。"
            publish()
            false
        }
    }.getOrDefault(false)

    override fun stopPairing() = safe {
        pairingGeneration++
        val server = pairing
        pairing = null
        clearCountdown()
        runCatching { server?.stop() }
        restoreBtNameWithRetry()
        if (server != null) status = "ペアリング受付を停止しました。"
        publish()
    }

    override fun confirmPartner() = safe {
        stopPairing()
        if (store.confirmPartner() != null && ready()) {
            if (panelForeground) tokenKeeper.start()
            tokenKeeper.onPartnerConfirmedAsync()
        }
        publish()
    }

    override fun rejectPartner() = safe {
        stopPairing()
        store.rejectPartner()
        publish()
    }

    override fun unpair() = safe {
        onPause()
        store.unpair()
        prefs.sdkTokenError = null
        publish()
    }

    override fun testConnection(onResult: (Boolean, String) -> Unit) = safe {
        worker.execute {
            val result = runCatching {
                fun fetch(): Pair<List<MuseVmEntry>, Int?>? {
                    val record = store.loadRecord()?.takeIf { it.confirmed && !it.invalidated } ?: return null
                    val p = record.pairing
                    return connectionTester(p.accessToken, ServerHosts.apiRoot(p.apiUrlV2.ifEmpty { p.apiUrl }))
                }
                if (prefs.voiceRoute != VoiceRoute.MUSE) return@runCatching false to CONNECTION_FAILED
                var response = fetch()
                if (response?.second == 401 && tokenKeeper.refreshNow(force = true) == RefreshResult.UPDATED) {
                    response = fetch()
                }
                when {
                    response == null || response.second == 401 -> false to AUTH_FAILED
                    response.first.isNotEmpty() -> true to "接続できました。"
                    else -> false to CONNECTION_FAILED
                }
            }.getOrDefault(false to CONNECTION_FAILED)
            clock.postMain { safe { if (!destroyed) { publish(); onResult(result.first, result.second) } } }
        }
    }

    fun shutdown() = safe {
        onPause()
        btRestoreRetry?.cancel()
        btRestoreRetry = null
        destroyed = true
        detachPanel()
        listener = null
        tokenKeeper.shutdown()
        runCatching(closeAudio)
        worker.shutdownNow()
    }

    private fun ready() = prefs.voiceRoute == VoiceRoute.MUSE && store.partnerState() == MusePartnerState.READY

    private fun restoreBtNameWithRetry(remainingAttempts: Int = BT_RESTORE_MAX_ATTEMPTS) {
        if (btNameGuard.restoreIfNeeded() || prefs.btNameBackup == null || remainingAttempts <= 0 || destroyed) {
            btRestoreRetry?.cancel()
            btRestoreRetry = null
            return
        }
        btRestoreRetry?.cancel()
        btRestoreRetry = clock.schedule(BT_RESTORE_RETRY_MS) {
            clock.postMain { safe {
                if (!destroyed && pairing == null) {
                    restoreBtNameWithRetry(remainingAttempts - 1)
                }
            } }
        }
    }

    private fun importAndPublish() {
        worker.execute {
            safe { store.importPendingSdkToken { prefs.sdkTokenError = it } }
            if (prefs.btNameBackup != null) clock.postMain { safe {
                if (pairing == null) restoreBtNameWithRetry()
            } }
            clock.postMain { safe {
                if (!destroyed) {
                    if (panelForeground && ready()) tokenKeeper.start()
                    publish()
                }
            } }
        }
    }

    private fun tick(generation: Long) {
        publish()
        countdown = clock.schedule(1000) {
            clock.postMain { safe {
                if (generation == pairingGeneration && name != null) {
                    if (clock.nowMs() >= pairingDeadline) {
                        stopPairing()
                        status = "ペアリング受付が時間切れになりました。"
                        publish()
                    } else tick(generation)
                }
            } }
        }
    }

    private fun clearCountdown() {
        countdown?.cancel()
        countdown = null
        pairingDeadline = 0
        name = null
        connected = 0
    }

    private fun publish() {
        runCatching { micVisibility?.invoke(micVisible) }
        runCatching { listener?.invoke(snapshot()) }
    }

    private inline fun safe(action: () -> Unit) {
        runCatching(action)
    }

    private class Dependencies(context: Context, prefs: PanelPrefs) {
        val store = MuseStore(File(context.filesDir, "muse"))
        val nameGuard = bluetoothNameGuard(context, prefs)
        val audio = GatedMuseAudio()
        val clock = HandlerClock()
        @Volatile var onKeeperChanged: () -> Unit = {}
        val keeper = MuseTokenKeeper(store, routeProvider = { prefs.voiceRoute },
            isOnline = { context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null },
            onStateChanged = { onKeeperChanged() },
        )
        val backend = MuseLiveBackend(store, keeper, audio::queuedPlaybackBytes)
        val pairingFactory = RuntimePairingFactory { saved, closed, peers ->
            val server = BleGattPairingServer(context, store, onStatusUpdate = {},
                onPairedSuccess = { saved() }, onClosed = closed,
                changeName = { _, name -> nameGuard.prepareForPairing(name) },
                restoreName = { _, _ -> nameGuard.restoreIfNeeded() },
                onPeerCountChanged = peers,
            )
            object : RuntimePairing {
                override fun start() = server.start()
                override fun stop() = server.stop()
            }
        }
    }

    private class HandlerClock : MuseCallClock {
        private val handler = Handler(Looper.getMainLooper())
        override fun nowMs() = SystemClock.elapsedRealtime()
        override fun schedule(delayMs: Long, task: Runnable): Cancelable {
            handler.postDelayed(task, delayMs)
            return Cancelable { handler.removeCallbacks(task) }
        }
        override fun postMain(task: Runnable) {
            handler.post(task)
        }
    }

    companion object {
        private const val AUTH_FAILED = "認証が無効です。再ペアリングしてください。"
        private const val CONNECTION_FAILED = "接続できませんでした。"
        private const val BT_RESTORE_RETRY_MS = 150L
        private const val BT_RESTORE_MAX_ATTEMPTS = 10
        private val sharedLock = Any()
        @Volatile private var shared: MuseRuntimeController? = null

        fun acquireShared(appContext: Context, prefs: PanelPrefs): MuseRuntimeController =
            synchronized(sharedLock) {
                shared?.takeUnless { it.destroyed } ?: MuseRuntimeController(appContext.applicationContext, prefs).also {
                    shared = it
                }
            }

        fun shutdownShared() {
            val instance = synchronized(sharedLock) {
                shared.also { shared = null }
            }
            instance?.shutdown()
        }
    }
}
