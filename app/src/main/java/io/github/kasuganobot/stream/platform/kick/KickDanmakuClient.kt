package io.github.kasuganobot.stream.platform.kick

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.text.LiveTextUtils
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * 2026 dynamic Pusher WebSocket real-time colored Danmaku client for Kick (`kick.com`):
 * - Step 1: Resolves `chatroom.id` from `room.extraData["chatroomId"]`, fetching `/api/v2/channels/{slug}` once if absent.
 * - Step 2: Negotiates `(app_key, cluster)` dynamically via `POST https://web.kick.com/api/v1/realtime/connection`
 *   (falling back to `("34bf7a0ff419a2a775b9", "us2")`), and automatically invalidates + re-negotiates on `pusher:error` `code == 4001`.
 * - Step 3: Connects to `wss://ws-${cluster}.pusher.com/app/${appKey}?protocol=7&client=js&version=8.4.0&flash=false`,
 *   subscribes to `chatrooms.${chatroomId}.v2`, sends `pusher:ping` every 50s, polls channel viewer count every 45s,
 *   and decodes double-JSON `App\Events\ChatMessageEvent` with sender hex colors, `@origUser ` reply prefix, and `[emote:id:name]` folding.
 */
class KickDanmakuClient(
    private val room: LiveRoom,
    private val extractor: KickExtractor,
    private val httpClient: OkHttpClient = extractor.httpClient,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    private val popularityIntervalMs: Long = DEFAULT_POPULARITY_INTERVAL_MS,
    private val wsUrlBuilder: (KickPusherCredentials) -> String = ::buildDefaultPusherWsUrl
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

    @Volatile
    private var resolvedChatroomId: String? = null

    @Volatile
    private var resolvedSlug: String = KickJson.normalizeSlug(room.roomId.ifBlank { room.realRoomId })

    @Volatile
    private var resolvedLivestreamId: String? = room.extraData["livestreamId"]?.trim()?.takeIf { it.isNotEmpty() }

    private val seenMessageUuids = ArrayDeque<String>(MAX_SEEN_UUIDS)
    private val seenMessageUuidSet = HashSet<String>(MAX_SEEN_UUIDS * 2)

    private enum class SessionExitReason {
        CLEAN_DISCONNECT,
        KEY_ROTATED_4001,
        CONNECTION_LOST
    }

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
        var forceRefreshPusherKey = false
        var consecutive4001Rotations = 0

        while (running.get() && clientScope.isActive) {
            val sessionStartedAt = System.currentTimeMillis()
            var exitReason = SessionExitReason.CONNECTION_LOST
            try {
                val chatroomId = ensureChatroomId()
                val credentials = extractor.negotiatePusherCredentials(forceRefresh = forceRefreshPusherKey)
                forceRefreshPusherKey = false

                if (!running.get()) return
                exitReason = runSinglePusherSession(chatroomId = chatroomId, credentials = credentials)
                if (!running.get() || exitReason == SessionExitReason.CLEAN_DISCONNECT) {
                    return
                }

                if (exitReason == SessionExitReason.KEY_ROTATED_4001) {
                    KickExtractor.invalidateCachedPusherCredentials()
                    forceRefreshPusherKey = true
                    consecutive4001Rotations++
                    if (consecutive4001Rotations <= MAX_IMMEDIATE_4001_ROTATIONS) {
                        // Immediate zero-delay key rotation self-healing
                        continue
                    }
                } else {
                    consecutive4001Rotations = 0
                    if (System.currentTimeMillis() - sessionStartedAt >= STABLE_SESSION_THRESHOLD_MS) {
                        backoffMs = INITIAL_BACKOFF_MS
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!running.get()) return
                _events.tryEmit(DanmakuEvent.Error(e.message ?: "Kick 弹幕连接异常"))
            }

            if (!running.get()) return
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun ensureChatroomId(): String {
        resolvedChatroomId?.takeIf { it.isNotEmpty() }?.let { return it }

        val fromExtra = room.extraData["chatroomId"]?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
        if (fromExtra != null) {
            resolvedChatroomId = fromExtra
            return fromExtra
        }

        val targetSlug = resolvedSlug.ifEmpty { room.roomId.ifBlank { room.realRoomId }.trim() }
        val detail = extractor.getRoomDetail(targetSlug).getOrElse { err ->
            throw IllegalStateException("获取 Kick 聊天室信息失败 ($targetSlug): ${err.message}", err)
        }

        if (detail.roomId.isNotBlank()) {
            resolvedSlug = detail.roomId
        }
        detail.extraData["livestreamId"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            resolvedLivestreamId = it
        }

        val fetchedChatroomId = detail.extraData["chatroomId"]?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
            ?: throw IllegalStateException("Kick 频道 ($targetSlug) 未返回有效的 chatroom.id")
        resolvedChatroomId = fetchedChatroomId
        return fetchedChatroomId
    }

    private suspend fun runSinglePusherSession(
        chatroomId: String,
        credentials: KickPusherCredentials
    ): SessionExitReason = coroutineScope {
        val sessionExit = CompletableDeferred<SessionExitReason>()
        val subscribeSent = AtomicBoolean(false)
        val connectedEmitted = AtomicBoolean(false)
        val subscribeFrame = buildSubscribeFrame(chatroomId)

        var fallbackSubscribeJob: Job? = null
        var pingJob: Job? = null
        var popularityJob: Job? = null

        fun sendSubscribeOnce(ws: WebSocket) {
            if (running.get() && subscribeSent.compareAndSet(false, true)) {
                ws.send(subscribeFrame)
            }
        }

        fun startActiveSessionLoops(ws: WebSocket) {
            if (pingJob == null && pingIntervalMs > 0L) {
                pingJob = launch {
                    while (isActive && running.get()) {
                        delay(pingIntervalMs)
                        if (!isActive || !running.get()) break
                        val sent = ws.send(PUSHER_PING_FRAME)
                        if (!sent) break
                    }
                }
            }
            if (popularityJob == null && popularityIntervalMs > 0L) {
                popularityJob = launch {
                    while (isActive && running.get()) {
                        delay(popularityIntervalMs)
                        if (!isActive || !running.get()) break
                        val slug = resolvedSlug
                        if (slug.isNotEmpty()) {
                            val viewers = extractor.fetchCurrentViewerCount(slug, resolvedLivestreamId)
                            if (viewers != null && running.get()) {
                                _events.tryEmit(DanmakuEvent.Popularity(viewers))
                            }
                        }
                    }
                }
            }
        }

        val wsUrl = wsUrlBuilder(credentials)
        val request = Request.Builder()
            .url(wsUrl)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", KickExtractor.ORIGIN_KICK)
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
                    webSocket.close(1000, "Disconnected")
                    sessionExit.complete(SessionExitReason.CLEAN_DISCONNECT)
                    return
                }
                // Standard Pusher sends `pusher:connection_established` immediately on open;
                // arm a 200ms fallback so simplified `onOpen`-only servers/mocks also receive `pusher:subscribe`.
                fallbackSubscribeJob = launch {
                    delay(200L)
                    if (synchronized(lock) { running.get() && webSocket === activeWebSocket }) {
                        sendSubscribeOnce(webSocket)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val isCurrent = synchronized(lock) {
                    running.get() &&
                        (webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this))
                }
                if (!isCurrent) return
                handleIncomingTextFrame(
                    webSocket = webSocket,
                    rawFrame = text,
                    onConnectionEstablished = { sendSubscribeOnce(webSocket) },
                    onSubscriptionSucceeded = {
                        if (connectedEmitted.compareAndSet(false, true)) {
                            _events.tryEmit(DanmakuEvent.Connected)
                        }
                        startActiveSessionLoops(webSocket)
                    },
                    onKeyRotation4001 = {
                        KickExtractor.invalidateCachedPusherCredentials()
                        sessionExit.complete(SessionExitReason.KEY_ROTATED_4001)
                        try {
                            webSocket.close(1000, "Key rotated 4001")
                        } catch (_: Throwable) {
                        }
                    }
                )
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                val isCurrent = synchronized(lock) {
                    webSocket === activeWebSocket || (activeWebSocket == null && activeListener === this)
                }
                if (isCurrent && code == PUSHER_ERROR_APP_DOES_NOT_EXIST) {
                    KickExtractor.invalidateCachedPusherCredentials()
                    sessionExit.complete(SessionExitReason.KEY_ROTATED_4001)
                }
                try {
                    webSocket.close(code, reason)
                } catch (_: Throwable) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val isCurrent = synchronized(lock) {
                    val match = webSocket === activeWebSocket ||
                        (activeWebSocket == null && activeListener === this)
                    if (match) {
                        activeWebSocket = null
                        activeListener = null
                    }
                    match
                }
                if (!isCurrent) return
                val exit = when {
                    !running.get() -> SessionExitReason.CLEAN_DISCONNECT
                    code == PUSHER_ERROR_APP_DOES_NOT_EXIST -> {
                        KickExtractor.invalidateCachedPusherCredentials()
                        SessionExitReason.KEY_ROTATED_4001
                    }
                    else -> SessionExitReason.CONNECTION_LOST
                }
                sessionExit.complete(exit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val isCurrent = synchronized(lock) {
                    val match = webSocket === activeWebSocket ||
                        (activeWebSocket == null && activeListener === this)
                    if (match) {
                        activeWebSocket = null
                        activeListener = null
                    }
                    match
                }
                if (!isCurrent) return
                if (running.get()) {
                    _events.tryEmit(DanmakuEvent.Error(t.message ?: "Kick Pusher WebSocket 连接断开"))
                }
                sessionExit.complete(
                    if (running.get()) SessionExitReason.CONNECTION_LOST else SessionExitReason.CLEAN_DISCONNECT
                )
            }
        }

        val ws: WebSocket? = synchronized(lock) {
            if (!running.get() || scope == null) {
                null
            } else {
                val prev = activeWebSocket
                activeWebSocket = null
                activeListener = listener
                try {
                    prev?.close(1000, "Replacing Pusher session")
                } catch (_: Throwable) {
                }
                val created = httpClient.newWebSocket(request, listener)
                if (running.get() && activeListener === listener) {
                    activeWebSocket = created
                } else if (!running.get()) {
                    try {
                        created.close(1000, "Client disconnected")
                    } catch (_: Throwable) {
                    }
                }
                created
            }
        }
        if (ws == null) {
            return@coroutineScope SessionExitReason.CLEAN_DISCONNECT
        }

        try {
            sessionExit.await()
        } finally {
            fallbackSubscribeJob?.cancel()
            pingJob?.cancel()
            popularityJob?.cancel()
            synchronized(lock) {
                if (activeWebSocket === ws) {
                    activeWebSocket = null
                }
                if (activeListener === listener) {
                    activeListener = null
                }
            }
            try {
                ws.close(1000, "Session finished")
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleIncomingTextFrame(
        webSocket: WebSocket,
        rawFrame: String,
        onConnectionEstablished: () -> Unit,
        onSubscriptionSucceeded: () -> Unit,
        onKeyRotation4001: () -> Unit
    ) {
        val outer = KickJson.parseObjectOrNull(rawFrame) ?: return
        val eventName = outer.str("event").trim()
        if (eventName.isEmpty()) return

        when {
            eventName == "pusher:connection_established" -> {
                onConnectionEstablished()
            }

            eventName == "pusher_internal:subscription_succeeded" ||
                eventName == "pusher:subscription_succeeded" -> {
                onSubscriptionSucceeded()
            }

            eventName == "pusher:ping" -> {
                webSocket.send(PUSHER_PONG_FRAME)
            }

            eventName == "pusher:pong" -> {
                // Keepalive acknowledged
            }

            eventName == "pusher:error" -> {
                val dataObj = unwrapPusherDataObject(outer["data"])
                val errorCode = dataObj?.int("code", 0) ?: outer.int("code", 0)
                if (errorCode == PUSHER_ERROR_APP_DOES_NOT_EXIST) {
                    onKeyRotation4001()
                } else {
                    val errMsg = dataObj?.str("message").orEmpty().ifBlank { "Kick Pusher error ($errorCode)" }
                    _events.tryEmit(DanmakuEvent.Error(errMsg))
                }
            }

            eventName == CHAT_MESSAGE_EVENT_NAME ||
                eventName.endsWith("\\ChatMessageEvent") ||
                eventName.endsWith(".ChatMessageEvent") -> {
                val parsed = parseChatMessageFrame(outer, ::rememberMessageUuid)
                if (parsed != null) {
                    _events.tryEmit(DanmakuEvent.Message(parsed))
                }
            }
        }
    }

    private fun rememberMessageUuid(uuid: String): Boolean {
        if (uuid.isEmpty()) return true
        synchronized(seenMessageUuids) {
            if (!seenMessageUuidSet.add(uuid)) return false
            if (seenMessageUuids.size >= MAX_SEEN_UUIDS) {
                val evicted = seenMessageUuids.removeFirst()
                seenMessageUuidSet.remove(evicted)
            }
            seenMessageUuids.addLast(uuid)
            return true
        }
    }

    companion object {
        const val DEFAULT_PING_INTERVAL_MS = 50_000L
        const val DEFAULT_POPULARITY_INTERVAL_MS = 45_000L
        const val PUSHER_ERROR_APP_DOES_NOT_EXIST = 4001

        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 20_000L
        private const val STABLE_SESSION_THRESHOLD_MS = 15_000L
        private const val MAX_IMMEDIATE_4001_ROTATIONS = 2
        private const val MAX_SEEN_UUIDS = 128

        private const val CHAT_MESSAGE_EVENT_NAME = "App\\Events\\ChatMessageEvent"
        internal const val PUSHER_PING_FRAME = """{"event":"pusher:ping","data":{}}"""
        private const val PUSHER_PONG_FRAME = """{"event":"pusher:pong","data":{}}"""

        private val messageIdSequence = AtomicLong(1L)
        private val emoteTagRegex = Regex("""\[emote:\d+:([^\]]+)]""")

        fun buildDefaultPusherWsUrl(credentials: KickPusherCredentials): String =
            "wss://ws-${credentials.cluster}.pusher.com/app/${credentials.appKey}?protocol=7&client=js&version=8.4.0&flash=false"

        internal fun buildSubscribeFrame(chatroomId: String): String =
            """{"event":"pusher:subscribe","data":{"auth":"","channel":"chatrooms.${chatroomId.trim()}.v2"}}"""

        internal fun unwrapPusherDataObject(dataElement: JsonElement?): JsonObject? {
            if (dataElement == null) return null
            if (dataElement is JsonObject) return dataElement
            if (dataElement is JsonPrimitive) {
                val raw = dataElement.content.trim()
                if (raw.startsWith("{")) {
                    return KickJson.parseObjectOrNull(raw)
                }
            }
            return null
        }

        /**
         * Decodes a Pusher `App\Events\ChatMessageEvent` envelope (supports double-encoded JSON string `data`
         * as well as direct `JsonObject` `data`).
         */
        internal fun parseChatMessageFrame(
            outerFrame: JsonObject,
            uuidFilter: (String) -> Boolean = { true }
        ): DanmakuMessage? {
            val inner = unwrapPusherDataObject(outerFrame["data"]) ?: return null
            val uuid = inner.str("id").trim()
            if (uuid.isNotEmpty() && !uuidFilter(uuid)) {
                return null
            }

            val senderObj = inner.obj("sender")
            val userName = KickJson.firstNonBlank(
                senderObj?.str("username"),
                senderObj?.str("slug"),
                "KickUser"
            )
            val colorHex = senderObj?.obj("identity")?.str("color").orEmpty()
            val colorRgb = parseHexColorRgb(colorHex, defaultRgb = 0xFFFFFF)

            val rawContent = inner.str("content")
            val cleanedBody = cleanAndFoldEmotes(rawContent)
            if (cleanedBody.isEmpty()) return null

            val msgType = inner.str("type").trim().lowercase(Locale.ROOT)
            val origUser = if (msgType == "reply") {
                inner.obj("metadata")?.obj("original_sender")?.str("username").orEmpty().trim()
            } else {
                ""
            }

            val finalContent = if (origUser.isNotEmpty() && !cleanedBody.startsWith("@$origUser ")) {
                "@$origUser $cleanedBody"
            } else {
                cleanedBody
            }

            return DanmakuMessage(
                id = messageIdSequence.getAndIncrement(),
                platform = Platform.KICK,
                userName = userName,
                content = finalContent,
                colorRgb = colorRgb,
                type = DanmakuType.SCROLL,
                timestampMs = System.currentTimeMillis()
            )
        }

        /**
         * Replaces Kick `[emote:\d+:([^\]]+)]` tags with `[$1]` and folds consecutive runs of >3 identical
         * emotes (whether unspaced or separated by horizontal spaces) down to at most 3.
         */
        internal fun cleanAndFoldEmotes(rawContent: String): String {
            if (rawContent.isEmpty()) return ""
            val matches = emoteTagRegex.findAll(rawContent).toList()
            if (matches.isEmpty()) {
                return NetworkClientFactory.htmlUnescape(rawContent).trim()
            }

            val sb = StringBuilder(rawContent.length)
            var lastEnd = 0
            var prevEmoteName: String? = null
            var consecutiveRun = 0

            for (match in matches) {
                val gap = rawContent.substring(lastEnd, match.range.first)
                val emoteName = match.groupValues[1].trim()
                val gapIsHorizontalWhitespace = gap.all { it == ' ' || it == '\t' }

                if (prevEmoteName != null && emoteName == prevEmoteName && gapIsHorizontalWhitespace) {
                    consecutiveRun++
                    if (consecutiveRun <= 3) {
                        sb.append(gap)
                        sb.append('[').append(emoteName).append(']')
                    }
                    // When consecutiveRun > 3, omit both `gap` and the surplus emote token
                } else {
                    consecutiveRun = 1
                    prevEmoteName = emoteName
                    sb.append(gap)
                    sb.append('[').append(emoteName).append(']')
                }
                lastEnd = match.range.last + 1
            }

            if (lastEnd < rawContent.length) {
                sb.append(rawContent.substring(lastEnd))
            }
            return NetworkClientFactory.htmlUnescape(sb.toString()).trim()
        }

        internal fun parseHexColorRgb(rawColor: String, defaultRgb: Int = 0xFFFFFF): Int =
            LiveTextUtils.parseHexColorRgb(rawColor, defaultColor = defaultRgb)
    }
}
