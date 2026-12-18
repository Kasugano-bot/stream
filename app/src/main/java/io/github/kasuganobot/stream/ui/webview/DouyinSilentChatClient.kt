package io.github.kasuganobot.stream.ui.webview

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import io.github.kasuganobot.stream.core.log.AppLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight main-process IPC client for [DouyinSilentChatService] (`android:process=":login"`).
 *
 * Imports ZERO `android.webkit.*` classes so the main player process stays 100% WebView-free.
 * Lazily binds `:login` only when the user actually sends a Douyin danmaku, reuses the warm
 * background room page for [IDLE_UNBIND_MS] while chatting, and unbinds automatically on idle,
 * room exit, backgrounding, or memory trim so `:login` terminates and returns all Chromium RAM.
 */
internal class DouyinSilentChatClient(
    private val appContext: Context,
    private val scope: CoroutineScope
) {
    private val sendMutex = Mutex()
    private val requestSeq = AtomicLong(0L)
    private val lock = Any()

    private var isBound: Boolean = false
    private var remoteMessenger: Messenger? = null
    private var bindWaiter: CompletableDeferred<Messenger?>? = null
    private var pendingRequestId: Long = 0L
    private var pendingReply: CompletableDeferred<DouyinSilentChatProtocol.SilentChatReply>? = null
    private var idleCloseJob: Job? = null

    private val replyMessenger: Messenger by lazy {
        Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                if (msg.what == DouyinSilentChatProtocol.MSG_SEND_RESULT) {
                    val bundle = msg.data
                    val reqId = bundle.getLong(DouyinSilentChatProtocol.KEY_REQUEST_ID, 0L)
                    val reply = DouyinSilentChatProtocol.SilentChatReply(
                        status = bundle.getString(DouyinSilentChatProtocol.KEY_RESULT_STATUS).orEmpty(),
                        message = bundle.getString(DouyinSilentChatProtocol.KEY_RESULT_MESSAGE).orEmpty(),
                        msgId = bundle.getString(DouyinSilentChatProtocol.KEY_RESULT_MSG_ID).orEmpty(),
                        updatedCookie = bundle.getString(DouyinSilentChatProtocol.KEY_UPDATED_COOKIE).orEmpty()
                    )
                    val target = synchronized(lock) {
                        if (reqId == pendingRequestId) {
                            pendingRequestId = 0L
                            val d = pendingReply
                            pendingReply = null
                            d
                        } else {
                            null
                        }
                    }
                    target?.complete(reply)
                    true
                } else {
                    false
                }
            }
        )
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val messenger = service?.let { Messenger(it) }
            val waiter = synchronized(lock) {
                remoteMessenger = messenger
                val w = bindWaiter
                bindWaiter = null
                w
            }
            waiter?.complete(messenger)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleRemoteGone("onServiceDisconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            handleRemoteGone("onBindingDied")
            unbindInternal(sendCloseSignal = false)
        }
    }

    suspend fun sendDanmaku(
        webRid: String,
        cookie: String,
        content: String
    ): DouyinSilentChatProtocol.SilentChatReply = sendMutex.withLock {
        cancelIdleClose()
        val remote = ensureConnected()
            ?: return@withLock DouyinSilentChatProtocol.SilentChatReply(
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "无法启动抖音后台发送通道，请稍后重试"
            )

        val reqId = requestSeq.incrementAndGet()
        val deferred = CompletableDeferred<DouyinSilentChatProtocol.SilentChatReply>()
        synchronized(lock) {
            pendingRequestId = reqId
            pendingReply = deferred
        }

        val msg = Message.obtain(null, DouyinSilentChatProtocol.MSG_SEND_DANMAKU).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong(DouyinSilentChatProtocol.KEY_REQUEST_ID, reqId)
                putString(DouyinSilentChatProtocol.KEY_WEB_RID, webRid)
                putString(DouyinSilentChatProtocol.KEY_COOKIE, cookie)
                putString(DouyinSilentChatProtocol.KEY_DANMAKU_TEXT, content)
            }
        }

        val sendError = runCatching { remote.send(msg) }.exceptionOrNull()
        if (sendError != null) {
            synchronized(lock) {
                if (pendingRequestId == reqId) {
                    pendingRequestId = 0L
                    pendingReply = null
                }
            }
            unbindInternal(sendCloseSignal = false)
            return@withLock DouyinSilentChatProtocol.SilentChatReply(
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "抖音后台通道通信失败，请重试"
            )
        }

        val reply = try {
            withTimeoutOrNull(CLIENT_RPC_TIMEOUT_MS) {
                deferred.await()
            } ?: DouyinSilentChatProtocol.SilentChatReply(
                status = DouyinSilentChatProtocol.STATUS_UNCONFIRMED,
                message = "未收到抖音服务端确认，请先查看聊天区，勿连续重发"
            )
        } finally {
            synchronized(lock) {
                if (pendingRequestId == reqId) {
                    pendingRequestId = 0L
                    pendingReply = null
                }
            }
        }

        if (reply.status == DouyinSilentChatProtocol.STATUS_AUTH_EXPIRED ||
            reply.status == DouyinSilentChatProtocol.STATUS_CAPTCHA_REQUIRED
        ) {
            // Immediately release :login so no Chromium RAM sits idle when auth or captcha blocks sending
            unbindInternal(sendCloseSignal = true)
        } else {
            scheduleIdleClose()
        }

        reply
    }

    /**
     * Lazily warms the isolated `:login` background room page when the user focuses the Douyin
     * danmaku input field, overlapping hydration with keyboard typing so sending feels instant.
     * Automatically unbinds after [IDLE_UNBIND_MS] if the user leaves without sending.
     */
    fun prewarmRoom(webRid: String, cookie: String) {
        val cleanRid = webRid.trim()
        if (cleanRid.isEmpty() || cookie.isBlank()) return
        scope.launch {
            val remote = ensureConnected() ?: return@launch
            val msg = Message.obtain(null, DouyinSilentChatProtocol.MSG_WARM_ROOM).apply {
                data = Bundle().apply {
                    putString(DouyinSilentChatProtocol.KEY_WEB_RID, cleanRid)
                    putString(DouyinSilentChatProtocol.KEY_COOKIE, cookie)
                }
            }
            val _ = runCatching { remote.send(msg) }
            scheduleIdleClose()
        }
    }

    /**
     * Unbinds [DouyinSilentChatService] immediately so the `:login` process destroys its headless
     * WebView and self-terminates within ~350 ms.
     */
    fun close() {
        cancelIdleClose()
        unbindInternal(sendCloseSignal = true)
    }

    private suspend fun ensureConnected(): Messenger? {
        synchronized(lock) {
            remoteMessenger?.let { return it }
        }
        val waiter = synchronized(lock) {
            remoteMessenger?.let { return it }
            val existing = bindWaiter
            if (existing != null) {
                existing
            } else {
                val created = CompletableDeferred<Messenger?>()
                bindWaiter = created
                val intent = Intent(appContext, DouyinSilentChatService::class.java)
                val bound = runCatching {
                    appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                }.getOrDefault(false)
                if (bound) {
                    isBound = true
                    AppLog.i("Danmaku", "Binding isolated :login silent Douyin chat service")
                } else {
                    bindWaiter = null
                    created.complete(null)
                }
                created
            }
        }
        val connected = withTimeoutOrNull(BIND_TIMEOUT_MS) { waiter.await() }
        if (connected == null) {
            unbindInternal(sendCloseSignal = false)
        }
        return connected
    }

    private fun handleRemoteGone(reason: String) {
        val (waiter, reply) = synchronized(lock) {
            remoteMessenger = null
            val w = bindWaiter
            bindWaiter = null
            val r = pendingReply
            pendingReply = null
            pendingRequestId = 0L
            w to r
        }
        waiter?.complete(null)
        reply?.complete(
            DouyinSilentChatProtocol.SilentChatReply(
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "抖音后台发送通道意外断开，请重试"
            )
        )
        AppLog.w("Danmaku", "Isolated Douyin silent chat service disconnected ($reason)")
    }

    private fun scheduleIdleClose() {
        synchronized(lock) {
            idleCloseJob?.cancel()
            idleCloseJob = scope.launch {
                delay(IDLE_UNBIND_MS)
                val hasActive = synchronized(lock) { pendingReply != null }
                if (!hasActive) {
                    AppLog.i("Danmaku", "Idle timeout reached: unbinding :login silent Douyin chat service")
                    unbindInternal(sendCloseSignal = true)
                }
            }
        }
    }

    private fun cancelIdleClose() {
        synchronized(lock) {
            idleCloseJob?.cancel()
            idleCloseJob = null
        }
    }

    private fun unbindInternal(sendCloseSignal: Boolean) {
        val (wasBound, remote, waiter, reply) = synchronized(lock) {
            val b = isBound
            isBound = false
            val m = remoteMessenger
            remoteMessenger = null
            val w = bindWaiter
            bindWaiter = null
            val r = pendingReply
            pendingReply = null
            pendingRequestId = 0L
            Quad(b, m, w, r)
        }
        waiter?.complete(null)
        reply?.complete(
            DouyinSilentChatProtocol.SilentChatReply(
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "抖音后台发送通道已关闭"
            )
        )
        if (sendCloseSignal && remote != null) {
            val _ = runCatching {
                remote.send(Message.obtain(null, DouyinSilentChatProtocol.MSG_CLOSE_SESSION))
            }
        }
        if (wasBound) {
            val _ = runCatching { appContext.unbindService(connection) }
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    companion object {
        private const val BIND_TIMEOUT_MS = 6_000L
        private const val CLIENT_RPC_TIMEOUT_MS = 36_000L
        internal const val IDLE_UNBIND_MS = 90_000L
    }
}
