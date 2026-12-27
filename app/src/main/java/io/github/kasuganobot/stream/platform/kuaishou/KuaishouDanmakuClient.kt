package io.github.kasuganobot.stream.platform.kuaishou

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.platform.DanmakuConnectionEvents
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.arrayOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.intOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.longOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.objectOrNull
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouInitialStateParser.stringOrEmpty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-Engine Kuaishou Live Danmaku client:
 * - **Engine A (WebSocket Binary Protobuf)**: Used when an authenticated Kuaishou session
 *   (`kuaishou.live.web_st` / `passToken`) yields a valid `websocketinfo` token + `wss://` endpoint.
 * - **Engine B (Guest & Universal Fallback — Mobile Incremental HTTP Feed)**: Used automatically
 *   for Guest users (`!hasAuthenticatedToken`), OR when `websocketinfo` returns `result != 1` /
 *   blank `token`, OR if the WebSocket handshake/auth fails. Polls `/wap/live/feed` sequentially
 *   with double-encoded JSON unwrapping and a 256-entry deduplication ring buffer.
 */
class KuaishouDanmakuClient internal constructor(
    private val room: LiveRoom,
    private val extractor: KuaishouExtractor? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val authStore: PlatformAuthStore? = null,
    private val liveBaseUrl: String = KuaishouExtractor.DEFAULT_LIVE_BASE_URL,
    private val mobileFeedEndpoints: List<String> = DEFAULT_MOBILE_FEED_ENDPOINTS,
    private val liveStreamIdResolver: (suspend (String) -> String)? = null,
    private val baseResolveRetryDelayMs: Long = DEFAULT_RESOLVE_RETRY_BASE_DELAY_MS
) : DanmakuClient {

    constructor(
        room: LiveRoom,
        extractor: KuaishouExtractor,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient,
        authStore: PlatformAuthStore? = null
    ) : this(
        room = room,
        extractor = extractor,
        httpClient = httpClient,
        authStore = authStore,
        liveBaseUrl = KuaishouExtractor.DEFAULT_LIVE_BASE_URL,
        mobileFeedEndpoints = DEFAULT_MOBILE_FEED_ENDPOINTS,
        liveStreamIdResolver = { roomId -> extractor.resolveLiveStreamId(roomId) }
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

    private var mainJob: Job? = null
    private var heartbeatJob: Job? = null
    private var activeWebSocket: WebSocket? = null
    private var activeListener: WebSocketListener? = null
    private val dedupRing = BoundedFeedKeyRing(DEDUP_RING_CAPACITY)

    override fun connect() {
        synchronized(lock) {
            if (!running.compareAndSet(false, true)) return
            dedupRing.clear()
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = clientScope
            mainJob = clientScope.launch {
                runDualEngineSession()
            }
        }
    }

    override fun disconnect() {
        val socketToClose: WebSocket?
        val oldScope: CoroutineScope?
        synchronized(lock) {
            running.set(false)
            connection.stop()
            mainJob?.cancel()
            mainJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            socketToClose = activeWebSocket
            activeWebSocket = null
            activeListener = null
            oldScope = scope
            scope = null
        }
        try {
            socketToClose?.close(1000, "Client disconnect")
        } catch (_: Throwable) {
        }
        oldScope?.cancel()
        dedupRing.clear()
    }

    private suspend fun runDualEngineSession() {
        val liveStreamId = awaitTargetLiveStreamIdWithRetry()
        if (!running.get() || !currentCoroutineContext().isActive || liveStreamId.isBlank()) return

        if (authStore?.getAuthHealth(Platform.KUAISHOU)?.hasExpiredAlert == true) {
            // Fast bypass: skip expired user cookie & WebSocket bootstrap, poll mobile HTTP feed directly
            runMobileHttpFeedEngine(liveStreamId)
            return
        }

        val resolvedAuth = extractor?.resolveEffectiveUserAuth()
        val rawStoredCookie = resolvedAuth?.rawStoredCookie
            ?: authStore?.getCookie(Platform.KUAISHOU).orEmpty()
        val sanitizedCookie = resolvedAuth?.sanitizedCookie
            ?: KuaishouCookieHelper.sanitizeCookieHeader(rawStoredCookie)
        val hasUserAuthCookie = KuaishouCookieHelper.hasAuthenticatedToken(sanitizedCookie)

        val prefilledToken = room.extraData["wsToken"]?.trim().orEmpty()
        val prefilledUrls = room.extraData["wsUrls"]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.startsWith("ws://", true) || it.startsWith("wss://", true) }
            .orEmpty()

        val wsInfo: WsBootstrapInfo? = when {
            prefilledToken.isNotEmpty() && prefilledUrls.isNotEmpty() ->
                WsBootstrapInfo(token = prefilledToken, wsUrls = prefilledUrls)

            hasUserAuthCookie -> {
                when (val fetchResult = fetchWebSocketInfo(liveStreamId, sanitizedCookie)) {
                    is WsInfoFetchResult.Success -> fetchResult.info
                    is WsInfoFetchResult.ServerOmitted -> {
                        authStore?.notifyAuthAnomaly(
                            Platform.KUAISHOU,
                            rawStoredCookie,
                            KuaishouExtractor.AUTH_ANOMALY_REASON_DEGRADED
                        )
                        null
                    }
                    is WsInfoFetchResult.TransientFailure -> null
                }
            }

            else -> null
        }

        if (wsInfo != null && wsInfo.token.isNotBlank() && wsInfo.wsUrls.isNotEmpty()) {
            val wsOutcome = runWebSocketEngine(liveStreamId, wsInfo)
            if (!running.get() || !currentCoroutineContext().isActive) return
            if (wsOutcome == WsSessionOutcome.STOPPED_BY_CLIENT) return
            if (wsOutcome == WsSessionOutcome.AUTH_REJECTED_601 && hasUserAuthCookie) {
                authStore?.notifyAuthAnomaly(
                    Platform.KUAISHOU,
                    rawStoredCookie,
                    KuaishouExtractor.AUTH_ANOMALY_REASON_DEGRADED
                )
            }
            // On WS handshake failure, token rejection (601), or drop without fresh token,
            // fall through seamlessly to Engine B (Mobile Incremental HTTP Feed)!
        }

        runMobileHttpFeedEngine(liveStreamId)
    }

    private suspend fun awaitTargetLiveStreamIdWithRetry(): String {
        val fromExtra = room.extraData["liveStreamId"]?.trim().orEmpty()
        if (fromExtra.isNotEmpty()) return fromExtra

        val lookupRoomId = room.realRoomId.trim().ifEmpty { room.roomId.trim() }
        if (lookupRoomId.isEmpty() || (liveStreamIdResolver == null && extractor == null)) {
            _events.tryEmit(DanmakuEvent.Error("快手直播间未开播或无法获取 liveStreamId"))
            return ""
        }

        var failureAttempt = 0
        while (running.get() && currentCoroutineContext().isActive) {
            val resolved = resolveTargetLiveStreamId()
            if (!running.get() || !currentCoroutineContext().isActive) return ""
            if (resolved.isNotBlank()) return resolved

            failureAttempt++
            _events.tryEmit(DanmakuEvent.Error("快手直播间未开播或无法获取 liveStreamId，正在重试"))
            val shift = (failureAttempt - 1).coerceIn(0, 4)
            val backoffMs = (baseResolveRetryDelayMs.coerceAtLeast(10L) shl shift)
                .coerceAtMost(MAX_RESOLVE_RETRY_DELAY_MS)
            delay(backoffMs)
        }
        return ""
    }

    private suspend fun resolveTargetLiveStreamId(): String {
        val fromExtra = room.extraData["liveStreamId"]?.trim().orEmpty()
        if (fromExtra.isNotEmpty()) return fromExtra

        val lookupRoomId = room.realRoomId.trim().ifEmpty { room.roomId.trim() }
        if (lookupRoomId.isEmpty()) return ""

        return try {
            when {
                liveStreamIdResolver != null -> liveStreamIdResolver.invoke(lookupRoomId).trim()
                extractor != null -> extractor.resolveLiveStreamId(lookupRoomId).trim()
                else -> ""
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
    }

    private sealed interface WsInfoFetchResult {
        data class Success(val info: WsBootstrapInfo) : WsInfoFetchResult
        data object ServerOmitted : WsInfoFetchResult
        data object TransientFailure : WsInfoFetchResult
    }

    private suspend fun fetchWebSocketInfo(
        liveStreamId: String,
        sanitizedCookie: String
    ): WsInfoFetchResult {
        val roomIdForReferer = room.realRoomId.ifBlank { room.roomId }
        val encodedStreamId = URLEncoder.encode(liveStreamId, Charsets.UTF_8.name())
        val url = "${liveBaseUrl.trimEnd('/')}/live_api/liveroom/websocketinfo" +
            "?caver=2&liveStreamId=$encodedStreamId"

        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", KuaishouCookieHelper.ACCEPT_LANGUAGE_ZH)
            .header("Referer", "${liveBaseUrl.trimEnd('/')}/u/$roomIdForReferer")
        if (sanitizedCookie.isNotEmpty()) {
            reqBuilder.header("Cookie", sanitizedCookie)
        }

        return try {
            val (code, bodyText) = withContext(Dispatchers.IO) {
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    val statusCode = resp.code
                    if (statusCode !in 200..299) {
                        return@useCancellable statusCode to ""
                    }
                    val text = runCatching {
                        resp.body.readUtf8Limited(MAX_DANMAKU_HTTP_BYTES, "快手弹幕鉴权响应")
                    }.getOrDefault("")
                    statusCode to text
                }
            }
            if (code == 401 || code == 403) {
                return WsInfoFetchResult.ServerOmitted
            }
            if (code !in 200..299) {
                return WsInfoFetchResult.TransientFailure
            }
            if (bodyText.isBlank()) return WsInfoFetchResult.ServerOmitted
            val parsed = parseWebSocketInfoJson(bodyText)
            if (parsed != null) {
                WsInfoFetchResult.Success(parsed)
            } else {
                WsInfoFetchResult.ServerOmitted
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            WsInfoFetchResult.TransientFailure
        }
    }

    // -------------------------------------------------------------------------
    // Engine A: WebSocket Binary Protobuf
    // -------------------------------------------------------------------------

    private enum class WsSessionOutcome {
        STOPPED_BY_CLIENT,
        AUTH_REJECTED_601,
        FALLBACK_TO_HTTP_FEED
    }

    private suspend fun runWebSocketEngine(
        liveStreamId: String,
        wsInfo: WsBootstrapInfo
    ): WsSessionOutcome {
        val owner = currentCoroutineContext()[Job] ?: return WsSessionOutcome.STOPPED_BY_CLIENT
        for (wsUrl in wsInfo.wsUrls) {
            if (!running.get() || !currentCoroutineContext().isActive) {
                return WsSessionOutcome.STOPPED_BY_CLIENT
            }

            val termination = CompletableDeferred<WsSessionOutcome>()
            val dynamicHeartbeatMs = AtomicLong(KuaishouDanmakuCodec.DEFAULT_HEARTBEAT_INTERVAL_MS)
            var reconnectCount = 0

            val enterFrame = KuaishouDanmakuCodec.encodeEnterRoomFrame(
                KuaishouDanmakuCodec.EnterRoomRequest(
                    token = wsInfo.token,
                    liveStreamId = liveStreamId,
                    reconnectCount = reconnectCount,
                    pageId = KuaishouDanmakuCodec.generatePageId()
                )
            ).toByteString()

            val request = Request.Builder()
                .url(wsUrl)
                .header("User-Agent", KuaishouCookieHelper.KUAISHOU_DESKTOP_UA)
                .header("Origin", KuaishouCookieHelper.KUAISHOU_LIVE_ORIGIN)
                .build()

            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val isCurrent: Boolean
                    val isStoppedClient: Boolean
                    synchronized(lock) {
                        if (!running.get()) {
                            isCurrent = false
                            isStoppedClient = true
                        } else if (webSocket === activeWebSocket) {
                            isCurrent = true
                            isStoppedClient = false
                        } else if (activeWebSocket == null && activeListener === this) {
                            activeWebSocket = webSocket
                            isCurrent = true
                            isStoppedClient = false
                        } else {
                            isCurrent = false
                            isStoppedClient = false
                        }
                    }
                    if (!isCurrent) {
                        webSocket.close(1000, "Stale socket")
                        if (isStoppedClient) {
                            termination.complete(WsSessionOutcome.STOPPED_BY_CLIENT)
                        }
                        return
                    }

                    webSocket.send(enterFrame)
                    webSocket.send(KuaishouDanmakuCodec.encodeHeartbeatFrame().toByteString())
                    connection.connected(this)
                    if (room.viewerCount > 0L) {
                        _events.tryEmit(DanmakuEvent.Popularity(room.viewerCount))
                    }
                    startWsHeartbeat(webSocket, dynamicHeartbeatMs)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val isCurrent = synchronized(lock) {
                        running.get() && (
                            webSocket === activeWebSocket ||
                                (activeWebSocket == null && activeListener === this)
                            )
                    }
                    if (!isCurrent) return

                    val packet = runCatching {
                        KuaishouDanmakuCodec.decodeWsFrame(bytes.toByteArray())
                    }.getOrNull() ?: return

                    when (packet) {
                        is KuaishouDanmakuCodec.DecodedWsPacket.EnterRoomAckPacket -> {
                            dynamicHeartbeatMs.set(packet.ack.heartbeatIntervalMs)
                            reconnectCount = 0
                        }

                        is KuaishouDanmakuCodec.DecodedWsPacket.ErrorPacket -> {
                            // code 601 = token invalid/expired -> report auth degradation & fall back to mobile HTTP feed
                            val errOutcome = if (packet.error.code == WS_ERROR_CODE_TOKEN_INVALID) {
                                WsSessionOutcome.AUTH_REJECTED_601
                            } else {
                                WsSessionOutcome.FALLBACK_TO_HTTP_FEED
                            }
                            termination.complete(errOutcome)
                            try {
                                webSocket.close(1000, "WS Error ${packet.error.code}")
                            } catch (_: Throwable) {
                            }
                        }

                        is KuaishouDanmakuCodec.DecodedWsPacket.FeedPacket -> {
                            val events = KuaishouDanmakuCodec.feedPacketToEvents(packet, dedupRing)
                            for (ev in events) {
                                _events.tryEmit(ev)
                            }
                        }

                        else -> Unit
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    val isCurrent = synchronized(lock) {
                        webSocket === activeWebSocket ||
                            (activeWebSocket == null && activeListener === this)
                    }
                    if (!isCurrent) return
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!clearActiveSocketIfMatches(webSocket, this)) return
                    val outcome = if (running.get()) {
                        WsSessionOutcome.FALLBACK_TO_HTTP_FEED
                    } else {
                        WsSessionOutcome.STOPPED_BY_CLIENT
                    }
                    termination.complete(outcome)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!clearActiveSocketIfMatches(webSocket, this)) return
                    val outcome = if (running.get()) {
                        WsSessionOutcome.FALLBACK_TO_HTTP_FEED
                    } else {
                        WsSessionOutcome.STOPPED_BY_CLIENT
                    }
                    termination.complete(outcome)
                }
            }

            var oldSocketToCancel: WebSocket? = null
            val prepared = synchronized(lock) {
                if (!running.get() || mainJob !== owner) {
                    false
                } else {
                    oldSocketToCancel = activeWebSocket
                    activeWebSocket = null
                    activeListener = listener
                    connection.begin(listener)
                    true
                }
            }
            if (!prepared) return WsSessionOutcome.STOPPED_BY_CLIENT
            oldSocketToCancel?.cancel()

            val ws = httpClient.newWebSocket(request, listener)
            val shouldCancel = synchronized(lock) {
                if (!running.get()) {
                    if (activeWebSocket === ws) activeWebSocket = null
                    if (activeListener === listener) activeListener = null
                    true
                } else {
                    if (activeWebSocket == null && activeListener === listener) {
                        activeWebSocket = ws
                    }
                    false
                }
            }
            if (shouldCancel) {
                ws.cancel()
                return WsSessionOutcome.STOPPED_BY_CLIENT
            }

            val outcome = try {
                termination.await()
            } finally {
                connection.end(listener)
                clearActiveSocketIfMatches(ws, listener)
            }
            if (outcome == WsSessionOutcome.STOPPED_BY_CLIENT ||
                outcome == WsSessionOutcome.AUTH_REJECTED_601
            ) {
                return outcome
            }
            // Try next wsUrl if available before falling back to mobile HTTP feed
        }
        return WsSessionOutcome.FALLBACK_TO_HTTP_FEED
    }

    private fun startWsHeartbeat(webSocket: WebSocket, intervalHolder: AtomicLong) {
        synchronized(lock) {
            val currentScope = scope ?: return
            if (!running.get() || webSocket !== activeWebSocket) return
            heartbeatJob?.cancel()
            heartbeatJob = currentScope.launch {
                while (isActive && running.get()) {
                    val waitMs = intervalHolder.get()
                        .coerceIn(
                            KuaishouDanmakuCodec.MIN_HEARTBEAT_INTERVAL_MS,
                            KuaishouDanmakuCodec.MAX_HEARTBEAT_INTERVAL_MS
                        )
                    delay(waitMs)
                    val stillCurrent = synchronized(lock) {
                        running.get() && webSocket === activeWebSocket
                    }
                    if (!stillCurrent) break
                    val frame = KuaishouDanmakuCodec.encodeHeartbeatFrame().toByteString()
                    if (!webSocket.send(frame)) break
                }
            }
        }
    }

    private fun clearActiveSocketIfMatches(
        webSocket: WebSocket,
        listener: WebSocketListener
    ): Boolean = synchronized(lock) {
        val isCurrent = (activeWebSocket === webSocket) ||
            (activeWebSocket == null && activeListener === listener)
        if (!isCurrent) return@synchronized false
        activeWebSocket = null
        activeListener = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        true
    }

    // -------------------------------------------------------------------------
    // Engine B: Guest & Universal Fallback — Mobile Incremental HTTP Feed
    // -------------------------------------------------------------------------

    private suspend fun runMobileHttpFeedEngine(liveStreamId: String) {
        val owner = currentCoroutineContext()[Job] ?: return
        var cursor = ""
        var hasEmittedConnected = false
        var consecutiveFailures = 0

        while (currentCoroutineContext().isActive && running.get()) {
            val batch = try {
                fetchMobileFeedBatch(liveStreamId = liveStreamId, cursor = cursor)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (!running.get() || !currentCoroutineContext().isActive) return
                connection.end(owner)
                hasEmittedConnected = false
                consecutiveFailures++
                if (consecutiveFailures == 1 || consecutiveFailures % 4 == 0) {
                    _events.tryEmit(
                        DanmakuEvent.Error("快手弹幕轮询异常: ${err.message ?: err::class.simpleName}")
                    )
                }
                val shift = (consecutiveFailures - 1).coerceIn(0, 3)
                val backoffMs = (1_000L shl shift)
                delay(backoffMs)
                continue
            }

            if (!running.get() || !currentCoroutineContext().isActive) return
            consecutiveFailures = 0

            if (!hasEmittedConnected) {
                synchronized(lock) {
                    if (!running.get() || mainJob !== owner) return
                    connection.begin(owner)
                    connection.connected(owner)
                }
                hasEmittedConnected = true
                if ((batch.watchingCount ?: 0L) <= 0L && room.viewerCount > 0L) {
                    _events.tryEmit(DanmakuEvent.Popularity(room.viewerCount))
                }
            }

            batch.watchingCount?.takeIf { it > 0L }?.let { viewers ->
                _events.tryEmit(DanmakuEvent.Popularity(viewers))
            }

            for (item in batch.comments) {
                if (!dedupRing.tryAdd(item.dedupKey)) continue
                _events.tryEmit(
                    DanmakuEvent.Message(
                        DanmakuMessage(
                            id = KuaishouDanmakuCodec.nextDanmakuMessageId(),
                            platform = Platform.KUAISHOU,
                            userName = item.userName,
                            content = item.content,
                            colorRgb = KuaishouDanmakuCodec.DEFAULT_DANMAKU_COLOR_RGB,
                            type = DanmakuType.SCROLL,
                            timestampMs = item.timestampMs
                        )
                    )
                )
            }

            if (batch.cursor.isNotBlank()) {
                cursor = batch.cursor
            }

            val sleepMs = batch.pullCycleSeconds.coerceIn(1, 10) * 1_000L
            delay(sleepMs)
        }
    }

    private suspend fun fetchMobileFeedBatch(
        liveStreamId: String,
        cursor: String
    ): MobileFeedBatch {
        var lastError: Throwable? = null
        for (endpoint in mobileFeedEndpoints) {
            val baseHttpUrl = endpoint.toHttpUrlOrNull() ?: continue
            val urlBuilder = baseHttpUrl.newBuilder()
                .addQueryParameter("liveStreamId", liveStreamId)
            if (cursor.isNotEmpty()) {
                urlBuilder.addQueryParameter("cursor", cursor)
            }

            val request = Request.Builder()
                .url(urlBuilder.build())
                .get()
                .header("User-Agent", KuaishouCookieHelper.KUAISHOU_MOBILE_UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", MOBILE_FEED_REFERER)
                .build()

            try {
                val rawBody = withContext(Dispatchers.IO) {
                    httpClient.newCall(request).useCancellable { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("HTTP ${resp.code} from $endpoint")
                        }
                        resp.body.readUtf8Limited(MAX_DANMAKU_HTTP_BYTES, "快手移动端弹幕响应")
                    }
                }
                return parseMobileFeedBatch(rawBody)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IOException("快手移动端弹幕接口不可用")
    }

    internal data class WsBootstrapInfo(
        val token: String,
        val wsUrls: List<String>
    )

    internal data class MobileCommentEntry(
        val dedupKey: String,
        val userName: String,
        val content: String,
        val timestampMs: Long
    )

    internal data class MobileFeedBatch(
        val cursor: String,
        val pullCycleSeconds: Int,
        val watchingCount: Long?,
        val comments: List<MobileCommentEntry>
    )

    companion object {
        const val PRIMARY_MOBILE_FEED_URL = "https://livev.m.chenzhongtech.com/wap/live/feed"
        const val FALLBACK_MOBILE_FEED_URL = "https://m.gifshow.com/wap/live/feed"
        private const val MOBILE_FEED_REFERER = "https://livev.m.chenzhongtech.com/"
        private const val DEDUP_RING_CAPACITY = 256
        private const val DEFAULT_PULL_CYCLE_SEC = 3
        private const val MAX_DANMAKU_HTTP_BYTES = 2 * 1024 * 1024
        private const val WS_ERROR_CODE_TOKEN_INVALID = 601
        private const val DEFAULT_RESOLVE_RETRY_BASE_DELAY_MS = 2_000L
        private const val MAX_RESOLVE_RETRY_DELAY_MS = 30_000L

        private const val MIN_VALID_EPOCH_MS = 946_684_800_000L // 2000-01-01
        private const val MAX_VALID_EPOCH_MS = 4_102_444_800_000L // 2100-01-01

        val DEFAULT_MOBILE_FEED_ENDPOINTS = listOf(
            PRIMARY_MOBILE_FEED_URL,
            FALLBACK_MOBILE_FEED_URL
        )

        internal fun parseWebSocketInfoJson(rawText: String): WsBootstrapInfo? {
            val elem = KuaishouInitialStateParser.unwrapDoubleEncodedJson(rawText)
            val root = elem as? JsonObject ?: return null
            val data = root.objectOrNull("data") ?: root
            val result = data.intOrNull("result") ?: 1
            val token = data.stringOrEmpty("token").trim()
            if (result != 1 || token.isEmpty()) return null

            val urlsArray: JsonArray? = data.arrayOrNull("websocketUrls")
                ?: data.arrayOrNull("webSocketAddresses")
            val urls = urlsArray
                ?.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                ?.filter { it.startsWith("wss://", true) || it.startsWith("ws://", true) }
                .orEmpty()
            if (urls.isEmpty()) return null
            return WsBootstrapInfo(token = token, wsUrls = urls)
        }

        /**
         * Unwraps double-encoded `/wap/live/feed` JSON and extracts comments + audience count,
         * skipping individual malformed items without failing the poll batch.
         */
        internal fun parseMobileFeedBatch(
            rawBody: String,
            nowMs: Long = System.currentTimeMillis()
        ): MobileFeedBatch {
            val unwrapped = KuaishouInitialStateParser.unwrapDoubleEncodedJson(rawBody)
            val outerObj = unwrapped as? JsonObject
                ?: throw IOException("快手弹幕响应不是有效 JSON 对象")
            // Some mobile endpoints put the status on the envelope and the feed under data.
            // Prefer an explicit flat feed (including an empty one) when both shapes are present.
            val payloadObj = if ("liveStreamFeeds" in outerObj) {
                outerObj
            } else {
                outerObj.objectOrNull("data") ?: outerObj
            }
            val outerResult = outerObj.intOrNull("result")
            val result = if (outerResult != null && outerResult != 1) {
                outerResult
            } else {
                payloadObj.intOrNull("result") ?: outerResult ?: -1
            }
            if (result != 1) {
                val errMsg = outerObj.stringOrEmpty("error_msg")
                    .ifBlank { payloadObj.stringOrEmpty("error_msg") }
                    .ifBlank { "快手弹幕接口返回 result=$result" }
                throw IOException(errMsg)
            }

            val cursor = payloadObj.stringOrEmpty("cursor").trim()
                .ifBlank { outerObj.stringOrEmpty("cursor").trim() }
            val pullCycle = (payloadObj.intOrNull("pullCycleSeconds")
                ?: outerObj.intOrNull("pullCycleSeconds") ?: DEFAULT_PULL_CYCLE_SEC)
                .coerceIn(1, 10)
            val watchingRaw = payloadObj.stringOrEmpty("currentWatchingCount").trim()
                .ifBlank { outerObj.stringOrEmpty("currentWatchingCount").trim() }
            val watchingCount = if (watchingRaw.isNotEmpty()) {
                KuaishouInitialStateParser.parseViewerCount(watchingRaw)
            } else {
                null
            }

            val feedsArray = payloadObj.arrayOrNull("liveStreamFeeds")
            val comments = ArrayList<MobileCommentEntry>(feedsArray?.size ?: 0)
            if (feedsArray != null) {
                for (feedElem in feedsArray) {
                    val item = feedElem as? JsonObject ?: continue
                    val entry = runCatching {
                        val type = item.stringOrEmpty("type").trim()
                        if (!type.equals("comment", ignoreCase = true)) {
                            return@runCatching null
                        }
                        val content = item.stringOrEmpty("content").trim()
                        if (content.isEmpty()) {
                            return@runCatching null
                        }
                        val author = item.objectOrNull("author")
                        val userName = author?.stringOrEmpty("userName")?.trim().orEmpty()
                            .ifEmpty { KuaishouDanmakuCodec.DEFAULT_USER_NAME }
                        val userId = author?.stringOrEmpty("userId")?.trim().orEmpty()
                            .ifEmpty { author?.stringOrEmpty("principalId")?.trim().orEmpty() }
                        val rawId = item.stringOrEmpty("id").trim()
                        val rawTime = item.longOrNull("time")
                        val rawTimeKey = item.stringOrEmpty("time").trim()
                        val safeTimeMs = if (rawTime != null && rawTime in MIN_VALID_EPOCH_MS..MAX_VALID_EPOCH_MS) {
                            rawTime
                        } else {
                            nowMs
                        }
                        val dedupKey = if (rawId.isNotEmpty()) {
                            "wap:$rawId"
                        } else {
                            "wap:$userId\u0000$userName\u0000$rawTimeKey\u0000$content"
                        }
                        MobileCommentEntry(
                            dedupKey = dedupKey,
                            userName = userName,
                            content = content,
                            timestampMs = safeTimeMs
                        )
                    }.getOrNull()
                    if (entry != null) {
                        comments.add(entry)
                    }
                }
            }

            return MobileFeedBatch(
                cursor = cursor,
                pullCycleSeconds = pullCycle,
                watchingCount = watchingCount,
                comments = comments
            )
        }
    }
}
