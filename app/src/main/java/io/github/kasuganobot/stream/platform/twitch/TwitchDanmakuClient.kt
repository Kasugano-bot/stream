package io.github.kasuganobot.stream.platform.twitch

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.platform.DanmakuConnectionEvents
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
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Anonymous IRCv3 WebSocket real-time danmaku client for Twitch (`wss://irc-ws.chat.twitch.tv:443`).
 *
 * - Authenticates without login via `CAP REQ :twitch.tv/tags twitch.tv/commands`, `PASS SCHMOOPIIE`,
 *   `NICK justinfan<10000..99999>`, `JOIN #<login>`.
 * - Handles multi-line IRC frames, server `PING` -> `PONG` + 55s active `PING :purestream` keepalive.
 * - Reconnects with bounded exponential backoff upon unexpected drops and halts immediately on
 *   [disconnect] with zero coroutine or socket leaks.
 * - Polls lightweight GraphQL `viewersCount` every 45s to emit [DanmakuEvent.Popularity].
 */
class TwitchDanmakuClient(
    private val room: LiveRoom,
    private val extractor: TwitchExtractor? = null,
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val ircWsUrl: String = TwitchExtractor.DEFAULT_IRC_WS_URL,
    private val heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    private val popularityPollIntervalMs: Long = POPULARITY_POLL_INTERVAL_MS,
    private val initialBackoffMs: Long = INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS
) : DanmakuClient {

    private val _events = MutableSharedFlow<DanmakuEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<DanmakuEvent> = _events.asSharedFlow()

    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val connection = DanmakuConnectionEvents(lock, _events)

    private var scope: CoroutineScope? = null
    private var ircLoopJob: Job? = null
    private var popularityJob: Job? = null
    private var activeWebSocket: WebSocket? = null
    private var activeListener: WebSocketListener? = null

    internal val isScopeActiveForTest: Boolean
        get() = synchronized(lock) { scope?.isActive == true }

    override fun connect() {
        synchronized(lock) {
            if (!running.compareAndSet(false, true)) return
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = clientScope
            ircLoopJob = clientScope.launch {
                runIrcReconnectLoop(clientScope)
            }
            if (extractor != null && popularityPollIntervalMs > 0L) {
                popularityJob = clientScope.launch {
                    runPopularityPollLoop(clientScope, extractor)
                }
            }
        }
    }

    override fun disconnect() {
        val oldIrcJob: Job?
        val oldPopJob: Job?
        val oldScope: CoroutineScope?
        val wsToClose: WebSocket?
        synchronized(lock) {
            running.set(false)
            connection.stop()
            oldIrcJob = ircLoopJob
            oldPopJob = popularityJob
            oldScope = scope
            wsToClose = activeWebSocket
            ircLoopJob = null
            popularityJob = null
            scope = null
            activeWebSocket = null
            activeListener = null
        }
        try {
            wsToClose?.close(1000, "Client disconnect")
        } catch (_: Throwable) {
        }
        oldIrcJob?.cancel()
        oldPopJob?.cancel()
        oldScope?.cancel()
    }

    private fun resolveChannelLogin(): String {
        val raw = room.realRoomId.ifBlank { room.roomId }
        return TwitchExtractor.normalizeChannelLogin(raw)
    }

    private suspend fun runPopularityPollLoop(
        clientScope: CoroutineScope,
        twitchExtractor: TwitchExtractor
    ) {
        val login = try {
            resolveChannelLogin()
        } catch (_: Throwable) {
            return
        }
        while (running.get() && clientScope.isActive) {
            try {
                val viewers = twitchExtractor.fetchViewerCount(login)
                if (viewers != null && running.get()) {
                    _events.tryEmit(DanmakuEvent.Popularity(viewers))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Transient GQL polling error must never disrupt real-time IRC danmaku
            }
            if (!running.get()) return
            delay(popularityPollIntervalMs)
        }
    }

    private suspend fun runIrcReconnectLoop(clientScope: CoroutineScope) {
        val login = try {
            resolveChannelLogin()
        } catch (e: Exception) {
            _events.tryEmit(DanmakuEvent.Error(e.message ?: "无效的 Twitch 频道名"))
            return
        }

        var backoffMs = initialBackoffMs.coerceAtLeast(50L)
        while (running.get() && clientScope.isActive) {
            val sessionStartMs = System.currentTimeMillis()
            val joinedOnce = AtomicBoolean(false)
            var serverRequestedImmediateReconnect = false

            try {
                val cleanExit = connectSingleSession(
                    login = login,
                    joinedOnce = joinedOnce,
                    onServerReconnectRequested = { serverRequestedImmediateReconnect = true }
                )
                if (!running.get() || cleanExit) return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!running.get()) return
                _events.tryEmit(DanmakuEvent.Error(t.message ?: "Twitch 弹幕连接中断"))
            }

            if (!running.get()) return

            val elapsedMs = System.currentTimeMillis() - sessionStartMs
            if (serverRequestedImmediateReconnect) {
                backoffMs = initialBackoffMs.coerceAtLeast(50L)
                delay(200L.coerceAtMost(backoffMs))
                continue
            }

            if (joinedOnce.get() && elapsedMs >= STABLE_SESSION_THRESHOLD_MS) {
                backoffMs = initialBackoffMs.coerceAtLeast(50L)
            }

            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(maxBackoffMs.coerceAtLeast(backoffMs))
        }
    }

    private suspend fun connectSingleSession(
        login: String,
        joinedOnce: AtomicBoolean,
        onServerReconnectRequested: () -> Unit
    ): Boolean = coroutineScope {
        val openedDeferred = CompletableDeferred<WebSocket>()
        val closedDeferred = CompletableDeferred<Throwable?>()

        val request = Request.Builder()
            .url(ircWsUrl)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", TWITCH_WEB_ORIGIN)
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val accepted = synchronized(lock) {
                    when {
                        !running.get() -> false
                        webSocket === activeWebSocket -> true
                        activeWebSocket == null && activeListener === this -> {
                            activeWebSocket = webSocket
                            true
                        }
                        else -> false
                    }
                }
                if (!accepted) {
                    webSocket.close(1000, "Stopped")
                    closedDeferred.complete(null)
                    return
                }

                val guestNick = "justinfan${ThreadLocalRandom.current().nextInt(10_000, 100_000)}"
                webSocket.send("CAP REQ :twitch.tv/tags twitch.tv/commands")
                webSocket.send("PASS SCHMOOPIIE")
                webSocket.send("NICK $guestNick")
                webSocket.send("JOIN #$login")

                openedDeferred.complete(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val isCurrent = synchronized(lock) {
                    running.get() &&
                        (webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this))
                }
                if (!isCurrent) return

                val actions = TwitchIrcCodec.parseFrame(text, targetChannelLogin = login)
                for (action in actions) {
                    when (action) {
                        is TwitchIrcCodec.TwitchIrcAction.ReplyPong -> {
                            webSocket.send(action.pongLine)
                        }
                        is TwitchIrcCodec.TwitchIrcAction.SessionJoined -> {
                            if (joinedOnce.compareAndSet(false, true)) {
                                connection.connected(this)
                            }
                        }
                        is TwitchIrcCodec.TwitchIrcAction.ChatDanmaku -> {
                            if (joinedOnce.compareAndSet(false, true)) {
                                connection.connected(this)
                            }
                            _events.tryEmit(DanmakuEvent.Message(action.message))
                        }
                        is TwitchIrcCodec.TwitchIrcAction.ReconnectRequested -> {
                            onServerReconnectRequested()
                            webSocket.close(1012, "Twitch IRC RECONNECT")
                        }
                        is TwitchIrcCodec.TwitchIrcAction.NoticeError -> {
                            _events.tryEmit(DanmakuEvent.Error(action.reason))
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val isCurrent = synchronized(lock) {
                    val match = (webSocket === activeWebSocket) ||
                        (activeWebSocket == null && activeListener === this)
                    if (match) {
                        activeWebSocket = null
                        activeListener = null
                    }
                    match
                }
                if (!isCurrent) return
                closedDeferred.complete(
                    if (!running.get()) null
                    else IllegalStateException("Twitch IRC WebSocket closed ($code: $reason)")
                )
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val isCurrent = synchronized(lock) {
                    val match = (webSocket === activeWebSocket) ||
                        (activeWebSocket == null && activeListener === this)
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

        val keepaliveJob = launch {
            val ws = openedDeferred.await()
            if (heartbeatIntervalMs <= 0L) return@launch
            while (isActive && running.get()) {
                delay(heartbeatIntervalMs)
                val stillCurrent = synchronized(lock) {
                    running.get() && ws === activeWebSocket
                }
                if (!stillCurrent) break
                if (!ws.send(ACTIVE_KEEPALIVE_PING)) {
                    break
                }
            }
        }

        val ws: WebSocket? = synchronized(lock) {
            if (!isActive || !running.get() || scope == null) {
                null
            } else {
                val prev = activeWebSocket
                activeWebSocket = null
                activeListener = listener
                connection.begin(listener)
                prev?.cancel()
                val created = httpClient.newWebSocket(request, listener)
                if (running.get() && activeListener === listener) {
                    activeWebSocket = created
                } else if (!running.get()) {
                    created.cancel()
                }
                created
            }
        }

        if (ws == null) {
            keepaliveJob.cancel()
            return@coroutineScope true
        }

        try {
            val failure = closedDeferred.await()
            !running.get() && failure == null
        } finally {
            connection.end(listener)
            keepaliveJob.cancel()
            synchronized(lock) {
                if (activeWebSocket === ws) {
                    activeWebSocket = null
                }
                if (activeListener === listener) {
                    activeListener = null
                }
            }
            if (running.get() || !openedDeferred.isCompleted) {
                ws.cancel()
            }
        }
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS: Long = 55_000L
        const val POPULARITY_POLL_INTERVAL_MS: Long = 45_000L
        const val ACTIVE_KEEPALIVE_PING: String = "PING :purestream"

        private const val TWITCH_WEB_ORIGIN = "https://www.twitch.tv"
        private const val INITIAL_BACKOFF_MS: Long = 1_000L
        private const val MAX_BACKOFF_MS: Long = 30_000L
        private const val STABLE_SESSION_THRESHOLD_MS: Long = 10_000L
    }
}
