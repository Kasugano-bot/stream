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
import kotlinx.coroutines.channels.BufferOverflow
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<DanmakuEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<DanmakuEvent> = _events.asSharedFlow()

    private val running = AtomicBoolean(false)

    @Volatile
    private var supervisorJob: Job? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null

    override fun connect() {
        if (!running.compareAndSet(false, true)) return
        supervisorJob = scope.launch {
            runReconnectLoop()
        }
    }

    override fun disconnect() {
        val wasRunning = running.getAndSet(false)
        supervisorJob?.cancel()
        supervisorJob = null
        val ws = activeWebSocket
        activeWebSocket = null
        ws?.close(1000, "Client disconnect")
        if (wasRunning) {
            _events.tryEmit(DanmakuEvent.Disconnected)
        }
    }

    private suspend fun runReconnectLoop() {
        var backoffMs = INITIAL_BACKOFF_MS
        while (running.get() && scope.isActive) {
            val attemptStartedAt = System.currentTimeMillis()
            try {
                val realRoomId = resolveRealRoomId()
                val danmuServer = extractor.fetchDanmuServerInfo(realRoomId.toString())
                val uid = extractor.getLoggedInUid()
                val buvid = extractor.getEffectiveBuvid3()
                val cookieHeader = extractor.getEffectiveCookieHeader()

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
                        cookieHeader = cookieHeader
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

    private suspend fun resolveRealRoomId(): Long {
        val candidate = BilibiliJson.normalizeRoomId(room.realRoomId.ifBlank { room.roomId })
        val numeric = candidate.toLongOrNull()
        if (numeric != null && candidate.length > 4 && room.realRoomId.isNotBlank()) {
            return numeric
        }
        val detail = extractor.getRoomDetail(candidate.ifEmpty { room.roomId }).getOrNull()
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
        cookieHeader: String
    ): Boolean {
        val closedDeferred = CompletableDeferred<Throwable?>()
        var heartbeatJob: Job? = null

        val requestBuilder = Request.Builder()
            .url("wss://$host/sub")
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", "https://live.bilibili.com")
            .header("Referer", "https://live.bilibili.com/$realRoomId")
        if (cookieHeader.isNotBlank()) {
            requestBuilder.header("Cookie", cookieHeader)
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!running.get()) {
                    webSocket.close(1000, "Stopped")
                    closedDeferred.complete(null)
                    return
                }
                val joinBytes = BilibiliDanmakuCodec.encodeJoinPacket(
                    uid = uid,
                    realRoomId = realRoomId,
                    token = token,
                    buvid = buvid,
                    protover = BilibiliDanmakuCodec.PROTO_VER_BROTLI
                )
                webSocket.send(joinBytes.toByteString())

                heartbeatJob = scope.launch {
                    // Send initial heartbeat immediately after auth join so server pushes popularity right away
                    delay(150L)
                    while (isActive && running.get()) {
                        val hb = BilibiliDanmakuCodec.encodeHeartbeatPacket().toByteString()
                        if (!webSocket.send(hb)) {
                            break
                        }
                        delay(HEARTBEAT_INTERVAL_MS)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!running.get()) return
                try {
                    val packets = BilibiliDanmakuCodec.unpackPackets(bytes.toByteArray())
                    for (pkt in packets) {
                        val event = BilibiliDanmakuCodec.decodePacketToEvent(pkt) ?: continue
                        _events.tryEmit(event)
                        if (event is DanmakuEvent.Error && pkt.operation == BilibiliDanmakuCodec.OP_AUTH_REPLY) {
                            webSocket.close(1008, "Auth rejected")
                        }
                    }
                } catch (e: Exception) {
                    _events.tryEmit(DanmakuEvent.Error("弹幕解包失败: ${e.message}"))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!running.get()) return
                BilibiliDanmakuCodec.parseCommandJson(text)?.let { msg ->
                    _events.tryEmit(DanmakuEvent.Message(msg))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                heartbeatJob?.cancel()
                closedDeferred.complete(
                    if (!running.get() || code == 1000) null
                    else IllegalStateException("WebSocket closed ($code: $reason)")
                )
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                heartbeatJob?.cancel()
                closedDeferred.complete(t)
            }
        }

        val ws = httpClient.newWebSocket(requestBuilder.build(), listener)
        activeWebSocket = ws
        return try {
            val failure = closedDeferred.await()
            !running.get() && failure == null
        } finally {
            heartbeatJob?.cancel()
            if (activeWebSocket === ws) {
                activeWebSocket = null
            }
            ws.cancel()
        }
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS: Long = 30_000L
        private const val INITIAL_BACKOFF_MS: Long = 1_000L
        private const val MAX_BACKOFF_MS: Long = 30_000L
        private const val STABLE_SESSION_THRESHOLD_MS: Long = 10_000L
    }
}
