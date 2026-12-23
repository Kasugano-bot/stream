package io.github.kasuganobot.stream.platform.douyu

import io.github.kasuganobot.stream.core.json.FlexJson
import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.network.readUtf8Limited
import io.github.kasuganobot.stream.core.network.useCancellable
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * On-demand, auto-idling Douyu authenticated write WebSocket (`wsproxy.douyu.com`) danmaku sender.
 *
 * Connects lazily only when the user actually sends a danmaku, authenticates with `loginreq`
 * (`acf_ltkid`, `acf_stk`, `acf_uid`, `dy_did`, `vk`), sends `chatmessage`, awaits `chatres`,
 * and automatically closes the socket after [idleTimeoutMs] of inactivity so idle watching
 * consumes 0 bytes of extra RAM.
 */
internal class DouyuDanmakuSender(
    private val httpClient: OkHttpClient = NetworkClientFactory.apiClient,
    private val authStore: PlatformAuthStore? = null,
    private val json: Json = FlexJson.parser,
    private val gatewayBaseUrl: String = DEFAULT_GATEWAY_BASE_URL,
    private val fallbackWsUrl: String = DEFAULT_WSPROXY_URL,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sendAckTimeoutMs: Long = SEND_ACK_TIMEOUT_MS
) {
    private val sendMutex = Mutex()
    private val sessionLock = Any()
    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeSession: ActiveWriteSession? = null
    private var idleCloseJob: Job? = null

    private sealed interface PendingChatResOutcome {
        data class Response(val fields: Map<String, String>) : PendingChatResOutcome
        data class Disconnected(val reason: String) : PendingChatResOutcome
    }

    private class ActiveWriteSession(
        val roomId: String,
        val authFingerprint: String,
        val webSocket: WebSocket,
        val loginResult: CompletableDeferred<LoginOutcome>,
        @Volatile var pendingChatRes: CompletableDeferred<PendingChatResOutcome>? = null,
        @Volatile var isClosed: Boolean = false
    )

    private sealed interface LoginOutcome {
        data object Success : LoginOutcome
        data class Failed(val result: DanmakuSendResult) : LoginOutcome
    }

    suspend fun send(
        roomId: String,
        content: String,
        rawCookie: String,
        fallbackDid: String
    ): DanmakuSendResult {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return DanmakuSendResult.Rejected("弹幕内容不能为空")
        }
        val creds = extractWriteCredentials(rawCookie, fallbackDid)
            ?: return DanmakuSendResult.AuthRequired(
                "当前斗鱼登录凭证缺少发言票据 (acf_ltkid / acf_stk / acf_uid)，请重新登录"
            )

        return sendMutex.withLock {
            val session = ensureSession(roomId, creds, rawCookie)
            when (val outcome = session) {
                is SessionResult.Error -> outcome.result
                is SessionResult.Ready -> {
                    val active = outcome.session
                    val chatResDeferred = CompletableDeferred<PendingChatResOutcome>()
                    val registered = synchronized(sessionLock) {
                        if (active.isClosed || activeSession !== active) {
                            false
                        } else {
                            active.pendingChatRes = chatResDeferred
                            true
                        }
                    }
                    if (!registered) {
                        closeSessionIfCurrent(active, "session_closed")
                        return@withLock DanmakuSendResult.NetworkError("斗鱼发言通道已断开，请重试")
                    }
                    var awaitingUnmatchedAck = false
                    try {
                        val nowMs = clockMs()
                        val packet = DouyuSttCodec.encodePacket(
                            buildChatMessageStt(
                                content = trimmed,
                                did = creds.did,
                                uid = creds.uid,
                                nowMs = nowMs
                            )
                        )
                        val enqueued = active.webSocket.send(packet.toByteString())
                        if (!enqueued) {
                            synchronized(sessionLock) {
                                if (active.pendingChatRes === chatResDeferred) {
                                    active.pendingChatRes = null
                                }
                            }
                            closeSessionIfCurrent(active, "send_enqueue_failed")
                            return@withLock DanmakuSendResult.NetworkError("斗鱼发言通道已断开，请重试")
                        }
                        awaitingUnmatchedAck = true
                        scheduleIdleClose()
                        val ackOutcome = withTimeoutOrNull(sendAckTimeoutMs) {
                            chatResDeferred.await()
                        }
                        when (ackOutcome) {
                            null -> {
                                // Douyu STT `chatres` has no client sequence ID; tear down this
                                // WebSocket immediately so a late `chatres` from this send can
                                // never be misattributed to a subsequent message on the same socket.
                                awaitingUnmatchedAck = false
                                closeSessionIfCurrent(active, "chatres_timeout")
                                DanmakuSendResult.DeliveryUncertain(
                                    "弹幕已发出但等待确认超时，送达状态未知，请勿重复发送"
                                )
                            }
                            is PendingChatResOutcome.Disconnected -> {
                                awaitingUnmatchedAck = false
                                closeSessionIfCurrent(active, "session_disconnected")
                                DanmakuSendResult.DeliveryUncertain(
                                    "弹幕已发出但连接中断，送达状态未知，请勿重复发送"
                                )
                            }
                            is PendingChatResOutcome.Response -> {
                                awaitingUnmatchedAck = false
                                parseChatRes(ackOutcome.fields, rawCookie)
                            }
                        }
                    } finally {
                        synchronized(sessionLock) {
                            if (active.pendingChatRes === chatResDeferred) {
                                active.pendingChatRes = null
                            }
                        }
                        if (awaitingUnmatchedAck) {
                            // Caller was cancelled before this send's `chatres` arrived; close
                            // the socket so its late `chatres` cannot match the next send.
                            closeSessionIfCurrent(active, "chatres_unmatched")
                        }
                    }
                }
            }
        }
    }

    fun close() {
        closeActiveSession()
    }

    private sealed interface SessionResult {
        data class Ready(val session: ActiveWriteSession) : SessionResult
        data class Error(val result: DanmakuSendResult) : SessionResult
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun ensureSession(
        roomId: String,
        creds: WriteCredentials,
        rawCookie: String
    ): SessionResult {
        val existing = synchronized(sessionLock) { activeSession }
        if (existing != null &&
            !existing.isClosed &&
            existing.roomId == roomId &&
            existing.authFingerprint == creds.fingerprint &&
            existing.loginResult.isCompleted
        ) {
            val prevLogin = runCatching { existing.loginResult.getCompleted() }.getOrNull()
            if (prevLogin is LoginOutcome.Success) {
                scheduleIdleClose()
                return SessionResult.Ready(existing)
            }
        }

        closeActiveSession()

        val wsUrl = resolveGatewayWsUrl(roomId, rawCookie)
        val loginDeferred = CompletableDeferred<LoginOutcome>()
        val closedBeforeAttach = AtomicBoolean(false)
        val sessionRef = AtomicReference<ActiveWriteSession?>(null)

        val request = Request.Builder()
            .url(wsUrl)
            .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
            .header("Origin", "https://www.douyu.com")
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val attached = sessionRef.get()
                if (attached != null && !synchronized(sessionLock) { isSessionActiveLocked(attached, webSocket) }) {
                    return
                }
                val nowSec = clockMs() / 1_000L
                val loginPacket = DouyuSttCodec.encodePacket(
                    buildAuthenticatedLoginReqStt(
                        roomId = roomId,
                        creds = creds,
                        nowSec = nowSec
                    )
                )
                if (!webSocket.send(loginPacket.toByteString())) {
                    loginDeferred.complete(
                        LoginOutcome.Failed(DanmakuSendResult.NetworkError("斗鱼发言握手发送失败"))
                    )
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val packets = DouyuSttCodec.decodeAllPackets(bytes.toByteArray())
                for (stt in packets) {
                    val map = DouyuSttCodec.parseMap(stt)
                    when (map["type"]) {
                        "loginres" -> {
                            val attached = sessionRef.get()
                            if (attached != null && !synchronized(sessionLock) { isSessionActiveLocked(attached, webSocket) }) {
                                return
                            }
                            val nowSec = clockMs() / 1_000L
                            val keepLive = DouyuSttCodec.encodePacket(
                                "type@=keeplive/vbw@=0/cdn@=hs-h5/tick@=$nowSec/kd@=/"
                            )
                            webSocket.send(keepLive.toByteString())
                            loginDeferred.complete(LoginOutcome.Success)
                        }

                        "pingreq" -> {
                            val attached = sessionRef.get()
                            if (attached != null && !synchronized(sessionLock) { isSessionActiveLocked(attached, webSocket) }) {
                                return
                            }
                            webSocket.send(DouyuSttCodec.encodePacket("type@=mrkl/").toByteString())
                        }

                        "chatres" -> {
                            val pending = synchronized(sessionLock) {
                                val s = sessionRef.get()
                                if (isSessionActiveLocked(s, webSocket)) {
                                    val p = s!!.pendingChatRes
                                    s.pendingChatRes = null
                                    p
                                } else {
                                    null
                                }
                            }
                            pending?.complete(PendingChatResOutcome.Response(map))
                        }

                        "error" -> {
                            val errResult = parseErrorPacket(map, rawCookie)
                            if (!loginDeferred.isCompleted) {
                                val attached = sessionRef.get()
                                if (attached == null || synchronized(sessionLock) { isSessionActiveLocked(attached, webSocket) }) {
                                    loginDeferred.complete(LoginOutcome.Failed(errResult))
                                }
                            } else {
                                val pending = synchronized(sessionLock) {
                                    val s = sessionRef.get()
                                    if (isSessionActiveLocked(s, webSocket)) {
                                        val p = s!!.pendingChatRes
                                        s.pendingChatRes = null
                                        p
                                    } else {
                                        null
                                    }
                                }
                                pending?.complete(PendingChatResOutcome.Response(map))
                            }
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val pending = synchronized(sessionLock) {
                    val s = sessionRef.get()
                    if (s == null) {
                        closedBeforeAttach.set(true)
                        null
                    } else {
                        s.isClosed = true
                        if (activeSession === s && s.webSocket === webSocket) {
                            activeSession = null
                            idleCloseJob?.cancel()
                            idleCloseJob = null
                        }
                        val p = s.pendingChatRes
                        s.pendingChatRes = null
                        p
                    }
                }
                if (!loginDeferred.isCompleted) {
                    loginDeferred.complete(
                        LoginOutcome.Failed(DanmakuSendResult.NetworkError("斗鱼发言连接已关闭 ($code)"))
                    )
                }
                pending?.complete(PendingChatResOutcome.Disconnected("斗鱼发言连接已关闭 ($code)"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val pending = synchronized(sessionLock) {
                    val s = sessionRef.get()
                    if (s == null) {
                        closedBeforeAttach.set(true)
                        null
                    } else {
                        s.isClosed = true
                        if (activeSession === s && s.webSocket === webSocket) {
                            activeSession = null
                            idleCloseJob?.cancel()
                            idleCloseJob = null
                        }
                        val p = s.pendingChatRes
                        s.pendingChatRes = null
                        p
                    }
                }
                if (!loginDeferred.isCompleted) {
                    loginDeferred.complete(
                        LoginOutcome.Failed(
                            DanmakuSendResult.NetworkError("斗鱼发言连接异常: ${t.message ?: "网络错误"}")
                        )
                    )
                }
                pending?.complete(
                    PendingChatResOutcome.Disconnected("斗鱼发言连接异常: ${t.message ?: "网络错误"}")
                )
            }
        }

        val ws = httpClient.newWebSocket(request, listener)
        val newSession = ActiveWriteSession(
            roomId = roomId,
            authFingerprint = creds.fingerprint,
            webSocket = ws,
            loginResult = loginDeferred
        )
        synchronized(sessionLock) {
            sessionRef.set(newSession)
            if (closedBeforeAttach.get()) {
                newSession.isClosed = true
            } else {
                activeSession = newSession
            }
        }

        val loginOutcome = try {
            withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                loginDeferred.await()
            }
        } catch (ce: CancellationException) {
            closeSessionIfCurrent(newSession, "login_cancelled")
            throw ce
        } ?: run {
            closeSessionIfCurrent(newSession, "handshake_timeout")
            return SessionResult.Error(DanmakuSendResult.NetworkError("斗鱼发言鉴权握手超时"))
        }

        return when (loginOutcome) {
            is LoginOutcome.Success -> {
                if (synchronized(sessionLock) { newSession.isClosed || activeSession !== newSession }) {
                    closeSessionIfCurrent(newSession, "closed_during_handshake")
                    SessionResult.Error(DanmakuSendResult.NetworkError("斗鱼发言连接已关闭"))
                } else {
                    scheduleIdleClose()
                    SessionResult.Ready(newSession)
                }
            }
            is LoginOutcome.Failed -> {
                closeSessionIfCurrent(newSession, "handshake_failed")
                SessionResult.Error(loginOutcome.result)
            }
        }
    }

    private fun isSessionActiveLocked(session: ActiveWriteSession?, webSocket: WebSocket): Boolean {
        if (session == null) return false
        return !session.isClosed && activeSession === session && session.webSocket === webSocket
    }

    private fun scheduleIdleClose() {
        synchronized(sessionLock) {
            idleCloseJob?.cancel()
            val current = activeSession
            if (current == null || current.isClosed) {
                idleCloseJob = null
                return
            }
            idleCloseJob = idleScope.launch {
                delay(idleTimeoutMs)
                closeSessionIfCurrent(current, "Idle close")
            }
        }
    }

    private fun closeSessionIfCurrent(expected: ActiveWriteSession, reason: String) {
        val pending: CompletableDeferred<PendingChatResOutcome>?
        val shouldCloseSocket: Boolean
        synchronized(sessionLock) {
            val isCurrent = activeSession === expected
            if (isCurrent) {
                idleCloseJob?.cancel()
                idleCloseJob = null
                activeSession = null
            }
            val wasAlreadyClosed = expected.isClosed
            expected.isClosed = true
            pending = expected.pendingChatRes
            expected.pendingChatRes = null
            shouldCloseSocket = isCurrent || !wasAlreadyClosed
        }
        pending?.complete(PendingChatResOutcome.Disconnected("斗鱼发言通道已关闭"))
        if (shouldCloseSocket) {
            try {
                expected.webSocket.close(1000, reason)
            } catch (_: Throwable) {
            }
        }
    }

    private fun closeActiveSession(reason: String = "Idle close") {
        val old: ActiveWriteSession?
        val pending: CompletableDeferred<PendingChatResOutcome>?
        synchronized(sessionLock) {
            idleCloseJob?.cancel()
            idleCloseJob = null
            val current = activeSession
            activeSession = null
            old = current
            if (current != null) {
                current.isClosed = true
                pending = current.pendingChatRes
                current.pendingChatRes = null
            } else {
                pending = null
            }
        }
        if (old != null) {
            pending?.complete(PendingChatResOutcome.Disconnected("斗鱼发言通道已关闭"))
            try {
                old.webSocket.close(1000, reason)
            } catch (_: Throwable) {
            }
        }
    }

    internal suspend fun resolveGatewayWsUrl(roomId: String, rawCookie: String): String {
        if (gatewayBaseUrl.isBlank()) return fallbackWsUrl
        return try {
            withContext(Dispatchers.IO) {
                val url = "${gatewayBaseUrl.trimEnd('/')}/$roomId?isH5=1"
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(ByteArray(0).toRequestBody(null))
                    .header("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .header("Referer", "https://www.douyu.com/$roomId")
                    .header("Origin", "https://www.douyu.com")
                if (rawCookie.isNotBlank()) {
                    reqBuilder.header("Cookie", rawCookie)
                }
                httpClient.newCall(reqBuilder.build()).useCancellable { resp ->
                    if (!resp.isSuccessful) return@useCancellable fallbackWsUrl
                    val body = resp.body.readUtf8Limited(MAX_GATEWAY_JSON_BYTES, "Douyu gateway")
                    parseGatewayWsUrl(body) ?: fallbackWsUrl
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            fallbackWsUrl
        }
    }

    internal fun parseGatewayWsUrl(bodyText: String): String? {
        val root = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull() ?: return null
        val data = root["data"] as? JsonObject ?: return null
        val wssArr = runCatching { data["wss"]?.jsonArray }.getOrNull() ?: return null
        for (item in wssArr) {
            val obj = runCatching { item.jsonObject }.getOrNull() ?: continue
            val domain = obj["domain"]?.jsonPrimitive?.content?.trim().orEmpty()
            val port = obj["port"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (domain.isNotEmpty() && port.isNotEmpty()) {
                return "wss://$domain:$port"
            }
        }
        return null
    }

    private fun parseChatRes(map: Map<String, String>, rawCookie: String): DanmakuSendResult {
        if (map["type"] == "error") {
            return parseErrorPacket(map, rawCookie)
        }
        val codeStr = map["res"] ?: map["code"] ?: "0"
        val code = codeStr.toIntOrNull() ?: -1
        if (code == 0) {
            return DanmakuSendResult.Success(serverMessageId = map["cid"].orEmpty())
        }
        val serverMsg = map["msg"]?.ifBlank { map["reason"] }.orEmpty().trim()
        return mapDouyuErrorCode(code, serverMsg, rawCookie)
    }

    private fun parseErrorPacket(map: Map<String, String>, rawCookie: String): DanmakuSendResult {
        val code = map["code"]?.toIntOrNull() ?: -1
        val serverMsg = map["msg"].orEmpty().trim()
        return mapDouyuErrorCode(code, serverMsg, rawCookie)
    }

    private fun mapDouyuErrorCode(
        code: Int,
        serverMsg: String,
        rawCookie: String
    ): DanmakuSendResult {
        return when (code) {
            51, 101, 102, 104 -> {
                if (rawCookie.isNotBlank()) {
                    authStore?.notifyAuthAnomaly(Platform.DOUYU, rawCookie, "douyu_send_danmaku_$code")
                }
                DanmakuSendResult.AuthExpired(
                    serverMsg.ifBlank { "斗鱼登录状态已失效，请重新登录" }
                )
            }
            205, 351, 352 -> DanmakuSendResult.RateLimited(
                message = serverMsg.ifBlank { "发言频率过快，请稍后再试" },
                retryAfterMs = 3_000L
            )
            52, 53 -> DanmakuSendResult.Rejected(serverMsg.ifBlank { "您在该直播间已被禁言" })
            207, 208 -> DanmakuSendResult.Rejected(serverMsg.ifBlank { "斗鱼账号需完成手机绑定/实名认证后才可发言" })
            350 -> DanmakuSendResult.Rejected(serverMsg.ifBlank { "弹幕包含违规或敏感内容，未发出" })
            else -> DanmakuSendResult.Rejected(
                serverMsg.ifBlank { "斗鱼弹幕发送失败 (code=$code)" }
            )
        }
    }

    internal data class WriteCredentials(
        val uid: String,
        val username: String,
        val ltkid: String,
        val stk: String,
        val biz: String,
        val did: String
    ) {
        val fingerprint: String
            get() = "$uid:${ltkid.hashCode()}:${stk.hashCode()}:$did"
    }

    companion object {
        const val DEFAULT_GATEWAY_BASE_URL = "https://www.douyu.com/lapi/live/gateway/web"
        const val DEFAULT_WSPROXY_URL = "wss://wsproxy.douyu.com:6671"
        private const val VK_SECRET = "r5*^5;}2#\${XF[h+;'./.Q'1;,-]f'p["
        private const val DEFAULT_IDLE_TIMEOUT_MS = 90_000L
        private const val HANDSHAKE_TIMEOUT_MS = 6_000L
        private const val SEND_ACK_TIMEOUT_MS = 6_000L
        private const val MAX_GATEWAY_JSON_BYTES = 512 * 1024

        internal fun generateVk(nowSec: Long, did: String): String =
            NetworkClientFactory.md5Hex("${nowSec}${VK_SECRET}${did}")

        internal fun extractWriteCredentials(
            rawCookie: String?,
            fallbackDid: String
        ): WriteCredentials? {
            if (rawCookie.isNullOrBlank()) return null
            val fields = DouyuCookieSanitizer.parseCookieMap(rawCookie)
            val ltkid = fields["acf_ltkid"]?.trim().orEmpty()
            val stk = fields["acf_stk"]?.trim().orEmpty()
            val uid = DouyuCookieSanitizer.extractUid(rawCookie).trim()
            if (ltkid.isEmpty() || stk.isEmpty() || uid.isEmpty()) {
                return null
            }
            val username = fields["acf_username"]?.trim().orEmpty().ifEmpty { uid }
            val biz = fields["acf_biz"]?.trim().orEmpty().ifEmpty { "1" }
            val did = fields["dy_did"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: fields["acf_did"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackDid.trim().ifEmpty { DouyuCookieSanitizer.DEFAULT_GUEST_DID }
            return WriteCredentials(
                uid = uid,
                username = username,
                ltkid = ltkid,
                stk = stk,
                biz = biz,
                did = did
            )
        }

        internal fun buildAuthenticatedLoginReqStt(
            roomId: String,
            creds: WriteCredentials,
            nowSec: Long
        ): String {
            val vk = generateVk(nowSec, creds.did)
            val dfl = "sn@A=105@Sss@A=1"
            return buildString {
                append("type@=loginreq/")
                append("roomid@=").append(DouyuSttCodec.escape(roomId)).append('/')
                append("dfl@=").append(DouyuSttCodec.escape(dfl)).append('/')
                append("username@=").append(DouyuSttCodec.escape(creds.username)).append('/')
                append("password@=/")
                append("ltkid@=").append(DouyuSttCodec.escape(creds.ltkid)).append('/')
                append("biz@=").append(DouyuSttCodec.escape(creds.biz)).append('/')
                append("stk@=").append(DouyuSttCodec.escape(creds.stk)).append('/')
                append("devid@=").append(DouyuSttCodec.escape(creds.did)).append('/')
                append("ct@=0/")
                append("pt@=2/")
                append("cvr@=0/")
                append("tvr@=7/")
                append("apd@=/")
                append("rt@=").append(nowSec).append('/')
                append("vk@=").append(vk).append('/')
                append("ver@=20220825/")
                append("aver@=218101901/")
                append("dmbt@=chrome/")
                append("dmbv@=123/")
            }
        }

        internal fun buildChatMessageStt(
            content: String,
            did: String,
            uid: String,
            nowMs: Long
        ): String {
            val tts = nowMs / 1_000L
            val cst = nowMs + 8_500L
            return buildString {
                append("type@=chatmessage/")
                append("pe@=0/")
                append("content@=").append(DouyuSttCodec.escape(content)).append('/')
                append("col@=0/")
                append("dy@=").append(DouyuSttCodec.escape(did)).append('/')
                append("sender@=").append(DouyuSttCodec.escape(uid)).append('/')
                append("ifs@=0/")
                append("nc@=0/")
                append("dat@=0/")
                append("rev@=0/")
                append("tts@=").append(tts).append('/')
                append("admzq@=0/")
                append("cst@=").append(cst).append('/')
            }
        }
    }
}
