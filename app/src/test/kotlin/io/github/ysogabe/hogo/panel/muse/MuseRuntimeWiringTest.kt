package io.github.ysogabe.hogo.panel.muse

import io.github.ysogabe.hogo.panel.*
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MuseRuntimeWiringTest {
    @get:Rule val temp = TemporaryFolder()

    private class Prefs : PanelPrefs {
        override var voiceRoute = VoiceRoute.OFF
        override var btNameBackup: String? = null
        override var crashCount = 0
        override var autoDisabledAfterCrash = false
        override var sdkTokenError: String? = null
    }

    private class Clock : MuseCallClock, AutoCloseable {
        private val timer = Executors.newSingleThreadScheduledExecutor()
        override fun nowMs() = System.nanoTime() / 1_000_000
        override fun schedule(delayMs: Long, task: Runnable): Cancelable {
            val future = timer.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            return Cancelable { future.cancel(false) }
        }
        override fun postMain(task: Runnable) = task.run()
        override fun close() { timer.shutdownNow() }
    }

    private class Audio : MuseCallAudio {
        val frame = CompletableFuture<(ByteArray) -> Unit>()
        val played = CompletableFuture<() -> Unit>()
        val closes = AtomicInteger()
        override fun openMic(onFrame: (ByteArray) -> Unit) { frame.complete(onFrame) }
        override fun closeMicNow() { closes.incrementAndGet() }
        override fun playPcm(chunk: VoicePcmChunk, onPlayed: () -> Unit) { played.complete(onPlayed) }
        override fun stopPlaybackAndFlush() = Unit
        override fun playChime(onComplete: () -> Unit) = onComplete()
    }

    private inner class Fixture(clock: Clock) {
        val prefs = Prefs()
        val cipher = FakeMuseCipher()
        val dir = temp.newFolder()
        val store = MuseStore(dir, cipher)
        val refresh = CompletableFuture<Unit>()
        val vm = MuseVmEntry("", "fake-vm-token", "Example VM", "example", true)
        val keeper = MuseTokenKeeper(store, object : MuseRefreshApi {
            override fun refresh(accessToken: String, refreshToken: String, sdkToken: String, apiRoot: String): TokenRefreshAnswer {
                refresh.complete(Unit)
                return TokenRefreshAnswer("new-access", "new-refresh", 200)
            }
        }, routeProvider = { prefs.voiceRoute })
        val audio = Audio()
        var fetchStatus = 200
        val runtime = MuseRuntimeController(prefs, store, BtNameGuard(prefs, { null }, { false }), keeper,
            { state -> MuseCall(object : MuseCallBackend {
                override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit): MuseCallSession =
                    error("Call should not reach transport")
            }, audio, clock, state, Dispatchers.Unconfined) },
            RuntimePairingFactory { _, _, _ -> error("Pairing should not start") },
            { _, _ -> (if (fetchStatus == 200) listOf(vm) else emptyList()) to fetchStatus }, clock)

        init {
            dir.resolve("sdk_token.in").writeText(stage3SdkToken)
            store.importPendingSdkToken {}
            store.saveNewPairing(stage3Pairing(System.currentTimeMillis()), vm.vmName)
        }
    }

    @Test fun offRouteNeverInstantiatesMuseRuntime() = Clock().use { clock ->
        val prefs = Prefs()
        var calls = 0
        var fixture: Fixture? = null
        val holder = MuseSettingsBridgeHolder
        try {
            holder.current = NoOpMuseSettingsBridge
            holder.activator = { (++calls).let { Fixture(clock).also { fixture = it }.runtime } }
            if (MuseCrashGuard.onAppStart(prefs)) holder.activate()
            assertSame(NoOpMuseSettingsBridge, holder.current)
            assertEquals(0, calls)
            prefs.voiceRoute = VoiceRoute.MUSE
            val runtime = holder.activate()
            val f = checkNotNull(fixture)
            f.prefs.voiceRoute = VoiceRoute.MUSE
            f.store.confirmPartner()
            runtime.onRouteChanged(VoiceRoute.MUSE)
            f.runtime.onMicTapped(true) { fail() }
            f.prefs.voiceRoute = VoiceRoute.OFF
            runtime.onRouteChanged(VoiceRoute.OFF)
            assertEquals(1, calls)
            assertEquals(1, f.audio.closes.get())
            assertFalse(f.runtime.micVisible)
            assertNotNull(f.store.loadRecord())
            assertNotNull(f.store.loadSdkToken())
        } finally {
            fixture?.runtime?.shutdown()
            holder.activator = null
            holder.current = NoOpMuseSettingsBridge
        }
    }

    @Test fun runtimeControllerUnpairAndConfirmFlow() = Clock().use { clock ->
        val f = Fixture(clock)
        try {
            f.prefs.voiceRoute = VoiceRoute.MUSE
            f.runtime.confirmPartner()
            f.refresh.get(3, TimeUnit.SECONDS)
            assertTrue(f.runtime.micVisible)
            for ((status, expected) in listOf(200 to "接続できました。", 503 to "接続できませんでした。",
                401 to "認証が無効です。再ペアリングしてください。")) {
                f.fetchStatus = status
                val result = CompletableFuture<String>()
                f.runtime.testConnection { _, message -> result.complete(message) }
                assertEquals(expected, result.get(3, TimeUnit.SECONDS))
            }
            f.store.saveNewPairing(stage3Pairing())
            f.runtime.rejectPartner()
            assertNull(f.store.loadRecord())
            f.runtime.unpair()
            assertTrue(f.cipher.deleted)
            assertFalse(f.runtime.micVisible)
            assertFalse(f.dir.resolve("sdk_token.bin").exists())
            assertFalse(f.dir.resolve("pairing.bin").exists())
        } finally {
            f.runtime.shutdown()
        }
    }

    @Test fun routeChangeFromSettingsDoesNotStartKeeperAndDisconnectionMapsReissue() = Clock().use { clock ->
        val f = Fixture(clock)
        var pairingClosed: ((PairingEnd) -> Unit)? = null
        val runtime = MuseRuntimeController(
            f.prefs, f.store, BtNameGuard(f.prefs, { null }, { false }), f.keeper,
            { state -> MuseCall(object : MuseCallBackend {
                override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit): MuseCallSession =
                    error("Unused")
            }, f.audio, clock, state, Dispatchers.Unconfined) },
            RuntimePairingFactory { _, closed, _ ->
                pairingClosed = closed
                object : RuntimePairing {
                    override fun start() = GadgetIdentity("02:00:00:00:00:01")
                    override fun stop() = Unit
                }
            },
            { _, _ -> listOf(f.vm) to 200 }, clock,
        )
        try {
            f.prefs.voiceRoute = VoiceRoute.MUSE
            f.store.saveNewPairing(stage3Pairing(0L), f.vm.vmName)
            f.store.confirmPartner()
            runtime.onRouteChanged(VoiceRoute.MUSE)
            Thread.sleep(150)
            assertFalse("onRouteChanged must not start periodic keeper while panel is paused", f.refresh.isDone)
            runtime.onPanelResume()
            f.refresh.get(3, TimeUnit.SECONDS)

            f.store.rejectPartner()
            assertTrue(runtime.startPairing())
            checkNotNull(pairingClosed).invoke(PairingEnd.DISCONNECTED_AFTER_SDK_TOKEN)
            val msg = runtime.snapshot().statusMessage.orEmpty()
            assertTrue("Expected reissue guidance, got: $msg", msg.contains("再発行"))
        } finally {
            runtime.shutdown()
        }
    }

    @Test fun asyncBtNameRestoreRetriesUntilReadbackMatches() = Clock().use { clock ->
        val f = Fixture(clock)
        var currentName = "OriginalSpeaker"
        var pendingName: String? = null
        var readsAfterWrite = 0
        val guard = BtNameGuard(
            f.prefs,
            readName = {
                if (pendingName != null && ++readsAfterWrite >= 2) {
                    currentName = pendingName!!
                    pendingName = null
                }
                currentName
            },
            writeName = { target ->
                pendingName = target
                readsAfterWrite = 0
                true
            },
        )
        assertTrue(guard.prepareForPairing("MuseGadgetTEST"))
        assertEquals("OriginalSpeaker", f.prefs.btNameBackup)
        val runtime = MuseRuntimeController(
            f.prefs, f.store, guard, f.keeper,
            { state -> MuseCall(object : MuseCallBackend {
                override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit): MuseCallSession =
                    error("Unused")
            }, f.audio, clock, state, Dispatchers.Unconfined) },
            RuntimePairingFactory { _, _, _ -> error("Unused") },
            { _, _ -> listOf(f.vm) to 200 }, clock,
        )
        try {
            runtime.stopPairing()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (f.prefs.btNameBackup != null && System.nanoTime() < deadline) {
                Thread.sleep(25)
            }
            assertNull("Expected async BT name restore to clear backup", f.prefs.btNameBackup)
            assertEquals("OriginalSpeaker", currentName)
        } finally {
            runtime.shutdown()
        }
    }

    @Test fun queuedMainDispatcherGuardsHeldOrderAndBargeInEpoch(): Unit = Clock().use { _ ->
        val queue = java.util.ArrayDeque<Runnable>()
        val settled = mutableListOf<Runnable>()
        val settlingClock = object : MuseCallClock {
            var now = 0L
            override fun nowMs() = now
            override fun schedule(delayMs: Long, task: Runnable): Cancelable {
                if (delayMs == MuseCall.CHIME_SETTLE_MS) settled.add(task)
                return Cancelable {}
            }
            override fun postMain(task: Runnable) { queue.addLast(task) }
        }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
        val sent = mutableListOf<ByteArray>()
        var epoch = 0L
        val session = object : MuseCallSession {
            var active = false
            override fun start() = Unit
            override fun sendPcm(pcm: ByteArray) { if (active) sent.add(pcm) }
            override fun bargeIn() { epoch++ }
            override fun setInputActive(active: Boolean) { this.active = active }
            override fun currentTurnEpoch(): Long = epoch
            override suspend fun stop() { active = false }
        }
        val audio = object : MuseCallAudio {
            var onFrame: ((ByteArray) -> Unit)? = null
            override fun openMic(onFrame: (ByteArray) -> Unit) { this.onFrame = onFrame }
            override fun closeMicNow() = Unit
            override fun playPcm(chunk: VoicePcmChunk, onPlayed: () -> Unit) = Unit
            override fun stopPlaybackAndFlush() = Unit
            override fun playChime(onComplete: () -> Unit) = onComplete()
        }
        val states = mutableListOf<VoiceOverlayState>()
        val call = MuseCall(object : MuseCallBackend {
            override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit) = session
        }, audio, settlingClock, states::add, Dispatchers.Unconfined)
        call.start(); drain()
        val sid = states.last().noticeToken
        call.onNoticeDrawn(sid); drain()
        settled.forEach { it.run() }; drain()
        settlingClock.now = 250L
        assertTrue(session.active)
        // Reply starts -> synchronously disables input.
        call.onEvent(sid, MuseCallEvent.Stamped(0L, MuseCallEvent.Audio(VoicePcmChunk("r1", byteArrayOf(1)))))
        drain()
        assertFalse(session.active)
        checkNotNull(audio.onFrame).invoke(byteArrayOf(9))
        assertTrue(sent.isEmpty())
        // Stale event stamped with epoch 0 still in main queue after bargeIn must be discarded.
        call.onOverlayTapped()
        call.onEvent(sid, MuseCallEvent.Stamped(0L, MuseCallEvent.Voice(VoiceCallEvent.TranscriptDone(null, "stale-reply"))))
        drain()
        assertEquals(1L, epoch)
        assertEquals(VoicePhase.LISTENING, states.last().phase)
        assertFalse(states.last().replyText.contains("stale-reply"))
        assertTrue(session.active)
        call.stopImmediately(); drain()
        assertFalse(session.active)
    }

    @Test fun realtimeVoiceCallReleasesHeldAudioBeforeDoneAndDropsPostDoneAudio(): Unit = kotlinx.coroutines.runBlocking {
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val link = LinkSession("hatch.metaaivm.com", "example", "fake-vm-token",
                testWsUrl = "ws://127.0.0.1:${server.port}/noise", testClient = OkHttpClient())
            val emitted = mutableListOf<String>()
            val voice = RealtimeVoiceCall(
                link, "hatch-link:02:00:00:00:00:01", CallSilenceTimer {},
                directAudioDelivery = true, manageSilence = false,
            ) { ev ->
                if (ev is VoiceCallEvent.ResponseDone) emitted.add("done:${ev.responseId}")
                if (ev is VoiceCallEvent.TranscriptDone) emitted.add("text:${ev.responseId}")
            }
            val sinkField = RealtimeVoiceCall::class.java.getDeclaredField("sinkRef").apply { isAccessible = true }
            sinkField.set(voice, object : VoicePcmSink {
                override val queueCapacityBytes = RealtimeVoiceCall.MAX_PLAYBACK_BYTES
                override val queuedBytes = 0
                override fun writePcm(chunk: VoicePcmChunk): Int {
                    emitted.add("audio:${chunk.responseId}:${chunk.pcm[0]}")
                    return 0
                }
                override fun flushPcm() = 0
            })
            val pcmA = Base64.getEncoder().encodeToString(byteArrayOf(1, 0, 2, 0))
            val pcmB = Base64.getEncoder().encodeToString(byteArrayOf(9, 0, 8, 0))
            voice.handleNdjsonEvent(JSONObject("""{"type":"input_audio_buffer.speech_started","item_id":"item1"}"""))
            voice.handleNdjsonEvent(JSONObject("""{"type":"response.created","response":{"id":"r1"}}"""))
            voice.handleNdjsonEvent(JSONObject("""{"type":"continuous_audio_video.delta","response_id":"r1","audio_delta":{"audio_frames":"$pcmA"}}"""))
            voice.handleNdjsonEvent(JSONObject("""{"type":"response.output_audio_transcript.done","response_id":"r1","transcript":"ok"}"""))
            voice.handleNdjsonEvent(JSONObject("""{"type":"response.done","response":{"id":"r1"}}"""))
            voice.handleNdjsonEvent(JSONObject("""{"type":"continuous_audio_video.delta","response_id":"r1","audio_delta":{"audio_frames":"$pcmB"}}"""))
            assertTrue("Expected nothing emitted while holding, got $emitted", emitted.isEmpty())
            voice.handleNdjsonEvent(JSONObject("""{"type":"hatch.voice.turn_started","item_id":"item1","submission_message_id":"msg1"}"""))
            assertEquals(listOf("audio:r1:1", "text:r1", "done:r1"), emitted)
        }
    }

    @Test fun endToEndMockWebServerNoiseVoiceCallOneTurn(): Unit = Clock().use { clock ->
        MockWebServer().use { server ->
            val peer = VoicePeer()
            server.enqueue(MockResponse().withWebSocketUpgrade(peer))
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val f = Fixture(clock)
            val audio = Audio()
            val client = OkHttpClient()
            f.prefs.voiceRoute = VoiceRoute.MUSE
            f.store.confirmPartner()
            val backend = MuseLiveBackend(f.store, f.keeper, { 0 },
                { host, vm, token, owns ->
                    LinkSession(host, vm, token, ownerGuard = owns,
                        testWsUrl = "ws://127.0.0.1:${server.port}/noise", testClient = client)
                }, { _, _ -> listOf(f.vm) to 200 })
            val responseDone = CompletableFuture<Boolean>()
            val observed = object : MuseCallBackend {
                override suspend fun prepareAndOpen(sessionId: Long, onEvent: (MuseCallEvent) -> Unit) =
                    backend.prepareAndOpen(sessionId) { event ->
                        onEvent(event)
                        val inner = if (event is MuseCallEvent.Stamped) event.inner else event
                        if (inner is MuseCallEvent.Voice && inner.event is VoiceCallEvent.ResponseDone) {
                            responseDone.complete(audio.played.isDone)
                        }
                    }
            }
            val notice = CompletableFuture<Long>()
            val turn = CompletableFuture<VoiceOverlayState>()
            val idle = CompletableFuture<Unit>()
            val call = MuseCall(observed, audio, clock, { state ->
                if (state.phase == VoicePhase.NOTICE_WAIT) notice.complete(state.noticeToken)
                if (state.phase == VoicePhase.LISTENING && state.replyText.isNotEmpty()) turn.complete(state)
                if (state.phase == VoicePhase.IDLE) idle.complete(Unit)
            })
            try {
                call.start()
                assertFalse(audio.frame.isDone)
                call.onNoticeDrawn(notice.get(2, TimeUnit.SECONDS))
                val send = audio.frame.get(5, TimeUnit.SECONDS)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (!audio.played.isDone && System.nanoTime() < deadline) {
                    send(ByteArray(1920) { 8 })
                    Thread.sleep(40)
                }
                assertTrue(responseDone.get(2, TimeUnit.SECONDS))
                assertFalse(turn.isDone)
                audio.played.get(1, TimeUnit.SECONDS).invoke()
                val state = turn.get(2, TimeUnit.SECONDS)
                assertEquals("Hello", state.userText)
                assertEquals("Welcome", state.replyText)
                call.stopImmediately()
                idle.get(2, TimeUnit.SECONDS)
                peer.ended.get(2, TimeUnit.SECONDS)
            } finally {
                call.stopImmediately()
                f.runtime.shutdown()
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    private class VoicePeer : WebSocketListener() {
        private val handshake = NoiseXX.Responder().apply { initialize() }
        private val decoder = NoiseFraming.Decoder()
        private var step = 0
        private lateinit var sendCipher: NoiseXX.CipherState
        private lateinit var receiveCipher: NoiseXX.CipherState
        private var replied = false
        val ended = CompletableFuture<Unit>()

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            ended.completeExceptionally(t)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            try {
                receive(webSocket, bytes.toByteArray())
            } catch (failure: Exception) {
                ended.completeExceptionally(failure)
                webSocket.cancel()
            }
        }

        private fun receive(socket: WebSocket, bytes: ByteArray) {
            when (step) {
                0 -> {
                    socket.send(handshake.readMessage1AndWriteMessage2(bytes).toByteString())
                    step++
                    return
                }
                1 -> {
                    handshake.readMessage3(bytes)
                    val (send, receive) = handshake.split()
                    sendCipher = send
                    receiveCipher = receive
                    step++
                    return
                }
            }
            val envelope = decoder.decode(receiveCipher.decryptWithAd(ByteArray(0), bytes)) ?: return
            val frame = delimited(envelope, 2) ?: return
            val (_, _, idOffset) = NoiseProto.readKey(frame, 0)
            val (id, _) = NoiseProto.readVarint(frame, idOffset)
            val request = delimited(frame, 2)
            if (request != null) {
                val path = delimited(request, 2)?.decodeToString().orEmpty()
                if (path.startsWith("/voice/realtime?")) {
                    response(socket, id, "", false)
                } else if (path == "/voice/end-call") {
                    response(socket, id, """{"ok":true,"result":{"ok":true}}""", true)
                    ended.complete(Unit)
                }
            }
            val data = delimited(frame, 4)?.let { delimited(it, 1) } ?: return
            val payload = JSONObject(data.decodeToString())
            when (payload.getString("type")) {
                "hatch.voice.call.start" -> ndjson(socket, id, JSONObject()
                    .put("type", "hatch.voice.session")
                    .put("call_id", payload.getString("call_id"))
                    .put("session_id", "test-session").toString())
                "input_audio_buffer.append" -> if (!replied) {
                    replied = true
                    val pcm = Base64.getEncoder().encodeToString(ByteArray(1920) { 8 })
                    ndjson(socket, id,
                        """{"type":"conversation.item.input_audio_transcription.completed","transcript":"Hello"}""",
                        """{"type":"response.created","response":{"id":"one"}}""",
                        """{"type":"response.output_audio_transcript.delta","response_id":"one","delta":"Wel"}""",
                        """{"type":"response.output_audio_transcript.done","response_id":"one","transcript":"Welcome"}""",
                        """{"type":"continuous_audio_video.delta","response_id":"one","audio_delta":{"audio_frames":"$pcm"}}""",
                        """{"type":"response.done","response":{"id":"one"}}""",
                    )
                }
            }
        }

        private fun response(socket: WebSocket, stream: Long, body: String, end: Boolean) {
            val message = NoiseProto.int32Field(1, 200) + NoiseProto.bytesField(3, body.toByteArray()) +
                NoiseProto.boolField(4, end)
            send(socket, stream, 3, message)
        }

        private fun ndjson(socket: WebSocket, stream: Long, vararg lines: String) {
            val data = lines.joinToString("\n", postfix = "\n").toByteArray()
            send(socket, stream, 4, NoiseProto.bytesField(1, data))
        }

        private fun send(socket: WebSocket, stream: Long, field: Int, message: ByteArray) {
            val frame = NoiseProto.int64Field(1, stream) + NoiseProto.delimitedField(field, message)
            for (packet in NoiseFraming.encodeNoiseFrames(NoiseProto.bytesField(1, frame))) {
                socket.send(sendCipher.encryptWithAd(ByteArray(0), packet).toByteString())
            }
        }

        private fun delimited(bytes: ByteArray, number: Int): ByteArray? {
            var offset = 0
            while (offset < bytes.size) {
                val (field, wire, start) = NoiseProto.readKey(bytes, offset)
                if (field == number && wire == NoiseProto.WIRE_DELIMITED) {
                    return NoiseProto.readDelimited(bytes, start).first
                }
                offset = NoiseProto.skipField(bytes, start, wire)
            }
            return null
        }
    }
}
