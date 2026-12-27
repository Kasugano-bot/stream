package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.platform.DanmakuConnectionEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

    internal var socketFactory: () -> Socket = { Socket() }

    private data class SessionOutcome(
        val established: Boolean,
        val establishedAtMs: Long = 0L,
        val error: Throwable? = null
    )

    private enum class HandshakeState {
        PENDING,
        ESTABLISHED,
        FAILED
    }

    private val eventsFlow = MutableSharedFlow<DanmakuEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    override val events: Flow<DanmakuEvent> = eventsFlow.asSharedFlow()
    private val connection = DanmakuConnectionEvents(stateLock, eventsFlow)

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
        val oldJob: Job?
        val oldScope: CoroutineScope?
        synchronized(stateLock) {
            running.set(false)
            connection.stop()
            oldJob = connectionJob
            oldScope = scope
            connectionJob = null
            scope = null
            closeActiveTransportsLocked()
        }
        oldJob?.cancel()
        oldScope?.coroutineContext?.get(Job)?.cancel()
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

            val establishedDuration = if (outcome.establishedAtMs > 0L) {
                System.currentTimeMillis() - outcome.establishedAtMs
            } else {
                0L
            }
            if (establishedDuration > STABLE_SESSION_RESET_MS) {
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
        val candidate = socketFactory()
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
        synchronized(stateLock) {
            if (!isActive || !running.get() || activeSocket !== socket) {
                return@coroutineScope SessionOutcome(established = false)
            }
            connection.begin(socket)
        }
        val writeLock = Any()
        val handshakeState = AtomicReference(HandshakeState.PENDING)
        val handshakeFailure = AtomicReference<Throwable?>(null)
        val establishedAtMs = AtomicLong(0L)
        val handshakeBudgetMs = handshakeTimeoutMs.coerceAtLeast(1L)
        val handshakeWatchdogRef = AtomicReference<Job?>(null)
        val failHandshake: (Throwable, Boolean) -> Unit = { cause, closeSocket ->
            if (handshakeState.compareAndSet(HandshakeState.PENDING, HandshakeState.FAILED)) {
                handshakeFailure.compareAndSet(null, cause)
                handshakeWatchdogRef.get()?.cancel()
                if (closeSocket) {
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        try {
            val escapedRid = DouyuSttCodec.escape(targetRoomId)
            val joinGroupStt = "type@=joingroup/rid@=$escapedRid/gid@=-9999/"
            val handshakeDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeBudgetMs)

            // Launch watchdog BEFORE writing loginreq so a stalled TCP send buffer,
            // partial-frame drip-feeding, or stalled joingroup write are all bounded by
            // the same monotonic handshake deadline.
            val handshakeWatchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                delay(handshakeBudgetMs + 50L)
                if (running.get()) {
                    val timeoutErr = SocketTimeoutException(
                        "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                    )
                    failHandshake(timeoutErr, true)
                }
            }
            handshakeWatchdogRef.set(handshakeWatchdog)
            if (handshakeState.get() != HandshakeState.PENDING) {
                handshakeWatchdog.cancel()
            }

            val output = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            var heartbeatJob: Job? = null

            try {
                writeSttSynchronized(output, writeLock, "type@=loginreq/roomid@=$escapedRid/")
                if (handshakeState.get() == HandshakeState.PENDING && System.nanoTime() > handshakeDeadlineNs) {
                    failHandshake(
                        SocketTimeoutException(
                            "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                        ),
                        true
                    )
                }

                heartbeatJob = launch {
                    while (isActive && running.get()) {
                        delay(heartbeatIntervalMs)
                        if (!isActive || !running.get()) break
                        if (handshakeState.get() != HandshakeState.ESTABLISHED) continue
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

                while (isActive && running.get()) {
                    val currentState: HandshakeState = handshakeState.get() ?: HandshakeState.FAILED
                    if (currentState == HandshakeState.FAILED) break
                    if (currentState == HandshakeState.PENDING) {
                        val remainingNs = handshakeDeadlineNs - System.nanoTime()
                        if (remainingNs <= 0L) {
                            failHandshake(
                                SocketTimeoutException(
                                    "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                                ),
                                false
                            )
                            break
                        }
                        val remainingMs = ((remainingNs + 999_999L) / 1_000_000L)
                            .coerceIn(1L, Int.MAX_VALUE.toLong())
                        socket.soTimeout = remainingMs.toInt()
                    }
                    val sttBody = DouyuSttCodec.readPacket(input) ?: break
                    val keepProcessing = handleSttPacket(
                        sttBody = sttBody,
                        isHandshakeEstablished = { handshakeState.get() == HandshakeState.ESTABLISHED },
                        onLoginSuccess = {
                            val state: HandshakeState = handshakeState.get() ?: HandshakeState.FAILED
                            when (state) {
                                HandshakeState.FAILED -> false
                                HandshakeState.ESTABLISHED -> {
                                    writeSttSynchronized(output, writeLock, joinGroupStt)
                                    writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                                    true
                                }
                                HandshakeState.PENDING -> {
                                    if (System.nanoTime() > handshakeDeadlineNs) {
                                        failHandshake(
                                            SocketTimeoutException(
                                                "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                                            ),
                                            false
                                        )
                                        false
                                    } else {
                                        writeSttSynchronized(output, writeLock, joinGroupStt)
                                        writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                                        if (System.nanoTime() > handshakeDeadlineNs) {
                                            failHandshake(
                                                SocketTimeoutException(
                                                    "Douyu TCP login handshake total deadline (${handshakeBudgetMs}ms) exceeded"
                                                ),
                                                false
                                            )
                                            false
                                        } else if (handshakeState.compareAndSet(
                                                HandshakeState.PENDING,
                                                HandshakeState.ESTABLISHED
                                            )
                                        ) {
                                            establishedAtMs.set(System.currentTimeMillis())
                                            handshakeWatchdogRef.get()?.cancel()
                                            try {
                                                socket.soTimeout = READ_TIMEOUT_MS
                                            } catch (_: Throwable) {
                                            }
                                            connection.connected(socket)
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                }
                            }
                        },
                        replyHeartbeat = {
                            writeSttSynchronized(output, writeLock, HEARTBEAT_STT)
                        },
                        onServerError = { code ->
                            val wasEstablished = handshakeState.get() == HandshakeState.ESTABLISHED
                            val err = IOException(
                                if (wasEstablished) {
                                    "$host:$port -> 斗鱼弹幕服务返回错误 (code=$code)"
                                } else {
                                    "$host:$port -> 斗鱼弹幕握手返回错误 (code=$code)"
                                }
                            )
                            handshakeFailure.compareAndSet(null, err)
                            handshakeState.set(HandshakeState.FAILED)
                            handshakeWatchdogRef.get()?.cancel()
                            if (wasEstablished) {
                                eventsFlow.tryEmit(
                                    DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                                )
                            }
                            try {
                                socket.close()
                            } catch (_: Throwable) {
                            }
                            false
                        }
                    )
                    if (!keepProcessing) break
                }
            } finally {
                handshakeWatchdog.cancel()
                heartbeatJob?.cancel()
            }

            val established = handshakeState.get() == HandshakeState.ESTABLISHED
            if (!running.get()) {
                return@coroutineScope SessionOutcome(
                    established = established,
                    establishedAtMs = establishedAtMs.get()
                )
            }
            if (!established) {
                val err = handshakeFailure.get()
                    ?: IOException("$host:$port -> 斗鱼弹幕握手阶段连接关闭 (未收到 loginres)")
                return@coroutineScope SessionOutcome(
                    established = false,
                    establishedAtMs = establishedAtMs.get(),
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
            val established = handshakeState.get() == HandshakeState.ESTABLISHED
            if (!running.get()) {
                return@coroutineScope SessionOutcome(
                    established = established,
                    establishedAtMs = establishedAtMs.get()
                )
            }
            val recordedFailure = handshakeFailure.get()
            val cause = when {
                !established && recordedFailure is SocketTimeoutException && t !is SocketTimeoutException ->
                    SocketTimeoutException(recordedFailure.message).apply { initCause(t) }
                !established && recordedFailure != null -> recordedFailure
                else -> t
            }
            return@coroutineScope SessionOutcome(
                established = established,
                establishedAtMs = establishedAtMs.get(),
                error = IOException("$host:$port -> ${cause.message ?: cause::class.java.simpleName}", cause)
            )
        } finally {
            connection.end(socket)
            handshakeWatchdogRef.get()?.cancel()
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
        val handshakeState = AtomicReference(HandshakeState.PENDING)
        val establishedAtMs = AtomicLong(0L)
        val handshakeBudgetMs = handshakeTimeoutMs.coerceAtLeast(1L)
        val handshakeDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeBudgetMs)
        val escapedRid = DouyuSttCodec.escape(targetRoomId)
        val joinGroupPacket = DouyuSttCodec.encodePacket("type@=joingroup/rid@=$escapedRid/gid@=-9999/").toByteString()
        val heartbeatPacket = DouyuSttCodec.encodePacket(HEARTBEAT_STT).toByteString()
        val handshakeWatchdogRef = AtomicReference<Job?>(null)

        val failHandshake: (Throwable, WebSocket?) -> Unit = { cause, wsToCancel ->
            if (handshakeState.compareAndSet(HandshakeState.PENDING, HandshakeState.FAILED)) {
                handshakeWatchdogRef.get()?.cancel()
                closedDeferred.complete(cause)
                try {
                    wsToCancel?.cancel()
                } catch (_: Throwable) {
                }
            }
        }

        val request = Request.Builder()
            .url(wsUrl)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", "https://www.douyu.com")
            .build()

        synchronized(stateLock) {
            if (!isActive || !running.get()) return@coroutineScope SessionOutcome(established = false)
            connection.begin(closedDeferred)
        }
        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!running.get() || handshakeState.get() == HandshakeState.FAILED) {
                        webSocket.close(1000, "Stopped")
                        closedDeferred.complete(null)
                        return
                    }
                    if (System.nanoTime() > handshakeDeadlineNs) {
                        failHandshake(
                            IOException("Douyu WS handshake timeout (${handshakeBudgetMs}ms)"),
                            webSocket
                        )
                        return
                    }
                    opened.set(true)
                    val sent = webSocket.send(
                        DouyuSttCodec.encodePacket("type@=loginreq/roomid@=$escapedRid/").toByteString()
                    )
                    if (!sent) {
                        failHandshake(IOException("Douyu WS failed to send loginreq"), webSocket)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    try {
                        if (!running.get() || handshakeState.get() == HandshakeState.FAILED) return
                        val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                        if (handshakeState.get() == HandshakeState.PENDING) {
                            for (pkt in packets) {
                                val parsed = DouyuSttCodec.parseMap(pkt)
                                if (parsed["type"] == "error") {
                                    val code = parsed["code"].orEmpty()
                                    failHandshake(
                                        IOException("Douyu WS handshake error (code=$code)"),
                                        webSocket
                                    )
                                    return
                                }
                            }
                        }
                        for (sttBody in packets) {
                            if (!running.get() || handshakeState.get() == HandshakeState.FAILED) break
                            val keepProcessing = handleSttPacket(
                                sttBody = sttBody,
                                isHandshakeEstablished = { handshakeState.get() == HandshakeState.ESTABLISHED },
                                onLoginSuccess = {
                                    val state: HandshakeState = handshakeState.get() ?: HandshakeState.FAILED
                                    when (state) {
                                        HandshakeState.FAILED -> false
                                        HandshakeState.ESTABLISHED -> {
                                            webSocket.send(joinGroupPacket)
                                            webSocket.send(heartbeatPacket)
                                            true
                                        }
                                        HandshakeState.PENDING -> {
                                            if (System.nanoTime() > handshakeDeadlineNs) {
                                                failHandshake(
                                                    IOException("Douyu WS handshake timeout (${handshakeBudgetMs}ms)"),
                                                    webSocket
                                                )
                                                false
                                            } else if (handshakeState.compareAndSet(
                                                    HandshakeState.PENDING,
                                                    HandshakeState.ESTABLISHED
                                                )
                                            ) {
                                                establishedAtMs.set(System.currentTimeMillis())
                                                handshakeWatchdogRef.get()?.cancel()
                                                webSocket.send(joinGroupPacket)
                                                webSocket.send(heartbeatPacket)
                                                connection.connected(closedDeferred)
                                                true
                                            } else {
                                                false
                                            }
                                        }
                                    }
                                },
                                replyHeartbeat = {
                                    webSocket.send(heartbeatPacket)
                                },
                                onServerError = { code ->
                                    val wasEstablished = handshakeState.get() == HandshakeState.ESTABLISHED
                                    val err = IOException(
                                        if (wasEstablished) {
                                            "Douyu WS server error (code=$code)"
                                        } else {
                                            "Douyu WS handshake error (code=$code)"
                                        }
                                    )
                                    handshakeState.set(HandshakeState.FAILED)
                                    handshakeWatchdogRef.get()?.cancel()
                                    if (wasEstablished) {
                                        eventsFlow.tryEmit(
                                            DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                                        )
                                    }
                                    closedDeferred.complete(err)
                                    try {
                                        webSocket.cancel()
                                    } catch (_: Throwable) {
                                    }
                                    false
                                }
                            )
                            if (!keepProcessing) break
                        }
                    } catch (_: Throwable) {
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (handshakeState.compareAndSet(HandshakeState.PENDING, HandshakeState.FAILED)) {
                        handshakeWatchdogRef.get()?.cancel()
                    }
                    webSocket.close(code, reason)
                    closedDeferred.complete(
                        if (running.get()) IOException("Douyu WS closed ($code $reason)") else null
                    )
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (handshakeState.compareAndSet(HandshakeState.PENDING, HandshakeState.FAILED)) {
                        handshakeWatchdogRef.get()?.cancel()
                    }
                    closedDeferred.complete(
                        if (running.get()) IOException("Douyu WS closed ($code $reason)") else null
                    )
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (handshakeState.compareAndSet(HandshakeState.PENDING, HandshakeState.FAILED)) {
                        handshakeWatchdogRef.get()?.cancel()
                    }
                    closedDeferred.complete(t)
                }
            }
        )

        synchronized(stateLock) {
            if (!isActive || !running.get()) {
                connection.end(closedDeferred)
                handshakeState.compareAndSet(HandshakeState.PENDING, HandshakeState.FAILED)
                ws.cancel()
                return@coroutineScope SessionOutcome(established = false)
            }
            activeWebSocket = ws
        }

        if (handshakeState.get() == HandshakeState.PENDING) {
            val watchdog = launch {
                delay(handshakeBudgetMs)
                if (running.get()) {
                    failHandshake(
                        IOException("Douyu WS handshake timeout (${handshakeBudgetMs}ms)"),
                        ws
                    )
                }
            }
            handshakeWatchdogRef.set(watchdog)
            if (handshakeState.get() != HandshakeState.PENDING) {
                watchdog.cancel()
            }
        }

        val heartbeatJob = launch {
            while (isActive && running.get()) {
                delay(heartbeatIntervalMs)
                if (!isActive || !running.get()) break
                if (opened.get() && handshakeState.get() == HandshakeState.ESTABLISHED) {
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
                established = handshakeState.get() == HandshakeState.ESTABLISHED,
                establishedAtMs = establishedAtMs.get(),
                error = if (running.get()) failure else null
            )
        } finally {
            connection.end(closedDeferred)
            handshakeWatchdogRef.get()?.cancel()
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
        isHandshakeEstablished: () -> Boolean = { true },
        onLoginSuccess: () -> Boolean = { true },
        replyHeartbeat: () -> Unit,
        onServerError: ((String) -> Boolean)? = null
    ): Boolean {
        val fields = DouyuSttCodec.parseMap(sttBody)
        when (fields["type"]) {
            "loginres" -> {
                return onLoginSuccess()
            }

            "pingreq" -> {
                // Server keepalive challenge: must answer `type@=mrkl/` immediately
                try {
                    replyHeartbeat()
                } catch (_: Throwable) {
                }
                return true
            }

            "chatmsg" -> {
                // Pre-loginres chatmsg MUST NOT establish the handshake, emit Connected, or emit bogus chat.
                if (!isHandshakeEstablished()) return true
                // dms == "0" indicates server-filtered/muted message; omit only when explicitly "0"
                if (fields["dms"] == "0") return true
                val content = fields["txt"].orEmpty()
                if (content.isEmpty()) return true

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
                return true
            }

            "error" -> {
                val code = fields["code"].orEmpty()
                if (onServerError != null) {
                    return onServerError(code)
                } else {
                    eventsFlow.tryEmit(
                        DanmakuEvent.Error("斗鱼弹幕服务返回错误 (code=$code)")
                    )
                    return false
                }
            }
        }
        return true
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
