package io.github.kasuganobot.stream.platform.bilibili

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.atomic.AtomicBoolean

class BilibiliDanmakuClient(
    private val room: LiveRoom,
    private val extractor: BilibiliExtractor,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient
) : DanmakuClient {

    private var scope: CoroutineScope? = null
    private val _events = MutableSharedFlow<DanmakuEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<DanmakuEvent> = _events.asSharedFlow()

    private val running = AtomicBoolean(false)
    private val lock = Any()

    private var supervisorJob: Job? = null
    private var activeWebSocket: WebSocket? = null
    private var activeListener: WebSocketListener? = null

    internal val isScopeActiveForTest: Boolean
        get() = synchronized(lock) { scope?.isActive == true }

    override fun connect() {
        synchronized(lock) {
            if (!running.compareAndSet(false, true)) return
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = clientScope
            supervisorJob = clientScope.launch {
                runReconnectLoop(clientScope)
            }
        }
    }

    override fun disconnect() {
        val wasRunning: Boolean
        val oldJob: Job?
        val oldScope: CoroutineScope?
        val wsToClose: WebSocket?
        synchronized(lock) {
            wasRunning = running.getAndSet(false)
            oldJob = supervisorJob
            oldScope = scope
            wsToClose = activeWebSocket
            supervisorJob = null
            scope = null
            activeWebSocket = null
            activeListener = null
        }
        try {
            wsToClose?.close(1000, "Client disconnect")
        } catch (_: Throwable) {
        }
        oldJob?.cancel()
        oldScope?.cancel()
        if (wasRunning) {
            _events.tryEmit(DanmakuEvent.Disconnected)
        }
    }

    private suspend fun runReconnectLoop(clientScope: CoroutineScope) {
        var backoffMs = INITIAL_BACKOFF_MS
        var forceGuestAfterWsReject = false
        while (running.get() && clientScope.isActive) {
            val attemptStartedAt = System.currentTimeMillis()
            try {
                val realRoomId = resolveRealRoomId()
                val danmuServer = extractor.fetchDanmuServerInfo(realRoomId.toString())
                val useGuest =
                    danmuServer.usedGuestFallback ||
                        extractor.isAuthMarkedExpired() ||
                        forceGuestAfterWsReject
                // Force uid = 0L when getDanmuInfo fell back to guest token or auth is marked expired
                // so broadcastlv never drops WS for uid/token mismatch.
                val uid = if (useGuest) 0L else extractor.getLoggedInUid()
                val buvid = extractor.getEffectiveBuvid3()
                val cookieHeader = if (useGuest) {
                    extractor.getGuestCookieHeader()
                } else {
                    extractor.getEffectiveCookieHeader()
                }

                var connectedAnyHost = false
                for (host in danmuServer.hosts) {
                    if (!running.get()) return
                    val sessionStart = System.currentTimeMillis()
                    val cleanExit = connectSingleHost(
                        host = host,
                        realRoomId = realRoomId,
                        uid = uid,
                        buvid = buvid,
                        token = danmuServer.token,
                        cookieHeader = cookieHeader,
                        onAuthenticatedWsRejected = {
                            if (!useGuest && uid > 0L) {
                                forceGuestAfterWsReject = true
                                extractor.notifySessionExpiredAnomalyIfLoggedIn()
                            }
                        }
                    )
                    if (!running.get() || cleanExit) return

                    if (System.currentTimeMillis() - sessionStart >= STABLE_SESSION_THRESHOLD_MS) {
                        connectedAnyHost = true
                        backoffMs = INITIAL_BACKOFF_MS
                        break
                    }
                }

                if (!connectedAnyHost && System.currentTimeMillis() - attemptStartedAt >= STABLE_SESSION_THRESHOLD_MS) {
                    backoffMs = INITIAL_BACKOFF_MS
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!running.get()) return
                _events.tryEmit(DanmakuEvent.Error(e.message ?: "弹幕连接异常"))
            }

            if (!running.get()) return
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    internal suspend fun resolveRealRoomId(): Long {
        val candidate = BilibiliJson.normalizeRoomId(room.realRoomId.ifBlank { room.roomId })
        val numeric = candidate.toLongOrNull()
        if (numeric != null && numeric > 0L) {
            if (room.extraData.containsKey("uid") || (candidate.length > 4 && room.realRoomId.isNotBlank())) {
                return numeric
            }
        }
        val lookupKey = candidate.ifEmpty { BilibiliJson.normalizeRoomId(room.roomId) }
        extractor.getCachedRealRoomId(lookupKey)?.toLongOrNull()?.takeIf { it > 0L }?.let { cached ->
            return cached
        }
        val detail = extractor.getRoomDetail(lookupKey.ifEmpty { room.roomId }).getOrNull()
        return detail?.realRoomId?.toLongOrNull()
            ?: numeric
            ?: throw IllegalArgumentException("无效的 Bilibili 房间号: ${room.roomId}")
    }

    private suspend fun connectSingleHost(
        host: String,
        realRoomId: Long,
        uid: Long,
        buvid: String,
        token: String,
        cookieHeader: String,
        onAuthenticatedWsRejected: () -> Unit = {}
    ): Boolean = coroutineScope {
        val closedDeferred = CompletableDeferred<Throwable?>()
        val openedDeferred = CompletableDeferred<WebSocket>()
        val outboundCookie = BilibiliCookieHelper.sanitizeOutboundCookieHeader(cookieHeader)

        val requestBuilder = Request.Builder()
            .url("wss://$host/sub")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", "https://live.bilibili.com")
            .header("Referer", "https://live.bilibili.com/$realRoomId")
        if (outboundCookie.isNotBlank()) {
            requestBuilder.header("Cookie", outboundCookie)
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val accepted = synchronized(lock) {
                    if (!running.get()) {
                        false
                    } else if (webSocket === activeWebSocket) {
                        true
                    } else if (activeWebSocket == null && activeListener === this) {
                        activeWebSocket = webSocket
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    webSocket.close(1000, "Stopped")
                    closedDeferred.complete(null)
                    return
                }
                sendAuthPacket(
                    webSocket = webSocket,
                    uid = uid,
                    realRoomId = realRoomId,
                    token = token,
                    buvid = buvid
                )
                openedDeferred.complete(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val isCurrent = synchronized(lock) {
                    running.get() && (webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this))
                }
                if (!isCurrent) return
                try {
                    val packets = BilibiliDanmakuCodec.unpackPackets(bytes.toByteArray())
                    for (pkt in packets) {
                        val event = BilibiliDanmakuCodec.decodePacketToEvent(pkt) ?: continue
                        _events.tryEmit(event)
                        if (event is DanmakuEvent.Error && pkt.operation == BilibiliDanmakuCodec.OP_AUTH_REPLY) {
                            onAuthenticatedWsRejected()
                            webSocket.close(1008, "Auth rejected")
                        }
                    }
                } catch (e: Exception) {
                    _events.tryEmit(DanmakuEvent.Error("弹幕解包失败: ${e.message}"))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val isCurrent = synchronized(lock) {
                    running.get() && (webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this))
                }
                if (!isCurrent) return
                BilibiliDanmakuCodec.parseCommandJson(text)?.let { msg ->
                    _events.tryEmit(DanmakuEvent.Message(msg))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val isCurrent = synchronized(lock) {
                    val match = (webSocket === activeWebSocket) || (activeWebSocket == null && activeListener === this)
                    if (match) {
                        activeWebSocket = null
                        activeListener = null
                    }
                    match
                }
                if (!isCurrent) return
                closedDeferred.complete(
                    if (!running.get() || code == 1000) null
                    else IllegalStateException("WebSocket closed ($code: $reason)")
                )
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val isCurrent = synchronized(lock) {
                    val match = (webSocket === activeWebSocket) || (activeWebSocket == null && activeListener === this)
                    if (match) {
                        activeWebSocket = null
                        activeListener = null
                    }
                    match
                }
                if (!isCurrent) return
                closedDeferred.complete(t)
            }
        }

        val heartbeatJob = launch {
            val ws = openedDeferred.await()
            // Send initial heartbeat immediately after auth join so server pushes popularity right away
            delay(150L)
            while (isActive && running.get()) {
                val stillCurrent = synchronized(lock) {
                    running.get() && ws === activeWebSocket
                }
                if (!stillCurrent) break
                val hb = BilibiliDanmakuCodec.encodeHeartbeatPacket().toByteString()
                if (!ws.send(hb)) {
                    break
                }
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }

        val ws: WebSocket? = synchronized(lock) {
            if (!running.get() || scope == null) {
                null
            } else {
                val prev = activeWebSocket
                activeWebSocket = null
                activeListener = listener
                prev?.cancel()
                val created = httpClient.newWebSocket(requestBuilder.build(), listener)
                if (running.get() && activeListener === listener) {
                    activeWebSocket = created
                } else if (!running.get()) {
                    created.cancel()
                }
                created
            }
        }

        if (ws == null) {
            heartbeatJob.cancel()
            return@coroutineScope true
        }

        try {
            val failure = closedDeferred.await()
            !running.get() && failure == null
        } finally {
            heartbeatJob.cancel()
            synchronized(lock) {
                if (activeWebSocket === ws) {
                    activeWebSocket = null
                }
                if (activeListener === listener) {
                    activeListener = null
                }
            }
            ws.cancel()
        }
    }

    private fun sendAuthPacket(
        webSocket: WebSocket,
        uid: Long,
        realRoomId: Long,
        token: String,
        buvid: String
    ) {
        val joinBytes = BilibiliDanmakuCodec.encodeJoinPacket(
            uid = uid,
            realRoomId = realRoomId,
            token = token,
            buvid = buvid,
            protover = BilibiliDanmakuCodec.PROTO_VER_BROTLI
        )
        webSocket.send(joinBytes.toByteString())
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS: Long = 30_000L
        private const val INITIAL_BACKOFF_MS: Long = 1_000L
        private const val MAX_BACKOFF_MS: Long = 30_000L
        private const val STABLE_SESSION_THRESHOLD_MS: Long = 10_000L
    }
}
