// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45), MIT License.
// Copyright (c) 2026 Atsushi Nakamura. Adapted for hogo-panel.
package io.github.ysogabe.hogo.panel.muse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun JSONObject.optStringSafe(key: String): String =
    if (isNull(key)) "" else optString(key, "")

data class MuseVmEntry(
    val vmUrl: String,
    val vmAuthToken: String,
    val vmName: String,
    val vmId: String,
    val isDefault: Boolean,
) {
    override fun toString() = "MuseVmEntry([redacted])"
}

data class WakeVmAnswer(
    val status: Int?,
    val retryAfterSeconds: Double? = null,
)

data class TokenRefreshAnswer(
    val accessToken: String?,
    val refreshToken: String?,
    val status: Int?,
) {
    override fun toString() = "TokenRefreshAnswer([redacted])"
}

object MuseApi {
    const val APP_VERSION = "0.1.0"
    const val FETCH_PATH = "/fetch_vms"
    const val REFRESH_PATH = "/device_token/refresh"
    const val WAKE_PATH = "/vm/wake"
    const val MAX_REDIRECTS = 5
    const val NO_ANSWER = 0
    private const val RETRY_AFTER_MAX_S = 86400.0
    private val VM_LABEL_RE = Regex("^[A-Za-z0-9-]+$")
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    internal val httpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun userAgent(): String = "musegadget/$APP_VERSION (Amazon Echo Show 5 2nd Gen; Android 11 armv7l)"

    fun vmSessionId(vm: MuseVmEntry): String {
        if (vm.vmId.isNotEmpty()) return vm.vmId
        val idx = vm.vmUrl.indexOf("://")
        if (idx < 0) return ""
        val hostPart = vm.vmUrl.substring(idx + 3)
        val dot = hostPart.indexOf('.')
        if (dot <= 0) return ""
        val label = hostPart.substring(0, dot)
        return if (validVmId(label) && VM_LABEL_RE.matches(label)) label else ""
    }

    fun selectVm(vms: List<MuseVmEntry>, preferredVmId: String? = null): MuseVmEntry? {
        if (!preferredVmId.isNullOrEmpty()) {
            for (vm in vms) {
                if (vmSessionId(vm) == preferredVmId) return vm
            }
        }
        return vms.firstOrNull { it.isDefault } ?: vms.firstOrNull()
    }

    fun sameOrigin(urlA: String, urlB: String): Boolean {
        return try {
            val a = URI(urlA)
            val b = URI(urlB)
            if (a.userInfo != null || b.userInfo != null) return false
            val schemeA = a.scheme?.lowercase() ?: return false
            val schemeB = b.scheme?.lowercase() ?: return false
            val hostA = a.host?.lowercase() ?: return false
            val hostB = b.host?.lowercase() ?: return false
            val portA = if (a.port != -1) a.port else defaultPort(schemeA)
            val portB = if (b.port != -1) b.port else defaultPort(schemeB)
            schemeA == schemeB && hostA == hostB && portA == portB && portA != -1
        } catch (_: Exception) {
            false
        }
    }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "http", "ws" -> 80
        "https", "wss" -> 443
        else -> -1
    }

    internal fun executeWithinOrigin(
        initialRequest: Request,
        allowCustomEndpointForTest: Boolean = false,
        client: OkHttpClient = httpClient,
    ): Response {
        if (!allowCustomEndpointForTest) {
            require(ServerHosts.apiEndpointAllowed(initialRequest.url.toString())) { "Invalid Muse API endpoint" }
        }
        var req = initialRequest
        var redirects = 0
        while (true) {
            val resp = client.newCall(req).execute()
            val code = resp.code
            if (code !in intArrayOf(301, 302, 303, 307, 308)) {
                return resp
            }
            val location = resp.header("Location")
            if (location.isNullOrEmpty() || redirects >= MAX_REDIRECTS) {
                return resp
            }
            val resolved = req.url.resolve(location)?.toString() ?: return resp
            if (!sameOrigin(req.url.toString(), resolved)) {
                return resp
            }
            if (req.method != "GET" && code !in intArrayOf(307, 308)) {
                return resp
            }
            resp.close()
            req = req.newBuilder().url(resolved).build()
            redirects += 1
        }
    }

    fun fetchVmsWithStatus(accessToken: String, apiRoot: String = ServerHosts.DEFAULT_API_BASE): Pair<List<MuseVmEntry>, Int?> {
        require(ServerHosts.apiAllowed(apiRoot.trimEnd('/'))) { "Invalid Muse API endpoint" }
        require(validCredential(accessToken)) { "Invalid Muse credentials" }
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + FETCH_PATH)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", userAgent())
            .build()
        val resp = try {
            executeWithinOrigin(req)
        } catch (_: IOException) {
            return emptyList<MuseVmEntry>() to null
        }
        resp.use { r ->
            if (!r.isSuccessful) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val text = try {
                r.body.readMuseBody()
            } catch (_: Exception) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val data = try {
                parseMuseJson(text)
            } catch (_: Exception) {
                return emptyList<MuseVmEntry>() to null
            }
            if (data.optStringSafe("error_title").isNotEmpty() || data.optStringSafe("backend_error_code").isNotEmpty()) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val arr = data.optJSONArray("vm_list") ?: return emptyList<MuseVmEntry>() to r.code
            val list = mutableListOf<MuseVmEntry>()
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val url = entry.optStringSafe("vm_ws_url").ifEmpty { entry.optStringSafe("vm_url") }
                val token = entry.optStringSafe("vm_auth_token")
                val vmId = entry.optStringSafe("vm_id")
                if (ServerHosts.vmEndpointAllowed(url) && validCredential(token) &&
                    validVmId(vmId, optional = true)) {
                    list.add(
                        MuseVmEntry(
                            vmUrl = url,
                            vmAuthToken = token,
                            vmName = sanitizeVmName(entry.optStringSafe("vm_name")),
                            vmId = vmId,
                            isDefault = entry.optBoolean("default", false),
                        )
                    )
                }
            }
            return list to r.code
        }
    }

    fun parseRetryAfterSeconds(value: String?, dateHeader: String? = null, nowEpochSec: Double = System.currentTimeMillis() / 1000.0): Double? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.all { it in '0'..'9' }) {
            val digits = trimmed.trimStart('0').ifEmpty { "0" }
            return if (digits.length > 6) RETRY_AFTER_MAX_S else minOf(digits.toDouble(), RETRY_AFTER_MAX_S)
        }
        val targetSec = parseHttpDateSeconds(trimmed) ?: return null
        val baseSec = dateHeader?.let { parseHttpDateSeconds(it) }
            ?: nowEpochSec.takeIf { it >= 1704067200.0 }
            ?: return null
        return minOf(maxOf(targetSec - baseSec, 0.0), RETRY_AFTER_MAX_S)
    }

    private fun parseHttpDateSeconds(text: String): Double? = try {
        ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond().toDouble()
    } catch (_: Exception) {
        null
    }

    fun wakeVm(accessToken: String, vmId: String, apiRoot: String = ServerHosts.DEFAULT_API_BASE): WakeVmAnswer {
        require(validVmId(vmId) && validCredential(accessToken)) { "Invalid Muse credentials" }
        val body = JSONObject().put("vm_id", vmId).toString().toRequestBody(JSON_MEDIA)
        require(ServerHosts.apiAllowed(apiRoot.trimEnd('/'))) { "Invalid Muse API endpoint" }
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + WAKE_PATH)
            .post(body)
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", userAgent())
            .build()
        val resp = try {
            executeWithinOrigin(req)
        } catch (_: IOException) {
            return WakeVmAnswer(null)
        }
        resp.use { r ->
            val retry = if (r.code == 429 || r.code == 503) {
                parseRetryAfterSeconds(r.header("Retry-After"), r.header("Date"))
            } else {
                null
            }
            return WakeVmAnswer(r.code, retry)
        }
    }

    fun mayHaveRotated(status: Int?): Boolean {
        if (status == null || status in 300..499 || status == 503) return false
        return status == NO_ANSWER || status >= 500
    }

    fun refreshDeviceToken(
        refreshToken: String,
        deviceId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
        sdkToken: String? = null,
    ): TokenRefreshAnswer {
        require(validCredential(refreshToken)) { "Invalid Muse credentials" }
        val rawRefresh = refreshToken.substringAfterLast(':')
        val json = JSONObject().put("device_id", deviceId).apply {
            if (!sdkToken.isNullOrBlank()) put("sdk_token", sdkToken)
        }
        require(ServerHosts.apiAllowed(apiRoot.trimEnd('/'))) { "Invalid Muse API endpoint" }
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + REFRESH_PATH)
            .post(json.toString().toRequestBody(JSON_MEDIA))
            .header("Authorization", "Bearer hatch_refresh:$rawRefresh")
            .header("User-Agent", userAgent())
            .build()

        val resp = try {
            executeWithinOrigin(req)
        } catch (_: IOException) {
            // Note: OkHttp throws IOException on both connect and read timeouts; treat conservatively
            return TokenRefreshAnswer(null, null, null)
        }
        resp.use { r ->
            if (!r.isSuccessful) {
                return TokenRefreshAnswer(null, null, r.code)
            }
            val payload = try {
                val root = parseMuseJson(r.body.readMuseBody())
                root.optJSONObject("payload") ?: root
            } catch (_: Exception) {
                return TokenRefreshAnswer(null, null, NO_ANSWER)
            }
            val newAccess = payload.optString("access_token", "")
            val newRefresh = payload.optString("refresh_token", "")
            return if (validCredential(newAccess) && validCredential(newRefresh)) {
                TokenRefreshAnswer(newAccess, newRefresh, 200)
            } else {
                TokenRefreshAnswer(null, null, NO_ANSWER)
            }
        }
    }
}

enum class LinkOutcome {
    CLOSED,
    AUTH_REJECTED,
    FORBIDDEN,
    UNREACHABLE,
    UNPAIRED,
    STOPPED,
}

object ControlFraming {
    const val MAX_INBOUND_MESSAGE = 256 * 1024

    fun encodeMessage(obj: JSONObject): ByteArray {
        val raw = obj.toString().toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(4 + raw.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(raw.size)
        out.put(raw)
        return out.array()
    }

    class Decoder {
        private val buf = ByteArrayOutputStream()

        fun feed(chunk: ByteArray): List<JSONObject> {
            buf.write(chunk)
            val all = buf.toByteArray()
            var offset = 0
            val result = mutableListOf<JSONObject>()
            while (all.size - offset >= 4) {
                val len = ByteBuffer.wrap(all, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (len < 0 || len > MAX_INBOUND_MESSAGE) {
                    buf.reset()
                    throw IllegalArgumentException("Control message too large: $len")
                }
                if (all.size - offset < 4 + len) break
                offset += 4
                if (len > 0) {
                    val slice = String(all, offset, len, Charsets.UTF_8)
                    offset += len
                    try {
                        result.add(parseMuseJson(slice))
                    } catch (_: Exception) {
                    }
                }
            }
            buf.reset()
            if (offset < all.size) {
                buf.write(all, offset, all.size - offset)
            }
            return result
        }
    }
}

class DuplexNoiseStream(
    private val session: LinkSession,
    val streamId: Long,
    private val service: NoiseServiceType = NoiseServiceType.DAEMON,
) {
    private val chunks = Channel<ByteArray>(capacity = 16)
    private val bufferedBytes = AtomicInteger(0)
    private val responseReady = CompletableDeferred<Int>()
    private val closed = AtomicBoolean(false)
    private val inputClosed = AtomicBoolean(false)
    var responseHeaders: List<NoiseHeader> = emptyList()
        private set

    private fun enqueueChunk(data: ByteArray) {
        if (data.isEmpty()) return
        val newTotal = bufferedBytes.addAndGet(data.size)
        if (newTotal > MAX_BUFFERED_BYTES) {
            bufferedBytes.addAndGet(-data.size)
            val err = IOException("Response stream buffer full")
            responseReady.completeExceptionally(err)
            chunks.close(err)
            return
        }
        val res = chunks.trySend(data)
        if (res.isFailure) {
            bufferedBytes.addAndGet(-data.size)
            val err = IOException("Response stream buffer full")
            responseReady.completeExceptionally(err)
            chunks.close(err)
        }
    }

    internal fun onFrame(value: ServiceFrameValue) {
        if (closed.get()) return
        when (value) {
            is ServiceFrameValue.Response -> {
                responseHeaders = value.headers
                responseReady.complete(value.status)
                if (value.body.isNotEmpty()) enqueueChunk(value.body)
                if (value.endBody) chunks.close()
            }
            is ServiceFrameValue.BodyChunk -> {
                if (value.data.isNotEmpty()) enqueueChunk(value.data)
                if (value.endBody) chunks.close()
            }
            is ServiceFrameValue.Reset -> {
                val err = IOException("Stream reset: ${value.code}")
                responseReady.completeExceptionally(err)
                chunks.close(err)
            }
            is ServiceFrameValue.Request -> Unit
        }
    }

    companion object {
        const val MAX_BUFFERED_BYTES = 1024 * 1024
    }

    internal fun fail(err: Throwable) {
        responseReady.completeExceptionally(err)
        chunks.close(err)
    }

    suspend fun waitResponse(): Int {
        val status = responseReady.await()
        if (status !in 200..299) {
            throw IOException("Request refused: HTTP $status")
        }
        return status
    }

    suspend fun readChunk(): ByteArray? {
        val result = chunks.receiveCatching()
        if (result.isClosed) {
            result.exceptionOrNull()?.let { throw it }
            return null
        }
        val bytes = result.getOrNull() ?: return null
        bufferedBytes.updateAndGet { (it - bytes.size).coerceAtLeast(0) }
        return bytes
    }

    suspend fun sendBody(data: ByteArray, endBody: Boolean = false, beforeEncryptCheck: (() -> Unit)? = null) {
        check(!closed.get() && !inputClosed.get()) { "Stream input already closed" }
        require(data.size <= 65536) { "Stream chunk exceeds 64 KiB" }
        if (endBody) inputClosed.set(true)
        session.sendStreamChunk(streamId, data, service, endBody, beforeEncryptCheck)
    }

    suspend fun halfClose() {
        if (inputClosed.compareAndSet(false, true) && !closed.get()) {
            session.sendStreamChunk(streamId, ByteArray(0), service, endBody = true, beforeEncryptCheck = null)
        }
    }

    suspend fun close() {
        if (closed.compareAndSet(false, true)) {
            bufferedBytes.set(0)
            chunks.close()
            try {
                session.sendStreamReset(streamId, service, "client closed stream")
            } catch (_: Exception) {
            }
            session.removeStream(streamId)
        }
    }
}

class LinkSession(
    private val noiseHost: String,
    private val vmId: String,
    private val vmAuthToken: String,
    private val appId: String? = null,
    private val ownerGuard: () -> Boolean = { true },
    internal val testWsUrl: String? = null,
    internal val testClient: OkHttpClient? = null,
) {
    init {
        require(ServerHosts.noiseAllowed(noiseHost) && noiseHost.isNotEmpty()) { "Invalid Muse Noise host" }
        if (testWsUrl != null) {
            val normalized = when {
                testWsUrl.startsWith("ws://") -> "http://" + testWsUrl.removePrefix("ws://")
                testWsUrl.startsWith("http://") -> testWsUrl
                else -> throw IllegalArgumentException("Invalid loopback URL")
            }
            val parsed = normalized.toHttpUrl()
            require(parsed.host == "127.0.0.1" && parsed.username.isEmpty() && parsed.password.isEmpty() &&
                parsed.port in 1..65535) { "Invalid loopback URL" }
        }
        require(validCredential(vmAuthToken) && validVmId(vmId)) { "Invalid Muse credentials" }
    }

    private val sendMutex = Mutex()
    private val wsEvents = Channel<Any>(capacity = 16)
    private var ws: WebSocket? = null
    private lateinit var transport: NoiseTransport
    private val transportReady = CompletableDeferred<Unit>()
    private val streams = java.util.concurrent.ConcurrentHashMap<Long, DuplexNoiseStream>()
    private val bufferedRequests = java.util.concurrent.ConcurrentHashMap<Long, BufferedCall>()
    private val sessionExceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Prevent uncaught child coroutine exceptions in SupervisorJob from crashing Android process.
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + sessionExceptionHandler)

    @Volatile
    private var transportActive: Boolean = false

    val isReadyAndOpen: Boolean
        get() = transportActive && transportReady.isCompleted && !transportReady.isCancelled && isOwned()

    private class BufferedCall {
        var status = 0
        val body = ByteArrayOutputStream()
        val done = CompletableDeferred<Pair<Int, ByteArray>>()
    }

    private fun buildNoiseUrl(): String {
        val encodedVm = URLEncoder.encode(vmId, "UTF-8").replace("+", "%20")
        val base = "wss://$noiseHost/v1/noise?vm_id=$encodedVm"
        return if (appId != null) {
            "$base&app_id=${URLEncoder.encode(appId, "UTF-8")}"
        } else {
            base
        }
    }

    fun isOwned(): Boolean = ownerGuard()

    suspend fun waitTransportReady(timeoutMs: Long = 25_000L) {
        withTimeout(timeoutMs) {
            transportReady.await()
        }
    }

    suspend fun run(stopSignal: CompletableDeferred<Unit>): LinkOutcome {
        if (!isOwned()) return LinkOutcome.CLOSED
        val upgradeStatus = CompletableDeferred<Int>()
        val req = Request.Builder()
            .url(testWsUrl ?: buildNoiseUrl())
            .header("Authorization", "Bearer $vmAuthToken")
            .header("User-Agent", MuseApi.userAgent())
            .build()

        val client = if (testWsUrl == null) MuseApi.httpClient else {
            (testClient ?: MuseApi.httpClient).newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(java.net.Proxy.NO_PROXY)
                .build()
        }
        val socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                upgradeStatus.complete(101)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size > 65_535 || wsEvents.trySend(bytes.toByteArray()).isFailure) {
                    wsEvents.close(IOException("Invalid Muse WebSocket buffer"))
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                wsEvents.close(IOException("Unexpected text WebSocket frame"))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                wsEvents.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                wsEvents.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                if (!upgradeStatus.isCompleted) {
                    if (code != null) upgradeStatus.complete(code) else upgradeStatus.completeExceptionally(IOException("Muse WebSocket failed"))
                }
                wsEvents.close(IOException("Muse WebSocket failed"))
            }
        })
        ws = socket

        try {
            val httpCode = try {
                withTimeout(20_000L) { upgradeStatus.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return LinkOutcome.CLOSED
            }
            if (httpCode == 401) return LinkOutcome.AUTH_REJECTED
            if (httpCode == 403) return LinkOutcome.FORBIDDEN
            if (httpCode in intArrayOf(502, 503, 504)) return LinkOutcome.UNREACHABLE
            if (httpCode != 101) return LinkOutcome.CLOSED

            // Noise XX 3-message handshake
            val initiator = NoiseXX.Initiator()
            initiator.initialize()
            val msg1 = initiator.writeMessage1()
            if (!socket.send(msg1.toByteString())) return LinkOutcome.CLOSED

            val msg2Obj = withTimeout(20_000L) { wsEvents.receive() }
            val msg2 = msg2Obj as? ByteArray ?: return LinkOutcome.CLOSED
            initiator.readMessage2(msg2)
            if (!isOwned()) return LinkOutcome.CLOSED

            val msg3 = initiator.writeMessage3()
            if (!socket.send(msg3.toByteString())) return LinkOutcome.CLOSED
            val (sendC, recvC) = initiator.split()
            transport = NoiseTransport(sendC, recvC)

            transportActive = true
            transportReady.complete(Unit)

            val outcomeDeferred = CompletableDeferred<LinkOutcome>()
            val readerJob = scope.launch {
                try {
                    readLoop()
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                } catch (_: CancellationException) {
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                } catch (_: Throwable) {
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                }
            }
            val stopWatcher = scope.launch {
                try {
                    stopSignal.await()
                    outcomeDeferred.complete(LinkOutcome.STOPPED)
                    readerJob.cancel()
                } catch (_: CancellationException) {
                }
            }
            val finalOutcome = outcomeDeferred.await()
            stopWatcher.cancel()
            readerJob.cancel()
            return finalOutcome
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return LinkOutcome.CLOSED
        } finally {
            transportActive = false
            val err = IOException("Noise session ended")
            if (!transportReady.isCompleted) transportReady.completeExceptionally(err)
            scope.cancel()
            wsEvents.close()
            for (s in streams.values) s.fail(err)
            streams.clear()
            for (b in bufferedRequests.values) b.done.completeExceptionally(err)
            bufferedRequests.clear()
            try {
                if (!socket.close(1000, null)) {
                    socket.cancel()
                }
            } catch (_: Exception) {
                try {
                    socket.cancel()
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun readLoop() {
        while (true) {
            val res = wsEvents.receiveCatching()
            if (res.isClosed) break
            val frameBytes = res.getOrNull() as? ByteArray ?: continue
            val frame = transport.decryptFrame(frameBytes) ?: continue
            val sid = frame.streamId
            val valObj = inboundResponse(frame) ?: continue

            val stream = streams[sid]
            if (stream != null) {
                stream.onFrame(valObj)
                continue
            }

            val bufReq = bufferedRequests[sid]
            if (bufReq != null) {
                when (valObj) {
                    is ServiceFrameValue.Response -> {
                        bufReq.status = valObj.status
                        if (bufReq.body.size().toLong() + valObj.body.size > MAX_MUSE_HTTP_BYTES) {
                            bufferedRequests.remove(sid)
                            bufReq.done.completeExceptionally(IOException("Response exceeded 1 MiB"))
                            continue
                        }
                        if (valObj.body.isNotEmpty()) bufReq.body.write(valObj.body)
                        if (valObj.endBody) {
                            bufferedRequests.remove(sid)
                            bufReq.done.complete(bufReq.status to bufReq.body.toByteArray())
                        }
                    }
                    is ServiceFrameValue.BodyChunk -> {
                        if (valObj.data.isNotEmpty()) {
                            if (bufReq.body.size() + valObj.data.size > 1024 * 1024) {
                                bufferedRequests.remove(sid)
                                bufReq.done.completeExceptionally(IOException("Response exceeded 1 MiB"))
                            } else {
                                bufReq.body.write(valObj.data)
                            }
                        }
                        if (valObj.endBody) {
                            bufferedRequests.remove(sid)
                            bufReq.done.complete(bufReq.status to bufReq.body.toByteArray())
                        }
                    }
                    is ServiceFrameValue.Reset -> {
                        bufferedRequests.remove(sid)
                        bufReq.done.completeExceptionally(IOException("Request reset"))
                    }
                    else -> Unit
                }
            }
        }
    }

    suspend fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        timeoutMs: Long = 30_000L,
    ): Pair<Int, ByteArray> {
        val call = BufferedCall()
        var sid = 0L
        try {
            val enc = sendEncryptedFrames {
                checkStreamCapacity()
                val e = transport.encryptHttpRequest(method, path, body, service, headers)
                sid = e.streamId
                bufferedRequests[sid] = call
                e
            }
            sid = enc.streamId
            return withTimeout(timeoutMs) { call.done.await() }
        } finally {
            if (sid != 0L) bufferedRequests.remove(sid)
        }
    }

    suspend fun openStreamRequest(
        method: String,
        path: String,
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
    ): DuplexNoiseStream {
        var stream: DuplexNoiseStream? = null
        sendEncryptedFrames {
            checkStreamCapacity()
            val enc = transport.startStreamRequest(method, path, service, headers)
            val s = DuplexNoiseStream(this, enc.streamId, service)
            streams[enc.streamId] = s
            stream = s
            enc
        }
        return stream!!
    }

    private fun checkStreamCapacity() = requireMuseStreamCapacity(streams.size + bufferedRequests.size)

    internal suspend fun sendStreamChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType,
        endBody: Boolean,
        beforeEncryptCheck: (() -> Unit)?,
    ) {
        sendEncryptedList(beforeEncryptCheck) {
            transport.encryptBodyChunk(streamId, data, service, endBody)
        }
    }

    internal suspend fun sendStreamReset(streamId: Long, service: NoiseServiceType, reason: String) {
        sendEncryptedList {
            transport.encryptReset(streamId, service, reason)
        }
    }

    internal fun removeStream(streamId: Long) {
        streams.remove(streamId)
    }

    private suspend fun sendEncryptedFrames(
        build: () -> NoiseTransport.EncryptedFrames,
    ): NoiseTransport.EncryptedFrames = sendMutex.withLock {
        if (!isOwned()) throw IOException("Pairing no longer owned")
        val socket = ws ?: throw IOException("WebSocket not connected")
        val enc = build()
        for (f in enc.frames) {
            if (!socket.send(f.toByteString())) throw IOException("WebSocket send failed")
        }
        enc
    }

    private suspend fun sendEncryptedList(
        beforeEncryptCheck: (() -> Unit)? = null,
        build: () -> List<ByteArray>,
    ) = sendMutex.withLock {
        if (!isOwned()) throw IOException("Pairing no longer owned")
        beforeEncryptCheck?.invoke()
        val socket = ws ?: throw IOException("WebSocket not connected")
        val frames = build()
        for (f in frames) {
            if (!socket.send(f.toByteString())) throw IOException("WebSocket send failed")
        }
    }
}

// This endpoint opens client streams only. Peer-initiated requests have no dispatch path.
internal fun inboundResponse(frame: ServiceFrame): ServiceFrameValue? =
    frame.value?.takeUnless { it is ServiceFrameValue.Request }

internal const val MAX_MUSE_STREAMS = 4

internal fun requireMuseStreamCapacity(activeStreams: Int) {
    require(activeStreams < MAX_MUSE_STREAMS) { "Too many Muse streams" }
}
internal const val MAX_MUSE_HTTP_BYTES = 1024 * 1024L

internal fun ResponseBody?.readMuseBody(): String {
    val body = this ?: return ""
    val source = body.source()
    if (body.contentLength() > MAX_MUSE_HTTP_BYTES || source.request(MAX_MUSE_HTTP_BYTES + 1)) {
        throw IOException("Muse HTTP body exceeds limit")
    }
    return source.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
}

internal fun sanitizeVmName(value: String): String {
    val result = StringBuilder()
    var offset = 0
    var count = 0
    while (offset < value.length && count < 40) {
        val codePoint = value.codePointAt(offset)
        offset += Character.charCount(codePoint)
        if (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT.toInt()) continue
        result.appendCodePoint(codePoint)
        count++
    }
    return result.toString()
}
