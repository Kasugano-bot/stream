package io.github.kasuganobot.stream.platform.huya

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readBytesLimited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.DanmakuSendCapableClient
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Huya Live Tars binary WebSocket Danmaku client (`wss://cdnws.api.huya.com`).
 *
 * Subscribes using 64-bit `lChannelId` via both `WSUserInfo` (`cmdType = 1`) and topic group
 * registration (`cmdType = 16`, `live:<lChannelId>` & `chat:<lChannelId>`), decoding live chat
 * messages (`uri == 1400L`) and online popularity (`uri == 8006L`) with a 60-second Tars heartbeat.
 */
class HuyaDanmakuClient internal constructor(
    private val room: LiveRoom,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val wsUrl: String = WS_DANMAKU_URL,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val baseReconnectDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
    private val roomResolver: (suspend (String) -> HuyaExtractor.HuyaRoomSnapshot)? = null,
    private val authStore: PlatformAuthStore? = null,
    private val sendAckTimeoutMs: Long = WUP_SEND_RESPONSE_TIMEOUT_MS
) : DanmakuSendCapableClient {

    constructor(
        room: LiveRoom,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient,
        authStore: PlatformAuthStore? = null
    ) : this(
        room = room,
        httpClient = httpClient,
        wsUrl = WS_DANMAKU_URL,
        heartbeatIntervalMs = DEFAULT_HEARTBEAT_INTERVAL_MS,
        baseReconnectDelayMs = DEFAULT_RECONNECT_BASE_DELAY_MS,
        roomResolver = { roomId -> HuyaExtractor(authStore = authStore, httpClient = httpClient).fetchRoomSnapshot(roomId) },
        authStore = authStore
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

    private var activeWebSocket: WebSocket? = null
    private var activeListener: WebSocketListener? = null
    private var activeSubIds: SubscriptionIds? = null
    private var connectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt: Int = 0
    private sealed interface PendingWupOutcome {
        data class Response(val packet: HuyaTarsCodec.TupDecodedPacket) : PendingWupOutcome
        data class Disconnected(val reason: String) : PendingWupOutcome
    }

    private val pendingWupRequests = ConcurrentHashMap<Int, CompletableDeferred<PendingWupOutcome>>()
    private val wupRequestIdGenerator = AtomicInteger(100)

    private fun drainPendingWupRequestsLocked(): List<CompletableDeferred<PendingWupOutcome>> {
        if (pendingWupRequests.isEmpty()) return emptyList()
        val drained = ArrayList<CompletableDeferred<PendingWupOutcome>>(pendingWupRequests.size)
        val iterator = pendingWupRequests.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            drained.add(entry.value)
        }
        return drained
    }

    private fun completePendingWupAsDisconnected(
        drained: List<CompletableDeferred<PendingWupOutcome>>,
        reason: String
    ) {
        if (drained.isEmpty()) return
        val outcome = PendingWupOutcome.Disconnected(reason)
        for (deferred in drained) {
            deferred.complete(outcome)
        }
    }

    internal val isScopeActiveForTest: Boolean
        get() = synchronized(lock) { scope?.isActive == true }

    internal val pendingWupRequestCountForTest: Int
        get() = pendingWupRequests.size

    override fun connect() {
        synchronized(lock) {
            if (!running.compareAndSet(false, true)) return
            reconnectAttempt = 0
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = clientScope
            launchConnectionAttemptLocked(clientScope, delayMs = 0L)
        }
    }

    override fun disconnect() {
        val wasRunning: Boolean
        val socketToClose: WebSocket?
        val oldScope: CoroutineScope?
        val drainedPending: List<CompletableDeferred<PendingWupOutcome>>
        synchronized(lock) {
            wasRunning = running.getAndSet(false)
            connectJob?.cancel()
            connectJob = null
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            activeListener = null
            activeSubIds = null
            socketToClose = activeWebSocket
            activeWebSocket = null
            oldScope = scope
            scope = null
            drainedPending = drainPendingWupRequestsLocked()
        }
        completePendingWupAsDisconnected(drainedPending, "虎牙弹幕连接已主动关闭")
        try {
            socketToClose?.close(1000, "Client disconnect")
        } catch (_: Throwable) {
        }
        oldScope?.cancel()
        if (wasRunning) {
            _events.tryEmit(DanmakuEvent.Disconnected)
        }
    }

    private fun launchConnectionAttemptLocked(clientScope: CoroutineScope, delayMs: Long) {
        connectJob?.cancel()
        connectJob = clientScope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            if (!running.get()) return@launch

            val subIds = try {
                resolveSubscriptionIds()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (!running.get()) return@launch
                _events.tryEmit(
                    DanmakuEvent.Error("解析虎牙弹幕频道失败: ${err.message ?: "unknown"}")
                )
                scheduleReconnect()
                return@launch
            }

            if (!running.get()) return@launch
            openWebSocket(subIds)
        }
    }

    private suspend fun resolveSubscriptionIds(): SubscriptionIds {
        val extraCh = room.extraData["lChannelId"]?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
        val extraSubCh = room.extraData["lSubChannelId"]?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L
        val extraYyid = room.extraData["lYyid"]?.let { HuyaTarsCodec.parseFlexLong(it) } ?: 0L

        if (extraCh != 0L) {
            return SubscriptionIds(
                lChannelId = extraCh,
                lSubChannelId = if (extraSubCh != 0L) extraSubCh else extraCh,
                lYyid = if (extraYyid != 0L) extraYyid else extraCh,
                initialPopularity = room.viewerCount
            )
        }

        val targetId = room.realRoomId.ifBlank { room.roomId }
        val resolved = roomResolver?.invoke(targetId)
        if (resolved != null && resolved.lChannelId != 0L) {
            return SubscriptionIds(
                lChannelId = resolved.lChannelId,
                lSubChannelId = if (resolved.lSubChannelId != 0L) resolved.lSubChannelId else resolved.lChannelId,
                lYyid = if (resolved.lYyid != 0L) resolved.lYyid else resolved.lChannelId,
                initialPopularity = resolved.room.viewerCount.takeIf { it > 0L } ?: room.viewerCount
            )
        }

        val fallbackNumeric = targetId.toLongOrNull() ?: 0L
        if (fallbackNumeric == 0L) {
            throw IllegalStateException("无法获取虎牙直播间 lChannelId ($targetId)")
        }
        return SubscriptionIds(
            lChannelId = fallbackNumeric,
            lSubChannelId = fallbackNumeric,
            lYyid = fallbackNumeric,
            initialPopularity = room.viewerCount
        )
    }

    private fun openWebSocket(ids: SubscriptionIds) {
        val request = Request.Builder()
            .url(wsUrl)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", HuyaAntiCodeSigner.HUYA_WEB_ORIGIN)
            .build()

        val userInfoReg = encodeUserInfoRegisterCommand(
            ayyuid = ids.lYyid,
            lChannelId = ids.lChannelId,
            lSubChannelId = ids.lSubChannelId
        ).toByteString()
        val groupTopicReg = encodeTopicGroupRegisterCommand(
            lChannelId = ids.lChannelId
        ).toByteString()
        val rawCookie = authStore?.getCookie(Platform.HUYA).orEmpty()
        val sanitizedCookie = HuyaCookieHelper.sanitizeCookieHeader(rawCookie)
        val liveLaunchCmd = if (HuyaCookieHelper.hasAuthenticatedToken(sanitizedCookie)) {
            encodeLiveLaunchCommand(cookie = sanitizedCookie).toByteString()
        } else {
            null
        }

        val listener = object : WebSocketListener() {
            private val recentChatWindow = LinkedHashMap<String, Long>(128, 0.75f, true)

            private fun shouldEmitChatMessage(ev: DanmakuEvent.Message): Boolean {
                val msg = ev.message
                val key = "${msg.userName}\u0000${msg.content}\u0000${msg.colorRgb}"
                val now = System.nanoTime() / 1_000_000L
                synchronized(recentChatWindow) {
                    val lastSeen = recentChatWindow[key]
                    if (lastSeen != null && (now - lastSeen) in 0L..1_800L) {
                        return false
                    }
                    recentChatWindow[key] = now
                    if (recentChatWindow.size > 160) {
                        val eldestKey = recentChatWindow.entries.firstOrNull()?.key
                        if (eldestKey != null) recentChatWindow.remove(eldestKey)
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
                liveLaunchCmd?.let { webSocket.send(it) }
                webSocket.send(userInfoReg)
                webSocket.send(groupTopicReg)
                synchronized(lock) {
                    if (running.get() && webSocket === activeWebSocket) {
                        activeSubIds = ids
                    }
                }
                _events.tryEmit(DanmakuEvent.Connected)
                if (ids.initialPopularity > 0L) {
                    _events.tryEmit(DanmakuEvent.Popularity(ids.initialPopularity))
                }
                startHeartbeat(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val isCurrent = synchronized(lock) {
                    running.get() && (webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this))
                }
                if (!isCurrent) return
                val rawBytes = bytes.toByteArray()
                decodeWupResponseFrame(rawBytes)?.let { decoded ->
                    pendingWupRequests.remove(decoded.requestId)
                        ?.complete(PendingWupOutcome.Response(decoded))
                    return
                }
                val parsedEvents = decodeIncomingFrame(rawBytes)
                for (ev in parsedEvents) {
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
                val drainedPending: List<CompletableDeferred<PendingWupOutcome>>
                val shouldReconnect = synchronized(lock) {
                    val isCurrent = (webSocket === activeWebSocket) || (activeWebSocket == null && activeListener === this)
                    if (!isCurrent) return
                    activeWebSocket = null
                    activeListener = null
                    activeSubIds = null
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    drainedPending = drainPendingWupRequestsLocked()
                    running.get()
                }
                completePendingWupAsDisconnected(drainedPending, "虎牙弹幕连接已关闭 ($code)")
                if (shouldReconnect) {
                    _events.tryEmit(DanmakuEvent.Disconnected)
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val drainedPending: List<CompletableDeferred<PendingWupOutcome>>
                val shouldReconnect = synchronized(lock) {
                    val isCurrent = (webSocket === activeWebSocket) || (activeWebSocket == null && activeListener === this)
                    if (!isCurrent) return
                    activeWebSocket = null
                    activeListener = null
                    activeSubIds = null
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    drainedPending = drainPendingWupRequestsLocked()
                    running.get()
                }
                completePendingWupAsDisconnected(
                    drainedPending,
                    "虎牙弹幕连接异常: ${t.message ?: t::class.simpleName}"
                )
                if (shouldReconnect) {
                    _events.tryEmit(
                        DanmakuEvent.Error("虎牙弹幕连接异常: ${t.message ?: t::class.simpleName}")
                    )
                    scheduleReconnect()
                }
            }
        }

        val stalePending: List<CompletableDeferred<PendingWupOutcome>>
        synchronized(lock) {
            if (!running.get() || scope == null) return
            val oldWs = activeWebSocket
            activeWebSocket = null
            activeSubIds = null
            activeListener = listener
            stalePending = if (oldWs != null) drainPendingWupRequestsLocked() else emptyList()
            oldWs?.cancel()
            val ws = httpClient.newWebSocket(request, listener)
            if (running.get() && activeListener === listener) {
                activeWebSocket = ws
            } else if (!running.get()) {
                ws.cancel()
            }
        }
        completePendingWupAsDisconnected(stalePending, "虎牙弹幕连接已重置")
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

    private fun scheduleReconnect() {
        if (!running.get()) return
        synchronized(lock) {
            val currentScope = scope ?: return
            if (!running.get()) return
            reconnectJob?.cancel()
            val shift = reconnectAttempt.coerceAtMost(4)
            reconnectAttempt++
            val backoffMs = (baseReconnectDelayMs shl shift).coerceAtMost(MAX_RECONNECT_BACKOFF_MS)
            reconnectJob = currentScope.launch {
                delay(backoffMs)
                if (!running.get()) return@launch
                synchronized(lock) {
                    val activeScope = scope ?: return@launch
                    if (!running.get()) return@launch
                    launchConnectionAttemptLocked(activeScope, delayMs = 0L)
                }
            }
        }
    }

    override suspend fun sendDanmakuMessage(content: String): DanmakuSendResult {
        val auth = when (val prep = prepareSendMessageAuth(content, authStore)) {
            is PreparedSendMessageAuth.Blocked -> return prep.result
            is PreparedSendMessageAuth.Ready -> prep
        }

        val reqId = wupRequestIdGenerator.incrementAndGet()
        val deferred = CompletableDeferred<PendingWupOutcome>()
        val (ws, ids) = synchronized(lock) {
            val currentWs = activeWebSocket
            val currentIds = activeSubIds
            if (currentWs == null || currentIds == null) {
                null to null
            } else {
                pendingWupRequests[reqId] = deferred
                currentWs to currentIds
            }
        }
        if (ws == null || ids == null) {
            return DanmakuSendResult.NetworkError(
                message = "虎牙弹幕通道尚未连接，请稍后重试",
                canFallbackHttp = true
            )
        }

        val frameBytes = encodeSendMessageWsCommand(
            loginUid = auth.loginUid,
            guid = auth.guid,
            cookie = auth.sanitizedCookie,
            lChannelId = ids.lChannelId,
            lSubChannelId = ids.lSubChannelId,
            presenterUid = ids.lChannelId,
            content = auth.content,
            requestId = reqId
        )

        return try {
            val enqueued = ws.send(frameBytes.toByteString())
            if (!enqueued) {
                pendingWupRequests.remove(reqId, deferred)
                return DanmakuSendResult.NetworkError(
                    message = "虎牙弹幕连接已断开，请稍后重试",
                    canFallbackHttp = true
                )
            }
            val outcome = withTimeoutOrNull(sendAckTimeoutMs) {
                deferred.await()
            }
            when (outcome) {
                null -> DanmakuSendResult.DeliveryUncertain(
                    "弹幕已发出但等待确认超时，送达状态未知，请勿重复发送"
                )
                is PendingWupOutcome.Disconnected -> DanmakuSendResult.DeliveryUncertain(
                    "弹幕已发出但连接中断，送达状态未知，请勿重复发送"
                )
                is PendingWupOutcome.Response -> parseSendMessageWupResponse(
                    decoded = outcome.packet,
                    rawCookie = auth.rawCookie,
                    authStore = authStore,
                    expectedRequestId = reqId
                )
            }
        } finally {
            pendingWupRequests.remove(reqId, deferred)
        }
    }

    private data class SubscriptionIds(
        val lChannelId: Long,
        val lSubChannelId: Long,
        val lYyid: Long,
        val initialPopularity: Long
    )

    internal sealed interface PreparedSendMessageAuth {
        data class Blocked(val result: DanmakuSendResult) : PreparedSendMessageAuth
        data class Ready(
            val content: String,
            val rawCookie: String,
            val sanitizedCookie: String,
            val loginUid: Long,
            val guid: String
        ) : PreparedSendMessageAuth
    }

    companion object {
        const val WS_DANMAKU_URL = "wss://cdnws.api.huya.com"
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 60_000L
        internal const val DEFAULT_RECONNECT_BASE_DELAY_MS = 2_000L
        private const val MAX_RECONNECT_BACKOFF_MS = 30_000L

        const val CMD_REGISTER_USER_INFO = 1
        const val CMD_WUP_REQ = 3
        const val CMD_WUP_HEARTBEAT = 3
        const val CMD_WUP_RSP = 4
        const val CMD_S2C_MSG_PUSH = 7
        const val CMD_REGISTER_GROUP = 16
        const val CMD_S2C_MSG_PUSH_V2 = 22

        private const val HUYA_WS_UA = "webh5&2405291544&websocket"
        private const val WUP_SEND_RESPONSE_TIMEOUT_MS = 6_000L
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        internal const val UNCERTAIN_ACK_MESSAGE =
            "弹幕已提交但服务端未返回有效确认，送达状态未知，请勿重复发送"

        private class OneShotByteArrayRequestBody(
            private val bytes: ByteArray,
            private val contentType: MediaType
        ) : RequestBody() {
            private val consumed = AtomicBoolean(false)

            override fun contentType(): MediaType = contentType

            override fun contentLength(): Long = bytes.size.toLong()

            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                if (!consumed.compareAndSet(false, true)) {
                    throw IOException("One-shot Huya WUP sendMessage body cannot be replayed")
                }
                sink.write(bytes)
            }
        }

        private fun isCompleteTupFrame(framedBytes: ByteArray): Boolean {
            if (framedBytes.size <= 4) return false
            val declaredSize =
                ((framedBytes[0].toInt() and 0xFF) shl 24) or
                    ((framedBytes[1].toInt() and 0xFF) shl 16) or
                    ((framedBytes[2].toInt() and 0xFF) shl 8) or
                    (framedBytes[3].toInt() and 0xFF)
            return declaredSize in 5..framedBytes.size
        }

        const val URI_MESSAGE_NOTICE = 1400L
        const val URI_ONLINE_POPULARITY = 8006L

        internal fun prepareSendMessageAuth(
            content: String,
            authStore: PlatformAuthStore?
        ): PreparedSendMessageAuth {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) {
                return PreparedSendMessageAuth.Blocked(DanmakuSendResult.Rejected("弹幕内容不能为空"))
            }
            val rawCookie = authStore?.getCookie(Platform.HUYA).orEmpty()
            val sanitizedCookie = HuyaCookieHelper.sanitizeCookieHeader(rawCookie)
            if (!HuyaCookieHelper.hasAuthenticatedToken(sanitizedCookie)) {
                return PreparedSendMessageAuth.Blocked(
                    DanmakuSendResult.AuthRequired("请先登录虎牙账号后再发送弹幕")
                )
            }
            val loginUid = HuyaCookieHelper.extractLoginUid(sanitizedCookie)
            if (loginUid <= 0L) {
                return PreparedSendMessageAuth.Blocked(
                    DanmakuSendResult.AuthRequired("当前虎牙凭证缺少用户 UID (yyuid/udb_uid)，请重新登录")
                )
            }
            val guid = HuyaCookieHelper.extractGuid(sanitizedCookie).ifBlank {
                NetworkClientFactory.md5Hex("purestream-huya-$loginUid")
            }
            return PreparedSendMessageAuth.Ready(
                content = trimmed,
                rawCookie = rawCookie,
                sanitizedCookie = sanitizedCookie,
                loginUid = loginUid,
                guid = guid
            )
        }

        internal fun isProvablyPreSendFailure(
            t: Throwable,
            requestTransmitted: Boolean,
            connectFailedBeforeSend: Boolean = false
        ): Boolean {
            if (requestTransmitted) return false
            if (connectFailedBeforeSend) return true
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 8) {
                when (cur) {
                    is UnknownHostException,
                    is ConnectException,
                    is NoRouteToHostException,
                    is SSLHandshakeException,
                    is SSLPeerUnverifiedException -> return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        internal suspend fun executeHttpSendMessage(
            httpClient: OkHttpClient,
            auth: PreparedSendMessageAuth.Ready,
            lChannelId: Long,
            lSubChannelId: Long,
            requestId: Int,
            authStore: PlatformAuthStore?,
            endpoints: List<String> = listOf(HuyaAntiCodeSigner.WUP_URL, HuyaAntiCodeSigner.WUP_BACKUP_URL)
        ): DanmakuSendResult = withContext(Dispatchers.IO) {
            val wupBytes = encodeSendMessageWupBytes(
                loginUid = auth.loginUid,
                guid = auth.guid,
                cookie = auth.sanitizedCookie,
                lChannelId = lChannelId,
                lSubChannelId = lSubChannelId,
                presenterUid = lChannelId,
                content = auth.content,
                requestId = requestId
            )
            val wupClient = HuyaAntiCodeSigner.wupClientFor(httpClient)
            var lastError: Throwable? = null
            for (endpointUrl in endpoints) {
                currentCoroutineContext().ensureActive()
                val requestTransmitted = AtomicBoolean(false)
                val connectFailedBeforeSend = AtomicBoolean(false)
                val requestBody = OneShotByteArrayRequestBody(wupBytes, OCTET_STREAM_MEDIA_TYPE)
                val callClient = wupClient.newBuilder()
                    .retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .eventListener(
                        object : EventListener() {
                            override fun connectStart(
                                call: Call,
                                inetSocketAddress: InetSocketAddress,
                                proxy: Proxy
                            ) {
                                if (!requestTransmitted.get()) {
                                    connectFailedBeforeSend.set(false)
                                }
                            }

                            override fun connectFailed(
                                call: Call,
                                inetSocketAddress: InetSocketAddress,
                                proxy: Proxy,
                                protocol: Protocol?,
                                ioe: IOException
                            ) {
                                if (!requestTransmitted.get()) {
                                    connectFailedBeforeSend.set(true)
                                }
                            }

                            override fun requestHeadersStart(call: Call) {
                                requestTransmitted.set(true)
                                connectFailedBeforeSend.set(false)
                            }

                            override fun requestBodyStart(call: Call) {
                                requestTransmitted.set(true)
                                connectFailedBeforeSend.set(false)
                            }
                        }
                    )
                    .build()
                try {
                    val request = Request.Builder()
                        .url(endpointUrl)
                        .post(requestBody)
                        .header("User-Agent", HuyaAntiCodeSigner.HYSDK_UA)
                        .header("Origin", HuyaAntiCodeSigner.HUYA_WEB_ORIGIN)
                        .header("Referer", HuyaAntiCodeSigner.HUYA_WEB_REFERER)
                        .header("Accept", "*/*")
                        .header("Cookie", auth.sanitizedCookie)
                        .build()
                    val responseBytes = callClient.newCall(request).useCancellable { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("HTTP ${resp.code}")
                        }
                        resp.body.readBytesLimited(
                            HuyaAntiCodeSigner.MAX_WUP_RESPONSE_BYTES,
                            "Huya WUP sendMessage"
                        )
                    }
                    if (!isCompleteTupFrame(responseBytes)) {
                        return@withContext DanmakuSendResult.DeliveryUncertain(UNCERTAIN_ACK_MESSAGE)
                    }
                    val decoded = HuyaTarsCodec.decodeTupPacket(responseBytes)
                    return@withContext parseSendMessageWupResponse(
                        decoded = decoded,
                        rawCookie = auth.rawCookie,
                        authStore = authStore,
                        expectedRequestId = requestId
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (isProvablyPreSendFailure(
                            t = t,
                            requestTransmitted = requestTransmitted.get(),
                            connectFailedBeforeSend = connectFailedBeforeSend.get()
                        )
                    ) {
                        lastError = t
                        continue
                    }
                    return@withContext DanmakuSendResult.DeliveryUncertain(UNCERTAIN_ACK_MESSAGE)
                }
            }
            DanmakuSendResult.NetworkError("发送失败: ${lastError?.message ?: "网络异常"}")
        }

        private val messageIdGenerator = AtomicLong(1L)

        /**
         * Official Huya client Tars `onlineui.OnUserHeartBeat` binary command (`cmdType = 3`).
         */
        internal val HEARTBEAT_TARS_BYTES = byteArrayOf(
            0x00, 0x03, 0x1d, 0x00, 0x00, 0x69, 0x00, 0x00, 0x00, 0x69, 0x10, 0x03,
            0x2c, 0x3c, 0x4c, 0x56, 0x08, 0x6f, 0x6e, 0x6c, 0x69, 0x6e, 0x65, 0x75,
            0x69, 0x66, 0x0f, 0x4f, 0x6e, 0x55, 0x73, 0x65, 0x72, 0x48, 0x65, 0x61,
            0x72, 0x74, 0x42, 0x65, 0x61, 0x74, 0x7d, 0x00, 0x00, 0x3c, 0x08, 0x00,
            0x01, 0x06, 0x04, 0x74, 0x52, 0x65, 0x71, 0x1d, 0x00, 0x00, 0x2f, 0x0a,
            0x0a, 0x0c, 0x16, 0x00, 0x26, 0x00, 0x36, 0x07, 0x61, 0x64, 0x72, 0x5f,
            0x77, 0x61, 0x70, 0x46, 0x00, 0x0b, 0x12, 0x03, 0xae.toByte(), 0xf0.toByte(), 0x0f, 0x22,
            0x03, 0xae.toByte(), 0xf0.toByte(), 0x0f, 0x3c, 0x42, 0x6d, 0x52, 0x02, 0x60, 0x5c, 0x60,
            0x01, 0x7c, 0x82.toByte(), 0x00, 0x0b, 0xb0.toByte(), 0x1f, 0x9c.toByte(), 0xac.toByte(), 0x0b,
            0x8c.toByte(), 0x98.toByte(), 0x0c, 0xa8.toByte(), 0x0c
        )
        private val HEARTBEAT_BYTE_STRING: ByteString = HEARTBEAT_TARS_BYTES.toByteString()

        /**
         * Encodes `EWSCmd_RegisterReq` (`cmdType = 1`) wrapping `WSUserInfo`.
         */
        fun encodeUserInfoRegisterCommand(
            ayyuid: Long,
            lChannelId: Long,
            lSubChannelId: Long = lChannelId
        ): ByteArray {
            val wsUserInfo = HuyaTarsCodec.buildBytes { w ->
                w.writeLong(0, ayyuid) // lUid
                w.writeBoolean(1, true) // bAnonymous
                w.writeString(2, "") // sGuid
                w.writeString(3, "") // sToken
                w.writeLong(4, lChannelId) // lTid
                w.writeLong(5, lSubChannelId) // lSid
                w.writeLong(6, 0L) // lGroupId
                w.writeLong(7, 0L) // lGroupType
            }
            return HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, CMD_REGISTER_USER_INFO)
                cmd.writeBytes(1, wsUserInfo)
            }
        }

        /**
         * Encodes `EWSCmdC2S_RegisterGroupReq` (`cmdType = 16`) subscribing to
         * `live:<lChannelId>` and `chat:<lChannelId>`.
         */
        fun encodeTopicGroupRegisterCommand(lChannelId: Long): ByteArray {
            val topics = listOf("live:$lChannelId", "chat:$lChannelId")
            val regGroupReq = HuyaTarsCodec.buildBytes { w ->
                w.writeStringList(0, topics)
                w.writeString(1, "")
            }
            return HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, CMD_REGISTER_GROUP)
                cmd.writeBytes(1, regGroupReq)
            }
        }

        internal fun encodeLiveLaunchCommand(
            cookie: String,
            requestId: Int = 1
        ): ByteArray {
            val tReqBytes = HuyaTarsCodec.buildStructPayload(tag = 0) { req ->
                req.writeStruct(0) { userId ->
                    userId.writeLong(0, HuyaCookieHelper.extractLoginUid(cookie))
                    userId.writeString(1, HuyaCookieHelper.extractGuid(cookie))
                    userId.writeString(2, "")
                    userId.writeString(3, HUYA_WS_UA)
                    userId.writeString(4, cookie)
                    userId.writeInt(5, 0)
                    userId.writeString(6, "chrome")
                    userId.writeString(7, "")
                }
                req.writeStruct(1) { liveUb ->
                    liveUb.writeInt(0, 1) // eSource = WEB_HUYA
                }
                req.writeBoolean(2, true) // bSupportDomain
            }
            val wupBytes = HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "doLaunch",
                attributes = mapOf("tReq" to tReqBytes),
                requestId = requestId
            )
            return HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, CMD_WUP_REQ)
                cmd.writeBytes(1, wupBytes)
            }
        }

        /**
         * Encodes a TUP3 `liveui.sendMessage` (`SendMessageReq`) binary WUP payload.
         */
        internal fun encodeSendMessageWupBytes(
            loginUid: Long,
            guid: String,
            cookie: String,
            lChannelId: Long,
            lSubChannelId: Long,
            presenterUid: Long,
            content: String,
            requestId: Int = 1
        ): ByteArray {
            val tReqBytes = HuyaTarsCodec.buildStructPayload(tag = 0) { req ->
                req.writeStruct(0) { userId ->
                    userId.writeLong(0, loginUid) // lUid
                    userId.writeString(1, guid) // sGuid
                    userId.writeString(2, "") // sToken
                    userId.writeString(3, HUYA_WS_UA) // sHuYaUA
                    userId.writeString(4, cookie) // sCookie
                    userId.writeInt(5, 0) // iTokenType
                    userId.writeString(6, "chrome") // sDeviceInfo
                    userId.writeString(7, "") // sQIMEI
                }
                req.writeLong(1, lChannelId) // lTid
                req.writeLong(2, lSubChannelId) // lSid
                req.writeString(3, content) // sContent
                req.writeInt(4, 0) // iShowMode
                req.writeStruct(5) { format ->
                    format.writeInt(0, -1) // iFontColor
                    format.writeInt(1, 4) // iFontSize
                    format.writeInt(2, 0) // iPopupStyle
                    format.writeInt(3, -1) // iNickNameFontColor
                    format.writeInt(4, -1) // iDarkFontColor
                    format.writeInt(5, -1) // iDarkNickNameFontColor
                }
                req.writeStruct(6) { bullet ->
                    bullet.writeInt(0, -1) // iFontColor
                    bullet.writeInt(1, 4) // iFontSize
                    bullet.writeInt(2, 0) // iTextSpeed
                    bullet.writeInt(3, 1) // iTransitionType
                    bullet.writeInt(4, 0) // iPopupStyle
                    bullet.writeStruct(5) { border ->
                        border.writeInt(0, 0)
                        border.writeInt(1, 0)
                        border.writeInt(2, -1)
                        border.writeInt(3, 100)
                        border.writeInt(4, -1)
                        border.writeInt(5, 100)
                        border.writeString(6, "")
                        border.writeInt(7, -1)
                        border.writeInt(8, -1)
                    }
                    bullet.writeList(6, listOf(0)) { w, tag, v -> w.writeInt(tag, v) }
                    bullet.writeInt(7, 0) // iAvatarFlag
                    bullet.writeInt(8, -1) // iAvatarTerminalFlag
                }
                req.writeList(7, emptyList<Unit>()) { _, _, _ -> } // vAtSomeone
                req.writeLong(8, presenterUid) // lPid
                req.writeList(9, emptyList<Unit>()) { _, _, _ -> } // vTagInfo
                req.writeStruct(10) { sence ->
                    sence.writeInt(0, 0)
                    sence.writeLong(1, 0L)
                    sence.writeLong(2, 0L)
                }
                req.writeInt(11, 0) // iMessageMode
            }
            return HuyaTarsCodec.encodeTup3Request(
                servantName = "liveui",
                funcName = "sendMessage",
                attributes = mapOf("tReq" to tReqBytes),
                requestId = requestId
            )
        }

        internal fun encodeSendMessageWsCommand(
            loginUid: Long,
            guid: String,
            cookie: String,
            lChannelId: Long,
            lSubChannelId: Long,
            presenterUid: Long,
            content: String,
            requestId: Int = 1
        ): ByteArray {
            val wupBytes = encodeSendMessageWupBytes(
                loginUid = loginUid,
                guid = guid,
                cookie = cookie,
                lChannelId = lChannelId,
                lSubChannelId = lSubChannelId,
                presenterUid = presenterUid,
                content = content,
                requestId = requestId
            )
            return HuyaTarsCodec.buildBytes { cmd ->
                cmd.writeInt(0, CMD_WUP_REQ)
                cmd.writeBytes(1, wupBytes)
            }
        }

        internal fun decodeWupResponseFrame(data: ByteArray): HuyaTarsCodec.TupDecodedPacket? {
            if (data.isEmpty()) return null
            return runCatching {
                val outer = HuyaTarsCodec.Reader(data)
                if (outer.readInt(0, -1) != CMD_WUP_RSP) return null
                val vData = outer.readBytes(1) ?: return null
                if (!isCompleteTupFrame(vData)) return null
                HuyaTarsCodec.decodeTupPacket(vData)
            }.getOrNull()
        }

        private fun isTarsIntType(type: Int): Boolean =
            type == HuyaTarsCodec.TYPE_ZERO_TAG ||
                type == HuyaTarsCodec.TYPE_BYTE ||
                type == HuyaTarsCodec.TYPE_SHORT ||
                type == HuyaTarsCodec.TYPE_INT ||
                type == HuyaTarsCodec.TYPE_LONG

        private fun isTarsStringType(type: Int): Boolean =
            type == HuyaTarsCodec.TYPE_ZERO_TAG ||
                type == HuyaTarsCodec.TYPE_STRING1 ||
                type == HuyaTarsCodec.TYPE_STRING4

        private fun parseSendMessageTRsp(tRspBytes: ByteArray): Pair<Int, String>? {
            if (tRspBytes.isEmpty()) return null
            return runCatching {
                val outer = HuyaTarsCodec.Reader(tRspBytes)
                val firstHead = outer.peekHead() ?: return null
                if (firstHead.tag == 0 && firstHead.type == HuyaTarsCodec.TYPE_STRUCT_BEGIN) {
                    outer.readHead()
                    var status = 0
                    var toast = ""
                    var foundStructEnd = false
                    while (outer.hasRemaining()) {
                        val h = outer.peekHead() ?: return null
                        if (h.type == HuyaTarsCodec.TYPE_STRUCT_END) {
                            outer.readHead()
                            foundStructEnd = true
                            break
                        }
                        when (h.tag) {
                            0 -> {
                                if (!isTarsIntType(h.type)) return null
                                status = outer.readInt(0)
                            }
                            1 -> {
                                if (!isTarsStringType(h.type)) return null
                                val msg = outer.readString(1).trim()
                                if (msg.isNotEmpty()) toast = msg
                            }
                            2 -> {
                                if (!isTarsStringType(h.type)) return null
                                val msg = outer.readString(2).trim()
                                if (toast.isEmpty() && msg.isNotEmpty()) toast = msg
                            }
                            else -> {
                                val skipped = outer.readHead()
                                outer.skipField(skipped.type)
                            }
                        }
                    }
                    if (!foundStructEnd) return null
                    status to toast
                } else {
                    var hasStatusTag = false
                    var status = 0
                    var toast = ""
                    while (outer.hasRemaining()) {
                        val h = outer.peekHead() ?: return null
                        if (h.type == HuyaTarsCodec.TYPE_STRUCT_END) {
                            outer.readHead()
                            break
                        }
                        when (h.tag) {
                            0 -> {
                                if (!isTarsIntType(h.type)) return null
                                status = outer.readInt(0)
                                hasStatusTag = true
                            }
                            1 -> {
                                if (!isTarsStringType(h.type)) return null
                                val msg = outer.readString(1).trim()
                                if (msg.isNotEmpty()) toast = msg
                            }
                            2 -> {
                                if (!isTarsStringType(h.type)) return null
                                val msg = outer.readString(2).trim()
                                if (toast.isEmpty() && msg.isNotEmpty()) toast = msg
                            }
                            else -> {
                                val skipped = outer.readHead()
                                outer.skipField(skipped.type)
                            }
                        }
                    }
                    if (!hasStatusTag) return null
                    status to toast
                }
            }.getOrNull()
        }

        internal fun parseSendMessageWupResponse(
            decoded: HuyaTarsCodec.TupDecodedPacket,
            rawCookie: String,
            authStore: PlatformAuthStore?,
            expectedRequestId: Int? = null
        ): DanmakuSendResult {
            if (expectedRequestId != null && decoded.requestId != expectedRequestId) {
                return DanmakuSendResult.DeliveryUncertain(UNCERTAIN_ACK_MESSAGE)
            }
            if (decoded.funcName.isNotEmpty() && decoded.funcName != "sendMessage") {
                return DanmakuSendResult.DeliveryUncertain(UNCERTAIN_ACK_MESSAGE)
            }
            if (decoded.retCode != 0) {
                val desc = decoded.resultDesc.trim()
                return DanmakuSendResult.Rejected(
                    desc.ifBlank { "虎牙弹幕发送失败 (ret=${decoded.retCode})" }
                )
            }
            val tRspBytes = decoded.attributes["tRsp"]
                ?: decoded.attributes["SendMessageRsp"]
                ?: return DanmakuSendResult.DeliveryUncertain(UNCERTAIN_ACK_MESSAGE)

            val (status, toast) = parseSendMessageTRsp(tRspBytes)
                ?: return DanmakuSendResult.DeliveryUncertain(UNCERTAIN_ACK_MESSAGE)

            if (status == 0) {
                return DanmakuSendResult.Success()
            }
            val lowerToast = toast.lowercase(Locale.ROOT)
            if (status == -1 || status == 1001 || status == 401 ||
                toast.contains("登录") || lowerToast.contains("login") || lowerToast.contains("cookie")
            ) {
                if (rawCookie.isNotBlank()) {
                    authStore?.notifyAuthAnomaly(Platform.HUYA, rawCookie, "huya_send_danmaku_$status")
                }
                return DanmakuSendResult.AuthExpired(
                    toast.ifBlank { "虎牙登录状态已失效，请重新登录" }
                )
            }
            if (toast.contains("频繁") || toast.contains("过快") || toast.contains("稍后")) {
                return DanmakuSendResult.RateLimited(toast)
            }
            return DanmakuSendResult.Rejected(
                toast.ifBlank { "虎牙弹幕发送失败 (status=$status)" }
            )
        }

        /**
         * Decodes an incoming `WebSocketCommand` Tars frame into zero or more [DanmakuEvent]s.
         */
        fun decodeIncomingFrame(data: ByteArray): List<DanmakuEvent> {
            if (data.isEmpty()) return emptyList()
            return runCatching {
                val outer = HuyaTarsCodec.Reader(data)
                val cmdType = outer.readInt(0, -1)
                val vData = outer.readBytes(1) ?: return emptyList()

                when (cmdType) {
                    CMD_S2C_MSG_PUSH -> {
                        val push = HuyaTarsCodec.Reader(vData)
                        val uri = push.readLong(1, -1L)
                        val msgBytes = push.readBytes(2) ?: return emptyList()
                        listOfNotNull(decodePushPayload(uri, msgBytes))
                    }
                    CMD_S2C_MSG_PUSH_V2 -> {
                        val pushV2 = HuyaTarsCodec.Reader(vData)
                        pushV2.readList(1) { itemReader ->
                            itemReader.readStruct(0) { s ->
                                val uri = s.readLong(0, -1L)
                                val msgBytes = s.readBytes(1) ?: ByteArray(0)
                                uri to msgBytes
                            }
                        }.mapNotNull { pair ->
                            pair?.let { (uri, msgBytes) -> decodePushPayload(uri, msgBytes) }
                        }
                    }
                    else -> emptyList()
                }
            }.getOrDefault(emptyList())
        }

        internal fun decodePushPayload(uri: Long, msgBytes: ByteArray): DanmakuEvent? {
            if (msgBytes.isEmpty()) return null
            return when (uri) {
                URI_MESSAGE_NOTICE -> decodeChatMessageNotice(msgBytes)
                URI_ONLINE_POPULARITY -> {
                    val count = HuyaTarsCodec.Reader(msgBytes).readLong(0, 0L)
                    if (count > 0L) DanmakuEvent.Popularity(count) else null
                }
                else -> null
            }
        }

        private fun decodeChatMessageNotice(msgBytes: ByteArray): DanmakuEvent.Message? {
            val reader = HuyaTarsCodec.Reader(msgBytes)
            val nickName = reader.readStruct(0) { sender ->
                // HYSender: tag0=lUid, tag1=lImid, tag2=sNickName, tag3=iGender
                sender.readLong(0, 0L)
                sender.readLong(1, 0L)
                sender.readString(2, "")
            }.orEmpty().trim().ifEmpty { "虎牙用户" }

            val content = reader.readString(3, "").trim()
            if (content.isEmpty()) return null

            var rawColor = -1
            var transitionType = 1
            reader.readStruct(6) { bulletFormat ->
                rawColor = bulletFormat.readInt(0, -1)
                transitionType = bulletFormat.readInt(3, 1)
            }
            if (rawColor <= 0) {
                reader.readStruct(5) { contentFormat ->
                    val fallbackColor = contentFormat.readInt(0, -1)
                    if (fallbackColor > 0) {
                        rawColor = fallbackColor
                    }
                }
            }

            val colorRgb = normalizeHuyaFontColor(rawColor)
            val danmakuType = when (transitionType) {
                2 -> DanmakuType.TOP
                3 -> DanmakuType.BOTTOM
                else -> DanmakuType.SCROLL
            }

            val now = System.currentTimeMillis()
            return DanmakuEvent.Message(
                DanmakuMessage(
                    id = messageIdGenerator.getAndIncrement(),
                    platform = Platform.HUYA,
                    userName = nickName,
                    content = content,
                    colorRgb = colorRgb,
                    type = danmakuType,
                    timestampMs = now
                )
            )
        }

        internal fun normalizeHuyaFontColor(rawColor: Int): Int {
            if (rawColor <= 0) return 0xFFFFFF
            return rawColor and 0xFFFFFF
        }
    }
}
