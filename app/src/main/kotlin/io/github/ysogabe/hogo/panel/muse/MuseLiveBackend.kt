package io.github.ysogabe.hogo.panel.muse

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select

class MuseLiveBackend(
    private val store: MuseStore,
    private val tokenKeeper: MuseTokenKeeper,
    private val queuedPlaybackBytesProvider: () -> Int,
    private val linkFactory: ((String, String, String, () -> Boolean) -> LinkSession)? = null,
    private val fetchVms: (String, String) -> Pair<List<MuseVmEntry>, Int?> = MuseApi::fetchVmsWithStatus,
    private val wakeVm: (String, String, String) -> WakeVmAnswer = MuseApi::wakeVm,
) : MuseCallBackend {
    override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit): MuseCallSession {
        fun load() = store.loadRecord()?.takeIf { it.confirmed && !it.invalidated }
            ?: throw IOException("Muse auth invalid")
        var record = load()
        val ownerKey = record.pairing.ownerKey()
        val owns = {
            store.loadRecord()?.let { it.confirmed && !it.invalidated && it.pairing.ownerKey() == ownerKey } == true
        }
        fun reload() {
            record = load()
            if (record.pairing.ownerKey() != ownerKey) throw IOException("Muse pairing changed")
        }
        if (tokenKeeper.needsRefresh(record)) {
            tokenKeeper.refreshNow()
            reload()
        }
        fun apiRoot() = record.pairing.run { ServerHosts.apiRoot(apiUrlV2.ifEmpty { apiUrl }) }
        fun fetch() = fetchVms(record.pairing.accessToken, apiRoot())
        var (vms, status) = fetch()
        if (status == 401) {
            if (tokenKeeper.refreshNow(force = true) != RefreshResult.UPDATED) throw IOException("Muse auth rejected")
            reload()
            val retry = fetch()
            vms = retry.first
            status = retry.second
        }
        if (status == 401) throw IOException("Muse auth rejected")
        val vm = MuseApi.selectVm(vms, record.pairing.preferredVmId) ?: throw IOException("Muse VM unavailable")
        val vmId = MuseApi.vmSessionId(vm)
        for (attempt in 0..1) {
            val host = ServerHosts.noiseHost(record.pairing.noiseHost)
            val link = linkFactory?.invoke(host, vmId, vm.vmAuthToken, owns)
                ?: LinkSession(host, vmId, vm.vmAuthToken, ownerGuard = owns)
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
            val stop = CompletableDeferred<Unit>()
            val outcome = scope.async { link.run(stop) }
            var transferred = false
            try {
                val failure = coroutineScope {
                    val ready = async { link.waitTransportReady() }
                    try {
                        select<LinkOutcome?> {
                            ready.onAwait { null }
                            outcome.onAwait { it }
                        }
                    } finally {
                        ready.cancel()
                    }
                }
                if (failure == null) {
                    val session = LiveMuseCallSession(link, store.loadOrCreateIdentity().deviceId, scope, stop, queuedPlaybackBytesProvider, onEvent)
                    transferred = true
                    return session
                }
                if (failure != LinkOutcome.UNREACHABLE || attempt != 0 || !owns()) {
                    throw IOException("Muse connection failed")
                }
            } finally {
                if (!transferred) {
                    stop.complete(Unit)
                    scope.cancel()
                }
            }
            val wake = wakeVm(record.pairing.accessToken, vmId, apiRoot())
            delay(((wake.retryAfterSeconds ?: 2.0).coerceIn(0.0, 5.0) * 1000).toLong())
        }
        throw IOException("Muse connection failed")
    }

    companion object {
        const val REGISTER_DEVICE = false
        const val HALF_DUPLEX = true
    }
}

private class LiveMuseCallSession(
    link: LinkSession,
    deviceId: String,
    private val scope: CoroutineScope,
    private val stopSignal: CompletableDeferred<Unit>,
    queuedPlaybackBytesProvider: () -> Int,
    private val onEvent: (MuseCallEvent) -> Unit,
) : MuseCallSession {
    private val pcm = Channel<Pair<Long, ByteArray>>(50, BufferOverflow.DROP_OLDEST)
    private val stopped = AtomicBoolean()
    private val turnEpoch = AtomicLong(0L)
    private val inputEpoch = AtomicLong(0L)
    @Volatile private var inputAllowed = false
    @Volatile private var lastFrameEpoch = -1L
    private val speech = SpeechActivity(RealtimeVoiceCall.FRAME_MS)
    private var speechHoldMs = 0L
    private var runJob: Job? = null
    private val voice = RealtimeVoiceCall(
        link, deviceId, CallSilenceTimer {},
        directAudioDelivery = true,
        manageSilence = false,
        externalMicGated = { stopped.get() || !inputAllowed || lastFrameEpoch != inputEpoch.get() },
        onRemoteCleanupFailed = { _, _ -> onEvent(MuseCallEvent.RemoteCleanupFailed) },
    ) { event ->
        when (event) {
            is VoiceCallEvent.UserTranscript -> onEvent(MuseCallEvent.UserTranscript(event.text, event.final))
            is VoiceCallEvent.AudioLevel -> {
                speechHoldMs = if (speech.update(event.micRms)) 300L else (speechHoldMs - RealtimeVoiceCall.FRAME_MS).coerceAtLeast(0)
                onEvent(MuseCallEvent.Voice(VoiceCallEvent.AudioLevel(event.micRms, speechHoldMs > 0)))
            }
            is VoiceCallEvent.ResponseDone -> {
                setInputActive(false)
                onEvent(MuseCallEvent.Stamped(turnEpoch.get(), MuseCallEvent.Voice(event)))
            }
            is VoiceCallEvent.TranscriptDelta, is VoiceCallEvent.TranscriptDone, is VoiceCallEvent.WorkingChanged -> {
                onEvent(MuseCallEvent.Stamped(turnEpoch.get(), MuseCallEvent.Voice(event)))
            }
            else -> onEvent(MuseCallEvent.Voice(event))
        }
    }
    private val source = object : VoicePcmSource {
        override suspend fun nextFrame(): ByteArray? {
            while (true) {
                val (epoch, data) = pcm.receiveCatching().getOrNull() ?: return null
                if (!inputAllowed || epoch != inputEpoch.get()) continue
                lastFrameEpoch = epoch
                return data
            }
        }
    }
    private val sink = object : VoicePcmSink {
        override val queueCapacityBytes = RealtimeVoiceCall.MAX_PLAYBACK_BYTES
        override val queuedBytes: Int get() = queuedPlaybackBytesProvider()
        override fun writePcm(chunk: VoicePcmChunk): Int {
            setInputActive(false)
            onEvent(MuseCallEvent.Stamped(turnEpoch.get(), MuseCallEvent.Audio(chunk)))
            return queuedBytes
        }
        override fun flushPcm() = 0
    }

    override fun setInputActive(active: Boolean) {
        inputAllowed = active
        inputEpoch.incrementAndGet()
        if (!active) {
            while (pcm.tryReceive().isSuccess) Unit
        }
    }

    override fun currentTurnEpoch(): Long = turnEpoch.get()

    @Synchronized
    override fun start() {
        if (stopped.get() || runJob != null) return
        runJob = scope.launch {
            val reason = try {
                voice.run(source, sink)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                VoiceCallEnd.ERROR
            }
            if (!stopped.get()) onEvent(MuseCallEvent.Ended(reason))
        }
    }

    override fun sendPcm(pcm: ByteArray) {
        val epoch = inputEpoch.get()
        if (!inputAllowed || stopped.get()) return
        this.pcm.trySend(epoch to pcm)
    }

    override fun bargeIn() {
        turnEpoch.incrementAndGet()
        val openResp = voice.interruptSync()
        scope.launch { voice.sendResponseCancel(openResp) }
    }

    override suspend fun stop() {
        val job = synchronized(this) {
            setInputActive(false)
            if (!stopped.compareAndSet(false, true)) return
            voice.requestHangup()
            pcm.close()
            runJob
        }
        try {
            withTimeoutOrNull(1_500L) { job?.join() }
        } finally {
            stopSignal.complete(Unit)
            scope.cancel()
        }
    }
}
