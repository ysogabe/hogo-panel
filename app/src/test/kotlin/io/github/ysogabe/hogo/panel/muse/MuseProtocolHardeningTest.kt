// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45), MIT License.
// Copyright (c) 2026 Atsushi Nakamura. Adapted for hogo-panel.
package io.github.ysogabe.hogo.panel.muse

import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MuseProtocolHardeningTest {
    @Test fun secondDeviceAbortsBeforeHelloAndAfterDisconnect() {
        for (disconnect in listOf(false, true)) {
            val gate = BlePairingGate()
            val ticket = gate.start()
            assertEquals(BlePairingGate.Rx.ACCEPT, gate.receive(ticket, "A"))
            if (disconnect) assertNull(gate.disconnect(ticket, "A"))
            assertEquals(BlePairingGate.Rx.SECOND_DEVICE, gate.receive(ticket, "B"))
            assertFalse(gate.confirm(ticket))
            assertFalse(gate.save(ticket) { fail("Persisted an aborted pairing") })
        }
    }

    @Test fun secondDeviceAbortsConfirmedPairing() {
        val gate = BlePairingGate()
        val ticket = gate.start()
        gate.receive(ticket, "A")
        assertTrue(gate.confirm(ticket))
        assertEquals(BlePairingGate.Rx.SECOND_DEVICE, gate.receive(ticket, "B"))
        assertFalse(gate.save(ticket) { fail("Persisted an aborted pairing") })
    }

    @Test fun confirmedDeviceDisconnectAbortsBeforeSave() {
        val gate = BlePairingGate()
        val ticket = gate.start()
        gate.receive(ticket, "A")
        assertTrue(gate.confirm(ticket))
        assertNull(gate.disconnect(ticket, "B"))
        assertEquals(PairingEnd.DISCONNECTED_AFTER_SDK_TOKEN, gate.disconnect(ticket, "A"))
        assertFalse(gate.save(ticket) { fail("Persisted after disconnect") })
    }

    @Test fun completionAndStopRefuseLateWork() {
        val gate = BlePairingGate()
        val first = gate.start()
        gate.receive(first, "A")
        gate.confirm(first)
        var saves = 0
        assertTrue(gate.save(first) { saves++ })
        assertEquals(BlePairingGate.Rx.REJECT, gate.receive(first, "A"))
        assertEquals(BlePairingGate.Rx.REJECT, gate.receive(first, "B"))
        val pending = gate.start()
        gate.receive(pending, "A")
        gate.confirm(pending)
        gate.stop()
        val next = gate.start()
        gate.receive(next, "A")
        gate.confirm(next)
        assertFalse(gate.save(pending) { saves++ })
        assertEquals(1, saves)
    }

    @Test fun wifiScanUsesOnlyCurrentConnectionLabel() {
        val networks = currentConnectionWifiScan().getJSONArray("networks")
        assertEquals(1, networks.length())
        assertEquals("Use current connection", networks.getJSONObject(0).getString("ssid"))
        assertFalse(networks.getJSONObject(0).getBoolean("secure"))
    }

    @Test fun peerCommandsAreRejectedByNoiseDecryptFrame() {
        val initiator = NoiseXX.Initiator().apply { initialize() }
        val responder = NoiseXX.Responder().apply { initialize() }
        val msg1 = initiator.writeMessage1()
        val msg2 = responder.readMessage1AndWriteMessage2(msg1)
        initiator.readMessage2(msg2)
        val msg3 = initiator.writeMessage3()
        responder.readMessage3(msg3)
        val (iSend, iRecv) = initiator.split()
        val (rSend, rRecv) = responder.split()
        val transport = NoiseTransport(iSend, iRecv)
        val request = JSONObject().put("method", "link.invoke").put("command", "device.guide")
        val frame = ServiceFrame(1, ServiceFrameValue.Request(
            verb = "POST", path = "/api/gadget/control", body = ControlFraming.encodeMessage(request),
        ))
        val inner = NoiseEnvelope.encodeServiceFrame(frame)
        // ServiceResponse(payload = inner) をサーバー側暗号器で暗号化する
        val serviceResp = NoiseProto.bytesField(1, inner)
        val chunk = NoiseFraming.encodeNoiseFrames(serviceResp).single()
        val ciphertext = rSend.encryptWithAd(ByteArray(0), chunk)
        assertNull(inboundResponse(frame))
        assertThrows(NoiseProtocolException::class.java) { transport.decryptFrame(ciphertext) }
        // 1 回目でトランスポートが dead になり、以後の復号も拒否される
        assertThrows(IllegalStateException::class.java) { transport.decryptFrame(ciphertext) }
        assertNotNull(rRecv)
        assertFalse(LinkSession::class.java.declaredMethods.any { it.name == "openControlStream" })
    }

    @Test fun httpBodyLimitCountsBytesEvenWithoutContentLength() {
        val max = MAX_MUSE_HTTP_BYTES.toInt()
        val exact = "é".repeat(max / 2).toResponseBody()
        assertEquals(max / 2, exact.use { it.readMuseBody() }.length)
        val oversized = object : ResponseBody() {
            private val buffer = Buffer().write(ByteArray(max + 1))
            override fun contentLength() = -1L
            override fun contentType(): MediaType? = null
            override fun source(): BufferedSource = buffer
        }
        assertThrows(IOException::class.java) { oversized.use { it.readMuseBody() } }
    }

    @Test fun endpointsAllowOnlyMuseHostsAndSingleVmSubdomain() {
        assertTrue(ServerHosts.apiEndpointAllowed("https://api.muse.ai/fetch_vms"))
        assertTrue(ServerHosts.apiEndpointAllowed("https://hatch-api.meta.ai/fetch_vms"))
        assertTrue(ServerHosts.vmEndpointAllowed("wss://hatch.metaaivm.com/v1/noise"))
        assertTrue(ServerHosts.vmEndpointAllowed("wss://vm-123.hatch.metaaivm.com/"))
        for (url in listOf("https://api.muse.ai.invalid", "https://api.muse.ai@invalid.test",
            "http://api.muse.ai", "https://api.muse.ai:8443",
            "wss://a.b.hatch.metaaivm.com/", "wss://bad_id.hatch.metaaivm.com/",
            "wss://-bad.hatch.metaaivm.com/")) {
            assertFalse(ServerHosts.vmEndpointAllowed(url))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MuseApi.fetchVmsWithStatus("example", "https://invalid.test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LinkSession("invalid.test", "vm", "token")
        }
        assertFalse(MuseApi.httpClient.followRedirects)
        assertFalse(MuseApi.httpClient.followSslRedirects)
    }

    @Test fun executeWithinOriginRestrictsRedirectsAndMethods() {
        MockWebServer().use { server ->
            MockWebServer().use { other ->
                other.start()
                val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
                repeat(5) { i ->
                    server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/step-${i + 1}"))
                }
                server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
                MuseApi.executeWithinOrigin(
                    Request.Builder().url(server.url("/step-0")).get().build(),
                    allowCustomEndpointForTest = true,
                    client = client,
                ).use { assertEquals(200, it.code) }

                // 別オリジンへのリダイレクトは追わない
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/escape").toString()))
                MuseApi.executeWithinOrigin(
                    Request.Builder().url(server.url("/cross")).get().build(),
                    allowCustomEndpointForTest = true,
                    client = client,
                ).use { assertEquals(302, it.code) }
                assertEquals(0, other.requestCount)

                // POST は 302 を追わず 307 は追う
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next"))
                MuseApi.executeWithinOrigin(
                    Request.Builder().url(server.url("/post302")).post("{}".toRequestBody()).build(),
                    allowCustomEndpointForTest = true,
                    client = client,
                ).use { assertEquals(302, it.code) }

                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/done"))
                server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
                MuseApi.executeWithinOrigin(
                    Request.Builder().url(server.url("/post307")).post("{}".toRequestBody()).build(),
                    allowCustomEndpointForTest = true,
                    client = client,
                ).use { assertEquals(200, it.code) }
            }
        }
    }

    @Test fun duplexStreamEnforcesByteLimitAndRedactsResetReason() = runBlocking {
        val stream = DuplexNoiseStream(LinkSession(ServerHosts.DEFAULT_NOISE_HOST, "vm", "token"), 1L)
        stream.onFrame(ServiceFrameValue.Response(200, emptyList(), ByteArray(DuplexNoiseStream.MAX_BUFFERED_BYTES), false))
        stream.onFrame(ServiceFrameValue.BodyChunk(byteArrayOf(1), true))
        assertEquals(DuplexNoiseStream.MAX_BUFFERED_BYTES, stream.readChunk()?.size)
        assertThrows(IOException::class.java) { runBlocking { stream.readChunk() } }

        val resetStream = DuplexNoiseStream(LinkSession(ServerHosts.DEFAULT_NOISE_HOST, "vm", "token"), 2L)
        resetStream.onFrame(ServiceFrameValue.Reset(NoiseResetCode.CANCELLED, "SENSITIVE_SERVER_REASON"))
        val err = assertThrows(IOException::class.java) { runBlocking { resetStream.waitResponse() } }
        assertFalse(err.message.orEmpty().contains("SENSITIVE_SERVER_REASON"))
    }

    @Test fun controlAndNoiseBuffersEnforceLimits() {
        val header = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(256 * 1024 + 1).array()
        assertThrows(IllegalArgumentException::class.java) { ControlFraming.Decoder().feed(header) }
        val assembly = NoiseFraming.Decoder()
        val exact = ByteArray(1024 * 1024)
        assertArrayEquals(exact, NoiseFraming.encodeNoiseFrames(exact).mapNotNull(assembly::decode).single())
        assertThrows(IllegalArgumentException::class.java) {
            NoiseFraming.encodeNoiseFrames(ByteArray(exact.size + 1)).forEach(assembly::decode)
        }
        val concurrent = NoiseFraming.Decoder()
        fun firstChunk(id: Long) = NoiseFraming.encodeNoiseFrame(NoiseTransportFrame(
            chunkId = id, totalChunks = 2, payload = byteArrayOf(1),
        ))
        for (id in 1L..4L) assertNull(concurrent.decode(firstChunk(id)))
        assertThrows(IllegalArgumentException::class.java) { concurrent.decode(firstChunk(5)) }
        requireMuseStreamCapacity(3)
        assertThrows(IllegalArgumentException::class.java) { requireMuseStreamCapacity(4) }
    }

    @Test fun speechStartedDoesNotDiscardTaggedReply() = runBlocking {
        val events = mutableListOf<VoiceCallEvent>()
        val call = RealtimeVoiceCall(
            LinkSession(ServerHosts.DEFAULT_NOISE_HOST, "vm", "token"), "device",
            CallSilenceTimer {}, onEvent = events::add,
        )
        suspend fun receive(json: String) = call.handleNdjsonEvent(JSONObject(json))
        receive("""{"type":"response.created","response":{"id":"first"}}""")
        receive("""{"type":"response.audio.delta","delta":"AAM="}""")
        receive("""{"type":"input_audio_buffer.speech_started","item_id":"caller"}""")
        receive("""{"type":"response.done"}""")
        assertEquals("first", call.queuedPcm().single().responseId)
        assertArrayEquals(byteArrayOf(0, 3), call.queuedPcm().single().pcm)
        assertEquals(VoiceCallEvent.ResponseDone("first"), events.filterIsInstance<VoiceCallEvent.ResponseDone>().single())
    }

    @Test fun secretsAreRedactedAndCredentialsValidated() {
        val token = "SECRET_TOKEN"
        val caption = "PRIVATE_CAPTION"
        val ssid = "PRIVATE_SSID"
        val password = "PRIVATE_PASSWORD"
        val vm = "PRIVATE_VM"
        val input = listOf(token, caption, ssid, password, vm).joinToString(" ")
        val captured = mutableListOf<String>()
        val previous = MuseLog.sink
        MuseLog.sink = { _, msg -> captured.add(msg) }
        try {
            val exception = assertThrows(IllegalArgumentException::class.java) { parseMuseJson(input) }
            assertNull(exception.cause)
            assertEquals(listOf("Invalid Muse JSON (${input.length} characters)"), captured)
            val outputs = captured + listOf(
                exception.message.orEmpty(),
                MuseVmEntry("wss://hatch.metaaivm.com", token, vm, vm, false).toString(),
                TokenRefreshAnswer(token, token, 200).toString(),
                BleProvisionCredentials(token, token, "", "", "", vm).toString(),
                SavedPairing(token, token, "device", "", "", ServerHosts.DEFAULT_NOISE_HOST, 0L, "", "gadget-abcdef", vm, "id").toString(),
                ServiceFrameValue.Request("POST", "/p", listOf(NoiseHeader("Authorization", token)), caption.toByteArray()).toString(),
                ServiceFrameValue.Reset(NoiseResetCode.CANCELLED, caption).toString(),
                VoiceCallEvent.TranscriptDelta(vm, caption).toString(),
                VoiceCallEvent.TranscriptDone(vm, caption).toString(),
                VoiceCallEvent.ResponseDone(vm).toString(),
                NoiseHeader("Authorization", token).toString(),
            )
            for (secret in listOf(token, caption, ssid, password, vm)) {
                assertTrue(outputs.none { secret in it })
            }
        } finally {
            MuseLog.sink = previous
        }
        assertFalse(validCredential("token\ncontinued"))
        assertFalse(validCredential("a".repeat(8193)))
        assertFalse(validVmId("a".repeat(65)))
        assertEquals("🙂".repeat(40), sanitizeVmName("\u0000" + "🙂".repeat(41)))
    }
}
