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
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    private val handshakeTimeoutMs: Long = LOGIN_HANDSHAKE_TIMEOUT_MS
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

    @Volatile
    private var nextTcpEndpointIndex: Int = 0

    private data class SessionOutcome(
        val established: Boolean,
        val establishedAtMs: Long = 0L,
        val error: Throwable? = null
    )

    private enum class TcpHandshakeState {
        PENDING,
        ESTABLISHED,
        TIMED_OUT
    }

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
            nextTcpEndpointIndex = 0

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
            val outcome = try {
                connectAndReadOnce(targetRoomId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                SessionOutcome(established = false, error = t)
            }

            if (!running.get()) break
            if (outcome.error != null) {
                eventsFlow.tryEmit(
                    DanmakuEvent.Error(
                        "斗鱼弹幕连接中断: ${outcome.error.message ?: outcome.error::class.java.simpleName}"
                    )
                )
            }

            val establishedDuration = if (outcome.established && outcome.establishedAtMs > 0L) {
                System.currentTimeMillis() - outcome.establishedAtMs
            } else {
                0L
            }
            if (outcome.established && establishedDuration > STABLE_SESSION_RESET_MS) {
                backoffMs = INITIAL_BACKOFF_MS
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun connectAndReadOnce(targetRoomId: String): SessionOutcome {
        var lastTcpError: Throwable? = null
        val endpointCount = tcpEndpoints.size
        if (endpointCount > 0) {
            val startIndex = Math.floorMod(nextTcpEndpointIndex, endpointCount)
            for (offset in 0 until endpointCount) {
                if (!running.get()) return SessionOutcome(established = false)
                val endpointIndex = (startIndex + offset) % endpointCount
                val (host, port) = tcpEndpoints[endpointIndex]
                val nextIndex = (endpointIndex + 1) % endpointCount

                val socket = try {
                    dialTcpEndpoint(host, port)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (!running.get()) return SessionOutcome(established = false)
                    lastTcpError = IOException("$host:$port -> ${t.message}", t)
                    nextTcpEndpointIndex = nextIndex
                    continue
                }
                if (socket == null) {
                    return SessionOutcome(established = false)
                }

                val sessionOutcome = runTcpSession(socket, targetRoomId, host, port)
                nextTcpEndpointIndex = nextIndex
                if (sessionOutcome.established) {
                    return sessionOutcome
                }
                if (!running.get()) {
                    return SessionOutcome(established = false)
                }
                lastTcpError = sessionOutcome.error
                    ?: IOException("$host:$port -> 斗鱼弹幕握手失败 (未收到 loginres)")
            }
        }

        val fallbackUrl = wsFallbackUrl?.trim().orEmpty()
        if (fallbackUrl.isNotEmpty() && running.get()) {
            return runWebSocketFallbackSession(fallbackUrl, targetRoomId)
        }

        return SessionOutcome(
            established = false,
            error = lastTcpError ?: IOException("Unable to connect to any Douyu TCP danmaku endpoint")
        )
    }

    private fun dialTcpEndpoint(host: String, port: Int): Socket? {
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
            candidate.soTimeout = handshakeTimeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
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
            throw t
        }
    }

    private suspend fun runTcpSession(
        socket: Socket,
        targetRoomId: String,
        host: String,
        port: Int
    ): SessionOutcome = coroutineScope {
        val writeLock = Any()
        val handshakeState = AtomicReference(TcpHandshakeState.PENDING)
        val establishedAtMs = AtomicLong(0L)
        val handshakeBudgetMs = handshakeTimeoutMs.coerceAtLeast(1L)
        var handshakeWatchdog: Job? = null
        val markEstablished = {
            if (handshakeState.compareAndSet(TcpHandshakeState.PENDING, TcpHandshakeState.ESTABLISHED)) {
                establishedAtMs.set(System.currentTimeMillis())
                handshakeWatchdog?.cancel()
                try {
                    socket.soTimeout = READ_TIMEOUT_MS
                } catch (_: Throwable) {
                }
                eventsFlow.tryEmit(DanmakuEvent.Connected)
            }
        }
        try {
            val output = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)

            val escapedRid = DouyuSttCodec.escape(targetRoomId)
            val joinGroupStt = "type@=joingroup/rid@=$escapedRid/gid@=-9999/"
            val handshakeDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeBudgetMs)
            writeSttSynchronized(output, writeLock, "type@=loginreq/roomid@=$escapedRid/")

            // Secondary watchdog closes a socket stuck in partial-frame drip-feeding inside readFully
            // without racing normal soTimeout expiration or already-established sessions.
            handshakeWatchdog = launch {
                delay(handshakeBudgetMs + 50L)
                if (running.get() &&
                    handshakeState.compareAndSet(TcpHandshakeState.PENDING, TcpHandshakeState.TIMED_OUT)
                ) {
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                }
            }

            val heartbeatJob = launch {
                while (isActive && running.get()) {
                    delay(heartbeatIntervalMs)
                    if (!isActive || !running.get()) break
                    if (handshakeState.get() != TcpHandshakeState.ESTABLISHED) continue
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

            var preHandshakeError: Throwable? = null
            try {
                while (isActive && running.get()) {
                    if (handshakeState.get() != TcpHandshakeState.ESTABLISHED) {
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(
                            handshakeDeadlineNs - System.nanoTime()
                        )
                        if (remainingMs <= 0L) {
                            handshakeState.compareAndSet(
                                TcpHandshakeState.PENDING,
                                TcpHandshakeState.TIMED_OUT
                            )
                            throw SocketTimeoutException(
                                "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                            )
                        }
                        socket.soTimeout = remainingMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                    }
                    val sttBody = DouyuSttCodec.readPacket(input) ?: break
                    handleSttPacket(
                        sttBody = sttBody,
                        onLoginSuccess = {
                            writeSttSynchronized(output, writeLock, joinGroupStt)
                            writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                            markEstablished()
                        },
                        replyHeartbeat = {
                            writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                        },
                        ensureConnectedEmitted = {
                            markEstablished()
                        },
                        onServerError = { code ->
                            if (handshakeState.get() != TcpHandshakeState.ESTABLISHED) {
                                preHandshakeError = IOException(
                                    "$host:$port -> 斗鱼弹幕握手返回错误 (code=$code)"
                                )
                            } else {
                                eventsFlow.tryEmit(
                                    DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                                )
                            }
                        }
                    )
                    if (preHandshakeError != null) break
                }
            } finally {
                handshakeWatchdog.cancel()
                heartbeatJob.cancel()
            }

            val established = handshakeState.get() == TcpHandshakeState.ESTABLISHED
            if (!running.get()) {
                return@coroutineScope SessionOutcome(
                    established = established,
                    establishedAtMs = establishedAtMs.get()
                )
            }
            if (preHandshakeError != null) {
                return@coroutineScope SessionOutcome(established = false, error = preHandshakeError)
            }
            if (!established) {
                val err = if (handshakeState.get() == TcpHandshakeState.TIMED_OUT) {
                    SocketTimeoutException(
                        "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                    )
                } else {
                    IOException("$host:$port -> 斗鱼弹幕握手阶段连接关闭 (未收到 loginres)")
                }
                return@coroutineScope SessionOutcome(
                    established = false,
                    error = err
                )
            }
            return@coroutineScope SessionOutcome(
                established = true,
                establishedAtMs = establishedAtMs.get()
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val established = handshakeState.get() == TcpHandshakeState.ESTABLISHED
            if (!running.get()) {
                return@coroutineScope SessionOutcome(
                    established = established,
                    establishedAtMs = establishedAtMs.get()
                )
            }
            val cause = if (handshakeState.get() == TcpHandshakeState.TIMED_OUT && t !is SocketTimeoutException) {
                SocketTimeoutException(
                    "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                ).apply { initCause(t) }
            } else {
                t
            }
            return@coroutineScope SessionOutcome(
                established = established,
                establishedAtMs = establishedAtMs.get(),
                error = IOException("$host:$port -> ${cause.message ?: cause::class.java.simpleName}", cause)
            )
        } finally {
            handshakeWatchdog?.cancel()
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
    ): SessionOutcome = coroutineScope {
        val closedDeferred = CompletableDeferred<Throwable?>()
        val opened = AtomicBoolean(false)
        val notifiedConnected = AtomicBoolean(false)
        val establishedAtMs = AtomicLong(0L)
        val escapedRid = DouyuSttCodec.escape(targetRoomId)
        val joinGroupPacket = DouyuSttCodec.encodePacket("type@=joingroup/rid@=$escapedRid/gid@=-9999/").toByteString()
        val heartbeatPacket = DouyuSttCodec.encodePacket(HEARTBEAT_STT).toByteString()

        var handshakeWatchdog: Job? = null
        val markConnected = {
            if (notifiedConnected.compareAndSet(false, true)) {
                establishedAtMs.set(System.currentTimeMillis())
                handshakeWatchdog?.cancel()
                eventsFlow.tryEmit(DanmakuEvent.Connected)
            }
        }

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
                    val sent = webSocket.send(
                        DouyuSttCodec.encodePacket("type@=loginreq/roomid@=$escapedRid/").toByteString()
                    )
                    if (!sent) {
                        closedDeferred.complete(IOException("Douyu WS failed to send loginreq"))
                    }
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
                                    markConnected()
                                },
                                replyHeartbeat = {
                                    webSocket.send(heartbeatPacket)
                                },
                                ensureConnectedEmitted = {
                                    markConnected()
                                },
                                onServerError = { code ->
                                    if (!notifiedConnected.get()) {
                                        closedDeferred.complete(
                                            IOException("Douyu WS handshake error (code=$code)")
                                        )
                                        webSocket.cancel()
                                    } else {
                                        eventsFlow.tryEmit(
                                            DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                                        )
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
                return@coroutineScope SessionOutcome(established = false)
            }
            activeWebSocket = ws
        }

        if (!notifiedConnected.get()) {
            val watchdog = launch {
                delay(handshakeTimeoutMs.coerceAtLeast(1L))
                if (running.get() && !notifiedConnected.get()) {
                    closedDeferred.complete(
                        IOException("Douyu WS handshake timeout (${handshakeTimeoutMs}ms)")
                    )
                    ws.cancel()
                }
            }
            handshakeWatchdog = watchdog
            if (notifiedConnected.get()) {
                watchdog.cancel()
            }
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
            return@coroutineScope SessionOutcome(
                established = notifiedConnected.get(),
                establishedAtMs = establishedAtMs.get(),
                error = if (running.get()) failure else null
            )
        } finally {
            handshakeWatchdog?.cancel()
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
        ensureConnectedEmitted: () -> Unit = {},
        onServerError: ((String) -> Unit)? = null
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
                if (onServerError != null) {
                    onServerError(code)
                } else {
                    eventsFlow.tryEmit(
                        DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                    )
                }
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
        const val LOGIN_HANDSHAKE_TIMEOUT_MS = 8_000L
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
