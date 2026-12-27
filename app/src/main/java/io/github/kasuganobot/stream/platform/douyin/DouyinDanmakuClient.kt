package io.github.kasuganobot.stream.platform.douyin

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readBytesLimited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.platform.DanmakuConnectionEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Douyin Live WebSocket Protobuf Danmaku client (`/webcast/im/push/v2/`).
 *
 * - Zero JS engine: computes 16-char `signature` via [DouyinCrypto.generateWsSignature].
 * - Resolves 19-digit session `realRoomId` via [DouyinExtractor.resolveRealRoomId] if [room] only
 *   carries a shorter permanent `web_rid`.
 * - Performs optional fast `/webcast/im/fetch/` prefetch (NO `a_bogus`, uses `signature=<wsSig>`)
 *   to acquire dynamic `pushServer`, `cursor`, `internalExt`, and initial room events.
 * - Connects across ordered active 2026 WebSocket clusters (`webcast5-ws-web-lf`, `webcast3-ws-web-lq`,
 *   `webcast5-ws-web-hl`, `webcast3-ws-web-lf`) with automatic host failover & exponential backoff.
 * - Sends `PushFrame("hb")` (`0x3A 0x02 0x68 0x62`) on open + every 10s (coerced `5s..15s`) and
 *   immediately replies with `PushFrame("ack")` whenever `Response.needAck == true`.
 */
class DouyinDanmakuClient internal constructor(
    private val room: LiveRoom,
    private val authStore: PlatformAuthStore? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val defaultWsHosts: List<String> = ACTIVE_2026_WS_HOSTS,
    private val imFetchUrl: String = URL_IM_FETCH,
    private val enableImPrefetch: Boolean = true,
    private val defaultHeartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val baseReconnectDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
    private val realRoomIdResolver: (suspend (String) -> String)? = null
) : DanmakuClient {

    constructor(
        room: LiveRoom,
        authStore: PlatformAuthStore? = null,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient
    ) : this(
        room = room,
        authStore = authStore,
        httpClient = httpClient,
        defaultWsHosts = ACTIVE_2026_WS_HOSTS,
        imFetchUrl = URL_IM_FETCH,
        enableImPrefetch = true,
        defaultHeartbeatIntervalMs = DEFAULT_HEARTBEAT_INTERVAL_MS,
        baseReconnectDelayMs = DEFAULT_RECONNECT_BASE_DELAY_MS,
        realRoomIdResolver = { targetRoomId ->
            DouyinExtractor(authStore = authStore, httpClient = httpClient).resolveRealRoomId(targetRoomId)
        }
    )

    private var scope: CoroutineScope? = null
    private val _events = MutableSharedFlow<DanmakuEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<DanmakuEvent> = _events.asSharedFlow()

    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val connection = DanmakuConnectionEvents(lock, _events)

    private var activeWebSocket: WebSocket? = null
    private var activeListener: WebSocketListener? = null
    private var connectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    private var reconnectAttempt: Int = 0
    private var hostCursorIndex: Int = 0
    private var resolvedRealRoomId: String = ""

    @Volatile
    private var heartbeatIntervalMs: Long = defaultHeartbeatIntervalMs

    private val imPrefetchClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    internal val isScopeActiveForTest: Boolean
        get() = synchronized(lock) { scope?.isActive == true }

    override fun connect() {
        synchronized(lock) {
            if (!running.compareAndSet(false, true)) return
            reconnectAttempt = 0
            hostCursorIndex = 0
            heartbeatIntervalMs = defaultHeartbeatIntervalMs
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = clientScope
            launchConnectionAttemptLocked(clientScope, delayMs = 0L)
        }
    }

    override fun disconnect() {
        val socketToClose: WebSocket?
        val oldScope: CoroutineScope?
        synchronized(lock) {
            running.set(false)
            connection.stop()
            connectJob?.cancel()
            connectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            activeListener = null
            socketToClose = activeWebSocket
            activeWebSocket = null
            oldScope = scope
            scope = null
        }
        try {
            socketToClose?.close(1000, "Client disconnect")
        } catch (_: Throwable) {
        }
        oldScope?.cancel()
    }

    private fun launchConnectionAttemptLocked(clientScope: CoroutineScope, delayMs: Long) {
        connectJob?.cancel()
        connectJob = clientScope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            if (!running.get()) return@launch

            val sessionContext = try {
                prepareConnectionSession()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (!running.get()) return@launch
                _events.tryEmit(
                    DanmakuEvent.Error("解析抖音弹幕会话失败: ${err.message ?: "unknown"}")
                )
                scheduleReconnect(advanceHost = false)
                return@launch
            }

            if (!running.get()) return@launch
            openWebSocket(sessionContext, clientScope)
        }
    }

    private suspend fun prepareConnectionSession(): WsSessionContext {
        val realId = ensure19DigitRealRoomId()
        val cookieHeader = buildSessionCookieHeader()
        val userUniqueId = DouyinCrypto.generateUserUniqueId()
        val nowMs = System.currentTimeMillis()

        val prefetch = if (enableImPrefetch) {
            tryFetchImContext(
                realRoomId = realId,
                webRid = room.roomId.ifBlank { realId },
                userUniqueId = userUniqueId,
                cookieHeader = cookieHeader,
                nowMs = nowMs
            )
        } else {
            null
        }

        if (prefetch != null && prefetch.heartbeatDurationMs > 0L) {
            heartbeatIntervalMs = coerceHeartbeatInterval(prefetch.heartbeatDurationMs)
        }

        val candidateHosts = buildOrderedWsHosts(prefetch?.pushServer, defaultWsHosts)
        val selectedHost = synchronized(lock) {
            val idx = hostCursorIndex.mod(candidateHosts.size)
            candidateHosts[idx]
        }

        val wsSig = DouyinCrypto.generateWsSignature(
            realRoomId = realId,
            userUniqueId = userUniqueId,
            versionCode = VERSION_CODE,
            webcastSdkVersion = WEBCAST_SDK_VERSION
        )
        val wsParams = buildImAndWsQueryParams(
            realRoomId = realId,
            userUniqueId = userUniqueId,
            wsSignature = wsSig,
            nowMs = nowMs,
            cursor = prefetch?.cursor,
            internalExt = prefetch?.internalExt,
            includeRespContentType = false
        )
        val wsUrl = "$selectedHost?${DouyinCrypto.encodeQueryParams(wsParams)}"

        return WsSessionContext(
            realRoomId = realId,
            webRid = room.roomId.ifBlank { realId },
            wsUrl = wsUrl,
            cookieHeader = cookieHeader,
            candidateHostCount = candidateHosts.size,
            prefetchedEvents = prefetch?.initialEvents.orEmpty()
        )
    }

    internal suspend fun buildSessionCookieHeader(): String {
        val rawUserCookie = if (authStore?.getAuthHealth(Platform.DOUYIN)?.hasExpiredAlert == true) {
            ""
        } else {
            authStore?.getCookie(Platform.DOUYIN).orEmpty()
        }
        return DouyinCookieHelper.buildEffectiveCookieHeader(
            httpClient = httpClient,
            rawUserCookie = rawUserCookie
        )
    }

    private suspend fun ensure19DigitRealRoomId(): String {
        val cached = synchronized(lock) { resolvedRealRoomId }
        if (isValid19DigitRoomId(cached)) return cached

        val candidate = room.realRoomId.trim()
        if (isValid19DigitRoomId(candidate)) {
            synchronized(lock) { resolvedRealRoomId = candidate }
            return candidate
        }

        val targetInput = room.roomId.trim().ifEmpty { candidate }
        val resolved = realRoomIdResolver?.invoke(targetInput)?.trim().orEmpty()
        if (resolved.isNotEmpty() && resolved.all(Char::isDigit)) {
            synchronized(lock) { resolvedRealRoomId = resolved }
            return resolved
        }

        if (candidate.isNotEmpty() && candidate.all(Char::isDigit)) {
            synchronized(lock) { resolvedRealRoomId = candidate }
            return candidate
        }

        throw IllegalStateException("无法解析抖音直播间 19 位 realRoomId (${room.roomId})")
    }

    /**
     * Optional fast IM context prefetch (`GET https://live.douyin.com/webcast/im/fetch/`).
     * Must NOT attach `a_bogus`; uses `signature=<wsSignature>` + `resp_content_type=protobuf`.
     */
    private suspend fun tryFetchImContext(
        realRoomId: String,
        webRid: String,
        userUniqueId: String,
        cookieHeader: String,
        nowMs: Long
    ): ImPrefetchResult? = withContext(Dispatchers.IO) {
        try {
            val sig = DouyinCrypto.generateWsSignature(
                realRoomId = realRoomId,
                userUniqueId = userUniqueId,
                versionCode = VERSION_CODE,
                webcastSdkVersion = WEBCAST_SDK_VERSION
            )
            val params = buildImAndWsQueryParams(
                realRoomId = realRoomId,
                userUniqueId = userUniqueId,
                wsSignature = sig,
                nowMs = nowMs,
                cursor = null,
                internalExt = null,
                includeRespContentType = true
            )
            params["msToken"] = DouyinCrypto.generateMsToken()

            val url = "$imFetchUrl?${DouyinCrypto.encodeQueryParams(params)}"
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
                .header("Origin", LIVE_ORIGIN)
                .header("Referer", "$LIVE_ORIGIN/$webRid")
                .header("Accept", "*/*")
            if (cookieHeader.isNotEmpty()) {
                reqBuilder.header("Cookie", cookieHeader)
            }

            val rawBytes = imPrefetchClient.newCall(reqBuilder.build()).useCancellable { resp ->
                if (!resp.isSuccessful) return@withContext null
                val bytes = resp.body.readBytesLimited(MAX_IM_PREFETCH_BYTES, "Douyin im/fetch")
                if (bytes.isEmpty()) return@withContext null
                bytes
            }
            // Reject JSON error responses (first byte '{' = 0x7B)
            if (rawBytes[0] == '{'.code.toByte()) return@withContext null

            val decoded = DouyinDanmakuCodec.decodeResponse(rawBytes)
            val cursor = decoded.effectiveCursor.trim()
            val pushServer = decoded.pushServer.trim()
            if (cursor.isEmpty() && pushServer.isEmpty() && decoded.events.isEmpty()) {
                return@withContext null
            }
            ImPrefetchResult(
                pushServer = pushServer,
                cursor = cursor,
                internalExt = decoded.internalExt,
                heartbeatDurationMs = decoded.heartbeatDurationMs,
                initialEvents = decoded.events
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun openWebSocket(ctx: WsSessionContext, clientScope: CoroutineScope) {
        val reqBuilder = Request.Builder()
            .url(ctx.wsUrl)
            .header("User-Agent", DouyinCrypto.DOUYIN_USER_AGENT)
            .header("Origin", LIVE_ORIGIN)
            .header("Referer", "$LIVE_ORIGIN/${ctx.webRid}")

        if (ctx.cookieHeader.isNotEmpty()) {
            reqBuilder.header("Cookie", ctx.cookieHeader)
        }

        val listener = object : WebSocketListener() {
            private val recentChatWindow = LinkedHashMap<String, Long>(128, 0.75f, true)
            private val opened = AtomicBoolean(false)

            private fun shouldEmitChatMessage(ev: DanmakuEvent.Message): Boolean {
                val msg = ev.message
                val key = "${msg.userName}\u0000${msg.content}\u0000${msg.colorRgb}"
                val now = System.nanoTime() / 1_000_000L
                synchronized(recentChatWindow) {
                    val lastSeen = recentChatWindow[key]
                    if (lastSeen != null && (now - lastSeen) in 0L..1_500L) {
                        return false
                    }
                    recentChatWindow[key] = now
                    if (recentChatWindow.size > 160) {
                        val eldest = recentChatWindow.entries.firstOrNull()?.key
                        if (eldest != null) recentChatWindow.remove(eldest)
                    }
                    return true
                }
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                val isCurrent = synchronized(lock) {
                    if (!running.get()) {
                        false
                    } else if (webSocket === activeWebSocket) {
                        reconnectAttempt = 0
                        true
                    } else if (activeWebSocket == null && activeListener === this) {
                        activeWebSocket = webSocket
                        reconnectAttempt = 0
                        true
                    } else {
                        false
                    }
                }
                if (!isCurrent) {
                    webSocket.close(1000, "Stale socket")
                    return
                }
                opened.set(true)
                // Send immediate heartbeat PushFrame("hb") upon opening
                webSocket.send(HEARTBEAT_BYTE_STRING)
                connection.connected(this)
                if (room.viewerCount > 0L) {
                    _events.tryEmit(DanmakuEvent.Popularity(room.viewerCount))
                }
                for (ev in ctx.prefetchedEvents) {
                    if (ev is DanmakuEvent.Message && !shouldEmitChatMessage(ev)) continue
                    _events.tryEmit(ev)
                }
                startHeartbeat(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val isCurrent = synchronized(lock) {
                    running.get() && (webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this))
                }
                if (!isCurrent) return

                val decoded = try {
                    DouyinDanmakuCodec.decodeWebSocketFrame(bytes.toByteArray())
                } catch (_: Throwable) {
                    return
                }

                if (decoded.payloadType.equals("close", ignoreCase = true)) {
                    webSocket.close(1000, "Server close frame")
                    return
                }

                if (decoded.needAck) {
                    val ackBytes = DouyinDanmakuCodec.encodeAckFrame(
                        logId = decoded.logId,
                        internalExt = decoded.internalExt
                    )
                    webSocket.send(ackBytes.toByteString())
                }

                val respHb = decoded.response?.heartbeatDurationMs ?: 0L
                if (respHb > 0L) {
                    heartbeatIntervalMs = coerceHeartbeatInterval(respHb)
                }

                for (ev in decoded.events) {
                    if (ev is DanmakuEvent.Message && !shouldEmitChatMessage(ev)) {
                        continue
                    }
                    _events.tryEmit(ev)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val shouldReconnect = synchronized(lock) {
                    val isCurrent = (webSocket === activeWebSocket) || (activeWebSocket == null && activeListener === this)
                    if (!isCurrent) return
                    connection.end(this)
                    activeWebSocket = null
                    activeListener = null
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    running.get()
                }
                if (shouldReconnect) {
                    scheduleReconnect(advanceHost = true, fastHostFailover = false)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val shouldReconnect = synchronized(lock) {
                    val isCurrent = (webSocket === activeWebSocket) || (activeWebSocket == null && activeListener === this)
                    if (!isCurrent) return
                    connection.end(this)
                    activeWebSocket = null
                    activeListener = null
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    running.get()
                }
                if (shouldReconnect) {
                    val fastFailover = !opened.get() && reconnectAttempt < ctx.candidateHostCount
                    if (!fastFailover) {
                        _events.tryEmit(
                            DanmakuEvent.Error("抖音弹幕连接异常: ${t.message ?: t::class.simpleName}")
                        )
                    }
                    scheduleReconnect(advanceHost = true, fastHostFailover = fastFailover)
                }
            }
        }

        synchronized(lock) {
            if (!running.get() || scope !== clientScope) return
            val oldWs = activeWebSocket
            activeWebSocket = null
            activeListener = listener
            connection.begin(listener)
            oldWs?.cancel()
            val ws = httpClient.newWebSocket(reqBuilder.build(), listener)
            if (running.get() && activeListener === listener) {
                activeWebSocket = ws
            } else if (!running.get()) {
                ws.cancel()
            }
        }
    }

    private fun startHeartbeat(webSocket: WebSocket) {
        synchronized(lock) {
            val currentScope = scope ?: return
            if (!running.get() || webSocket !== activeWebSocket) return
            heartbeatJob?.cancel()
            heartbeatJob = currentScope.launch {
                while (isActive && running.get()) {
                    delay(heartbeatIntervalMs)
                    val stillCurrent = synchronized(lock) {
                        running.get() && webSocket === activeWebSocket
                    }
                    if (!stillCurrent) break
                    val sent = webSocket.send(HEARTBEAT_BYTE_STRING)
                    if (!sent) break
                }
            }
        }
    }

    private fun scheduleReconnect(advanceHost: Boolean, fastHostFailover: Boolean = false) {
        if (!running.get()) return
        synchronized(lock) {
            val currentScope = scope ?: return
            if (!running.get()) return
            reconnectJob?.cancel()
            if (advanceHost) {
                hostCursorIndex++
            }
            val delayMs = if (fastHostFailover) {
                reconnectAttempt++
                FAST_HOST_FAILOVER_DELAY_MS
            } else {
                val shift = reconnectAttempt.coerceAtMost(4)
                reconnectAttempt++
                (baseReconnectDelayMs shl shift).coerceAtMost(MAX_RECONNECT_BACKOFF_MS)
            }
            reconnectJob = currentScope.launch {
                delay(delayMs)
                if (!running.get()) return@launch
                synchronized(lock) {
                    val activeScope = scope ?: return@launch
                    if (!running.get()) return@launch
                    launchConnectionAttemptLocked(activeScope, delayMs = 0L)
                }
            }
        }
    }

    private data class ImPrefetchResult(
        val pushServer: String,
        val cursor: String,
        val internalExt: String,
        val heartbeatDurationMs: Long,
        val initialEvents: List<DanmakuEvent>
    )

    private data class WsSessionContext(
        val realRoomId: String,
        val webRid: String,
        val wsUrl: String,
        val cookieHeader: String,
        val candidateHostCount: Int,
        val prefetchedEvents: List<DanmakuEvent>
    )

    companion object {
        const val LIVE_ORIGIN = "https://live.douyin.com"
        const val URL_IM_FETCH = "https://live.douyin.com/webcast/im/fetch/"
        const val DEFAULT_WS_PUSH_PATH = "/webcast/im/push/v2/"

        private const val VERSION_CODE = "180800"
        private const val WEBCAST_SDK_VERSION = "1.0.15"

        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 10_000L
        const val MIN_HEARTBEAT_INTERVAL_MS = 5_000L
        const val MAX_HEARTBEAT_INTERVAL_MS = 15_000L

        internal const val DEFAULT_RECONNECT_BASE_DELAY_MS = 2_000L
        private const val FAST_HOST_FAILOVER_DELAY_MS = 250L
        private const val MAX_RECONNECT_BACKOFF_MS = 30_000L
        private const val MAX_IM_PREFETCH_BYTES = 2 * 1024 * 1024

        private val HEARTBEAT_BYTE_STRING: ByteString = DouyinDanmakuCodec.HEARTBEAT_FRAME.toByteString()

        /**
         * Active 2026 WebSocket clusters verified with sub-130ms TLS handshakes.
         * (`webcast100-ws-web-lq.douyin.com` is intentionally excluded due to 2026 TLS timeouts.)
         */
        val ACTIVE_2026_WS_HOSTS: List<String> = listOf(
            "wss://webcast5-ws-web-lf.douyin.com/webcast/im/push/v2/",
            "wss://webcast3-ws-web-lq.douyin.com/webcast/im/push/v2/",
            "wss://webcast5-ws-web-hl.douyin.com/webcast/im/push/v2/",
            "wss://webcast3-ws-web-lf.douyin.com/webcast/im/push/v2/"
        )

        internal fun coerceHeartbeatInterval(durationMs: Long): Long =
            if (durationMs <= 0L) {
                DEFAULT_HEARTBEAT_INTERVAL_MS
            } else {
                durationMs.coerceIn(MIN_HEARTBEAT_INTERVAL_MS, MAX_HEARTBEAT_INTERVAL_MS)
            }

        internal fun isValid19DigitRoomId(value: String): Boolean =
            value.length >= 17 && value.all(Char::isDigit)

        internal fun normalizeWsPushEndpoint(rawServer: String): String? {
            val trimmed = rawServer.trim()
            if (trimmed.isEmpty()) return null
            // Avoid dead legacy cluster even if returned dynamically
            if (trimmed.contains("webcast100-ws-web-lq.douyin.com", ignoreCase = true)) {
                return null
            }

            val isPlainWs = trimmed.startsWith("ws://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
            val httpEquivalent = when {
                trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
                trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
                trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                else -> "https://$trimmed"
            }
            val parsed = httpEquivalent.toHttpUrlOrNull() ?: return null
            val wsScheme = if (isPlainWs) "ws" else "wss"
            val defaultPort = if (isPlainWs) 80 else 443
            val portPart = if (parsed.port != defaultPort) ":${parsed.port}" else ""
            val path = if (parsed.encodedPath.isEmpty() || parsed.encodedPath == "/") {
                DEFAULT_WS_PUSH_PATH
            } else {
                parsed.encodedPath
            }
            return "$wsScheme://${parsed.host}$portPart$path"
        }

        internal fun buildOrderedWsHosts(dynamicPushServer: String?, staticHosts: List<String>): List<String> {
            val ordered = LinkedHashSet<String>(staticHosts.size + 1)
            dynamicPushServer?.let { normalizeWsPushEndpoint(it) }?.let { ordered.add(it) }
            for (h in staticHosts) {
                normalizeWsPushEndpoint(h)?.let { ordered.add(it) }
            }
            if (ordered.isEmpty()) {
                ordered.addAll(ACTIVE_2026_WS_HOSTS)
            }
            return ordered.toList()
        }

        internal fun buildImAndWsQueryParams(
            realRoomId: String,
            userUniqueId: String,
            wsSignature: String,
            nowMs: Long,
            cursor: String?,
            internalExt: String?,
            includeRespContentType: Boolean
        ): LinkedHashMap<String, String> {
            val p = LinkedHashMap<String, String>(32)
            p["app_name"] = "douyin_web"
            p["version_code"] = VERSION_CODE
            p["webcast_sdk_version"] = WEBCAST_SDK_VERSION
            p["update_version_code"] = WEBCAST_SDK_VERSION
            p["compress"] = "gzip"
            if (includeRespContentType) {
                p["resp_content_type"] = "protobuf"
            }
            p["cursor"] = cursor?.takeIf { it.isNotBlank() } ?: "h-1_t-${nowMs}_r-1_d-1_u-1"
            p["host"] = LIVE_ORIGIN
            p["aid"] = "6383"
            p["live_id"] = "1"
            p["did_rule"] = "3"
            p["debug"] = "false"
            p["maxCacheMessageNumber"] = "20"
            p["endpoint"] = "live_pc"
            p["support_wrds"] = "1"
            p["im_path"] = "/webcast/im/fetch/"
            p["user_unique_id"] = userUniqueId
            p["device_platform"] = "web"
            p["cookie_enabled"] = "true"
            p["screen_width"] = "1920"
            p["screen_height"] = "1080"
            p["browser_language"] = "zh-CN"
            p["browser_platform"] = "Win32"
            p["browser_name"] = "Mozilla"
            p["browser_version"] = "125.0.0.0"
            p["browser_online"] = "true"
            p["tz_name"] = "Asia/Shanghai"
            p["identity"] = "audience"
            p["room_id"] = realRoomId
            p["heartbeatDuration"] = "0"
            if (!internalExt.isNullOrBlank()) {
                p["internal_ext"] = internalExt
            }
            p["signature"] = wsSignature
            return p
        }
    }
}
