package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Late-2026 Douyu Raw-TCP STT Danmaku Client (`danmuproxy.douyu.com:8601..8603`)
 * with WebSocket fallback (`wss://danmuproxy.douyu.com:8506/`) when TCP ports are blocked.
 *
 * Always connects using the resolved `realRoomId` (never `ownerUID` or vanity alias).
 */
class DouyuDanmakuClient(
    val realRoomId: String,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val tcpEndpoints: List<Pair<String, Int>> = DEFAULT_TCP_ENDPOINTS,
    private val wsFallbackUrl: String? = DEFAULT_WS_FALLBACK_URL,
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS
) : DanmakuClient {

    constructor(
        room: LiveRoom,
        httpClient: OkHttpClient = NetworkClientFactory.apiClient
    ) : this(
        realRoomId = room.realRoomId.trim().ifEmpty { room.roomId.trim() },
        httpClient = httpClient
    )

    private val running = AtomicBoolean(false)
    private val messageIdGenerator = AtomicLong(0L)
    private val stateLock = Any()

    private var scope: CoroutineScope? = null
    private var connectionJob: Job? = null

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null

    private val eventsFlow = MutableSharedFlow<DanmakuEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    override val events: Flow<DanmakuEvent> = eventsFlow.asSharedFlow()

    override fun connect() {
        val targetRoomId = realRoomId.trim()
        if (targetRoomId.isEmpty()) {
            eventsFlow.tryEmit(DanmakuEvent.Error("斗鱼弹幕连接缺少真实房间号 (realRoomId)"))
            return
        }

        synchronized(stateLock) {
            if (running.get()) return
            running.set(true)

            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = clientScope
            connectionJob = clientScope.launch {
                runConnectionSupervisor(targetRoomId)
            }
        }
    }

    override fun disconnect() {
        val wasRunning: Boolean
        val oldJob: Job?
        val oldScope: CoroutineScope?
        synchronized(stateLock) {
            wasRunning = running.getAndSet(false)
            oldJob = connectionJob
            oldScope = scope
            connectionJob = null
            scope = null
            closeActiveTransportsLocked()
        }
        oldJob?.cancel()
        oldScope?.coroutineContext?.get(Job)?.cancel()
        if (wasRunning) {
            eventsFlow.tryEmit(DanmakuEvent.Disconnected)
        }
    }

    private fun closeActiveTransportsLocked() {
        val sock = activeSocket
        activeSocket = null
        if (sock != null) {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }

        val ws = activeWebSocket
        activeWebSocket = null
        if (ws != null) {
            try {
                ws.cancel()
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun runConnectionSupervisor(targetRoomId: String) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (running.get()) {
            val sessionStartMs = System.currentTimeMillis()
            try {
                connectAndReadOnce(targetRoomId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!running.get()) break
                eventsFlow.tryEmit(
                    DanmakuEvent.Error("斗鱼弹幕连接中断: ${t.message ?: t::class.java.simpleName}")
                )
            }

            if (!running.get()) break
            val sessionDuration = System.currentTimeMillis() - sessionStartMs
            if (sessionDuration > STABLE_SESSION_RESET_MS) {
                backoffMs = INITIAL_BACKOFF_MS
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun connectAndReadOnce(targetRoomId: String) {
        var lastTcpError: Throwable? = null
        if (tcpEndpoints.isNotEmpty()) {
            val socket = tryDialTcpEndpoints { err -> lastTcpError = err }
            if (socket != null) {
                runTcpSession(socket, targetRoomId)
                return
            }
        }

        val fallbackUrl = wsFallbackUrl?.trim().orEmpty()
        if (fallbackUrl.isNotEmpty()) {
            runWebSocketFallbackSession(fallbackUrl, targetRoomId)
            return
        }

        throw lastTcpError ?: IOException("Unable to connect to any Douyu TCP danmaku endpoint")
    }

    private fun tryDialTcpEndpoints(onError: (Throwable) -> Unit): Socket? {
        for ((host, port) in tcpEndpoints) {
            val candidate = Socket()
            val published = synchronized(stateLock) {
                if (!running.get()) {
                    false
                } else {
                    val prev = activeSocket
                    activeSocket = candidate
                    if (prev != null && prev !== candidate) {
                        try {
                            prev.close()
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
            }
            if (!published) {
                try {
                    candidate.close()
                } catch (_: Throwable) {
                }
                return null
            }

            try {
                candidate.tcpNoDelay = true
                candidate.keepAlive = true
                candidate.soTimeout = READ_TIMEOUT_MS
                candidate.connect(InetSocketAddress(host, port), DIAL_TIMEOUT_MS)
                val stillActive = synchronized(stateLock) {
                    running.get() && activeSocket === candidate
                }
                if (!stillActive) {
                    try {
                        candidate.close()
                    } catch (_: Throwable) {
                    }
                    return null
                }
                return candidate
            } catch (t: Throwable) {
                synchronized(stateLock) {
                    if (activeSocket === candidate) {
                        activeSocket = null
                    }
                }
                try {
                    candidate.close()
                } catch (_: Throwable) {
                }
                if (!running.get()) return null
                onError(IOException("$host:$port -> ${t.message}", t))
            }
        }
        return null
    }

    private suspend fun runTcpSession(socket: Socket, targetRoomId: String) = coroutineScope {
        val writeLock = Any()
        val notifiedConnected = AtomicBoolean(false)
        try {
            val output = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)

            val escapedRid = DouyuSttCodec.escape(targetRoomId)
            val joinGroupStt = "type@=joingroup/rid@=$escapedRid/gid@=-9999/"
            writeSttSynchronized(output, writeLock, "type@=loginreq/roomid@=$escapedRid/")

            val heartbeatJob = launch {
                while (isActive && running.get()) {
                    delay(heartbeatIntervalMs)
                    if (!isActive || !running.get()) break
                    if (!notifiedConnected.get()) continue
                    try {
                        writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                    } catch (_: Throwable) {
                        try {
                            socket.close()
                        } catch (_: Throwable) {
                        }
                        break
                    }
                }
            }

            try {
                while (isActive && running.get()) {
                    val sttBody = DouyuSttCodec.readPacket(input) ?: break
                    handleSttPacket(
                        sttBody = sttBody,
                        onLoginSuccess = {
                            writeSttSynchronized(output, writeLock, joinGroupStt)
                            writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                            if (notifiedConnected.compareAndSet(false, true)) {
                                eventsFlow.tryEmit(DanmakuEvent.Connected)
                            }
                        },
                        replyHeartbeat = {
                            writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                        },
                        ensureConnectedEmitted = {
                            if (notifiedConnected.compareAndSet(false, true)) {
                                eventsFlow.tryEmit(DanmakuEvent.Connected)
                            }
                        }
                    )
                }
            } finally {
                heartbeatJob.cancel()
            }
        } finally {
            synchronized(stateLock) {
                if (activeSocket === socket) {
                    activeSocket = null
                }
            }
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun runWebSocketFallbackSession(
        wsUrl: String,
        targetRoomId: String
    ) = coroutineScope {
        val closedDeferred = CompletableDeferred<Throwable?>()
        val opened = AtomicBoolean(false)
        val notifiedConnected = AtomicBoolean(false)
        val escapedRid = DouyuSttCodec.escape(targetRoomId)
        val joinGroupPacket = DouyuSttCodec.encodePacket("type@=joingroup/rid@=$escapedRid/gid@=-9999/").toByteString()
        val heartbeatPacket = DouyuSttCodec.encodePacket(HEARTBEAT_STT).toByteString()

        val request = Request.Builder()
            .url(wsUrl)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", "https://www.douyu.com")
            .build()

        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!running.get()) {
                        webSocket.close(1000, "Stopped")
                        closedDeferred.complete(null)
                        return
                    }
                    opened.set(true)
                    webSocket.send(
                        DouyuSttCodec.encodePacket("type@=loginreq/roomid@=$escapedRid/").toByteString()
                    )
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    try {
                        val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                        for (sttBody in packets) {
                            handleSttPacket(
                                sttBody = sttBody,
                                onLoginSuccess = {
                                    webSocket.send(joinGroupPacket)
                                    webSocket.send(heartbeatPacket)
                                    if (notifiedConnected.compareAndSet(false, true)) {
                                        eventsFlow.tryEmit(DanmakuEvent.Connected)
                                    }
                                },
                                replyHeartbeat = {
                                    webSocket.send(heartbeatPacket)
                                },
                                ensureConnectedEmitted = {
                                    if (notifiedConnected.compareAndSet(false, true)) {
                                        eventsFlow.tryEmit(DanmakuEvent.Connected)
                                    }
                                }
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    closedDeferred.complete(
                        if (running.get()) IOException("Douyu WS closed ($code $reason)") else null
                    )
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closedDeferred.complete(
                        if (running.get()) IOException("Douyu WS closed ($code $reason)") else null
                    )
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closedDeferred.complete(t)
                }
            }
        )

        synchronized(stateLock) {
            if (!running.get()) {
                ws.cancel()
                return@coroutineScope
            }
            activeWebSocket = ws
        }

        val heartbeatJob = launch {
            while (isActive && running.get()) {
                delay(heartbeatIntervalMs)
                if (!isActive || !running.get()) break
                if (opened.get() && notifiedConnected.get()) {
                    val sent = ws.send(heartbeatPacket)
                    if (!sent) {
                        ws.cancel()
                        break
                    }
                }
            }
        }

        try {
            val failure = closedDeferred.await()
            if (failure != null && running.get()) {
                throw failure
            }
        } finally {
            heartbeatJob.cancel()
            synchronized(stateLock) {
                if (activeWebSocket === ws) {
                    activeWebSocket = null
                }
            }
            try {
                ws.close(1000, "Session ended")
            } catch (_: Throwable) {
            }
        }
    }

    internal fun handleSttPacket(
        sttBody: String,
        onLoginSuccess: () -> Unit = {},
        replyHeartbeat: () -> Unit,
        ensureConnectedEmitted: () -> Unit = {}
    ) {
        val fields = DouyuSttCodec.parseMap(sttBody)
        when (fields["type"]) {
            "loginres" -> {
                onLoginSuccess()
            }

            "pingreq" -> {
                // Server keepalive challenge: must answer `type@=mrkl/` immediately
                try {
                    replyHeartbeat()
                } catch (_: Throwable) {
                }
            }

            "chatmsg" -> {
                // dms == "0" indicates server-filtered/muted message; omit only when explicitly "0"
                if (fields["dms"] == "0") return
                val content = fields["txt"].orEmpty()
                if (content.isEmpty()) return

                ensureConnectedEmitted()
                val userName = fields["nn"]?.takeIf { it.isNotBlank() } ?: "斗鱼用户"
                val colorRgb = DouyuSttCodec.mapColorRgb(fields["col"])
                val timestampMs = fields["cst"]?.toLongOrNull()?.takeIf { it > 0L }
                    ?: System.currentTimeMillis()
                val msgId = messageIdGenerator.incrementAndGet()

                eventsFlow.tryEmit(
                    DanmakuEvent.Message(
                        DanmakuMessage(
                            id = msgId,
                            platform = Platform.DOUYU,
                            userName = userName,
                            content = content,
                            colorRgb = colorRgb,
                            type = DanmakuType.SCROLL,
                            timestampMs = timestampMs
                        )
                    )
                )
            }

            "error" -> {
                val code = fields["code"].orEmpty()
                eventsFlow.tryEmit(
                    DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                )
            }
        }
    }

    private fun writeSttSynchronized(output: OutputStream, writeLock: Any, sttMessage: String) {
        val packet = DouyuSttCodec.encodePacket(sttMessage)
        synchronized(writeLock) {
            output.write(packet)
            output.flush()
        }
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS = 45_000L
        const val HEARTBEAT_STT = "type@=mrkl/"
        private const val DIAL_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 95_000
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val STABLE_SESSION_RESET_MS = 15_000L

        val DEFAULT_TCP_ENDPOINTS: List<Pair<String, Int>> = listOf(
            "danmuproxy.douyu.com" to 8601,
            "danmuproxy.douyu.com" to 8602,
            "danmuproxy.douyu.com" to 8603
        )
        const val DEFAULT_WS_FALLBACK_URL = "wss://danmuproxy.douyu.com:8506/"
    }
}
