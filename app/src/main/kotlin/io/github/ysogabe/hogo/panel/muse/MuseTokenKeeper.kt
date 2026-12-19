package io.github.ysogabe.hogo.panel.muse

import io.github.ysogabe.hogo.panel.MusePartnerState
import io.github.ysogabe.hogo.panel.VoiceRoute
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

interface MuseRefreshApi {
    fun refresh(accessToken: String, refreshToken: String, sdkToken: String, apiRoot: String): TokenRefreshAnswer
}

class DefaultMuseRefreshApi(private val deviceId: () -> String) : MuseRefreshApi {
    override fun refresh(accessToken: String, refreshToken: String, sdkToken: String, apiRoot: String) =
        MuseApi.refreshDeviceToken(refreshToken, deviceId(), apiRoot, sdkToken)
}

enum class RefreshResult {
    SKIPPED_OFF, SKIPPED_STATE, SKIPPED_FRESH, SKIPPED_OFFLINE, UPDATED, UNAUTHORIZED, FAILED,
}

class MuseTokenKeeper(
    private val store: MuseStore,
    private val refreshApi: MuseRefreshApi? = null,
    private val routeProvider: () -> VoiceRoute,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val isOnline: () -> Boolean = { true },
    private val onStateChanged: () -> Unit = {},
) {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val refreshLock = Any()
    private var monitor: ScheduledFuture<*>? = null

    @Synchronized
    fun start() {
        if (executor.isShutdown || monitor != null || routeProvider() != VoiceRoute.MUSE ||
            store.partnerState() != MusePartnerState.READY) return
        monitor = executor.scheduleWithFixedDelay({ refreshNow() }, 0, MONITOR_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stop() {
        monitor?.cancel(false)
        monitor = null
    }

    fun needsRefresh(record: StoredPairingRecord, now: Long = nowMs()): Boolean {
        if (!record.confirmed || record.invalidated) return false
        val savedAt = record.pairing.accessTokenSavedAt
        return savedAt <= 0L || now < savedAt || now - savedAt >= THREE_HOURS_MS
    }

    fun refreshNow(force: Boolean = false): RefreshResult {
        val result = synchronized(refreshLock) {
            runCatching { refresh(force) }.getOrDefault(RefreshResult.FAILED)
        }
        if (result == RefreshResult.UPDATED || result == RefreshResult.UNAUTHORIZED) {
            runCatching(onStateChanged)
        }
        return result
    }

    private fun refresh(force: Boolean): RefreshResult {
        if (routeProvider() != VoiceRoute.MUSE) return RefreshResult.SKIPPED_OFF
        val record = store.loadRecord()?.takeIf { it.confirmed && !it.invalidated }
            ?: return RefreshResult.SKIPPED_STATE
        if (!force && !needsRefresh(record)) return RefreshResult.SKIPPED_FRESH
        if (!isOnline()) return RefreshResult.SKIPPED_OFFLINE
        val sdkToken = store.loadSdkToken() ?: return RefreshResult.FAILED
        val pairing = record.pairing
        val hash = MuseStore.sha256Hex(pairing.refreshToken)
        val identity = store.beginRotationIfCurrent(record, sdkToken) ?: return RefreshResult.SKIPPED_STATE
        val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2.ifEmpty { pairing.apiUrl })
        val api = refreshApi ?: DefaultMuseRefreshApi { identity.deviceId }
        val answer = api.refresh(pairing.accessToken, pairing.refreshToken, sdkToken, apiRoot)
        return when (answer.status) {
            200 -> {
                val access = answer.accessToken ?: return RefreshResult.FAILED
                val refresh = answer.refreshToken ?: return RefreshResult.FAILED
                if (!validCredential(access) || !validCredential(refresh)) return RefreshResult.FAILED
                if (store.applyRefreshSuccess(pairing.pairingId, hash, access, refresh)) RefreshResult.UPDATED
                else RefreshResult.SKIPPED_STATE
            }
            401 -> if (store.applyRefreshUnauthorized(pairing.pairingId, hash)) RefreshResult.UNAUTHORIZED
                else RefreshResult.SKIPPED_STATE
            else -> RefreshResult.FAILED
        }
    }

    @Synchronized
    fun onPartnerConfirmedAsync() {
        if (!executor.isShutdown) executor.execute { refreshNow(force = true) }
    }

    @Synchronized
    fun shutdown() {
        stop()
        executor.shutdownNow()
    }

    companion object {
        const val THREE_HOURS_MS = 3L * 60L * 60L * 1000L
        const val MONITOR_INTERVAL_MS = 60_000L
    }
}
