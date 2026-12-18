package io.github.kasuganobot.stream.ui.webview

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.kasuganobot.stream.platform.douyin.DouyinCookieHelper
import io.github.kasuganobot.stream.platform.douyin.DouyinCrypto
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayInputStream

/**
 * Process-isolated (`android:process=":login"`), zero-UI headless WebView service for silent
 * Douyin live danmaku sending.
 *
 * Design goals:
 * - Zero popup / zero Activity switch: the main video player continues uninterrupted.
 * - Zero unsigned HTTP writes: Douyin's own official page JS SDK signs `/webcast/room/chat/`
 *   with session-bound `bd-ticket-guard` + `x-tt-session-dtrait`, preventing account revocation.
 * - Zero WebView in main process: Chromium runs strictly inside `:login`, uses a desktop
 *   `1280×800` 1.0x density configuration so Douyin mounts the desktop chat composer, triggers
 *   `__pace_load_deferred_scripts()` immediately so hydration never stalls waiting on blocked
 *   video streams, blocks all video/audio/image/font traffic, reuses the warm page while chatting,
 *   and terminates `:login` via [IsolatedProcessLifecycle] as soon as unbound.
 */
class DouyinSilentChatService : Service() {

    private data class PendingRequest(
        val requestId: Long,
        val webRid: String,
        val text: String,
        val replyTo: Messenger?,
        val startedAtMs: Long,
        var pageFinishedAtMs: Long = 0L,
        var loginWallHits: Int = 0,
        var submitDispatched: Boolean = false,
        var warmReloadAttempted: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private var webView: WebView? = null
    private var loadedWebRid: String? = null
    private var loadedCookieHash: Int? = null
    private var isPageLoaded: Boolean = false
    private var activeRequest: PendingRequest? = null

    private val incomingMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            when (msg.what) {
                DouyinSilentChatProtocol.MSG_SEND_DANMAKU -> {
                    handleSendMessage(msg.data, msg.replyTo)
                    true
                }
                DouyinSilentChatProtocol.MSG_WARM_ROOM -> {
                    handleWarmRoom(msg.data)
                    true
                }
                DouyinSilentChatProtocol.MSG_CLOSE_SESSION -> {
                    tearDownWebView("client_close")
                    true
                }
                else -> false
            }
        }
    )

    private val hydrationNudgeRunnable = Runnable {
        if (webView != null && loadedWebRid != null) {
            webView?.evaluateJavascript(TRIGGER_HYDRATION_JS, null)
        }
    }

    private val requestTimeoutRunnable = Runnable {
        val req = activeRequest ?: return@Runnable
        Log.w(TAG, "Request #${req.requestId} timed out (submitted=${req.submitDispatched}, loaded=$isPageLoaded)")
        if (req.submitDispatched) {
            finishActiveRequest(
                status = DouyinSilentChatProtocol.STATUS_UNCONFIRMED,
                message = "未收到抖音服务端确认，请先查看聊天区，勿连续重发"
            )
        } else {
            invalidateLoadedPage()
            finishActiveRequest(
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "抖音后台聊天通道加载超时，请稍后重试"
            )
        }
    }

    private val composerPollRunnable = object : Runnable {
        override fun run() {
            val req = activeRequest ?: return
            if (req.submitDispatched) return
            val wv = webView ?: return
            val elapsed = SystemClock.elapsedRealtime() - req.startedAtMs
            if (elapsed >= COMPOSER_READY_TIMEOUT_MS) {
                invalidateLoadedPage()
                finishActiveRequest(
                    status = DouyinSilentChatProtocol.STATUS_ERROR,
                    message = "未能就绪抖音聊天输入框，请稍后重试"
                )
                return
            }

            wv.evaluateJavascript(DouyinSilentChatProtocol.COMPOSER_STATE_JS) { raw ->
                if (activeRequest?.requestId != req.requestId || req.submitDispatched) return@evaluateJavascript
                handleComposerProbeResult(req, raw)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        IsolatedProcessLifecycle.onComponentCreated()
        Log.i(TAG, "DouyinSilentChatService created in :login process")
    }

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        tearDownWebView("onUnbind")
        return false
    }

    override fun onDestroy() {
        tearDownWebView("onDestroy")
        super.onDestroy()
        IsolatedProcessLifecycle.onComponentDestroyed()
        Log.i(TAG, "DouyinSilentChatService destroyed")
    }

    private fun handleWarmRoom(data: Bundle?) {
        if (activeRequest != null) return
        val rawRid = data?.getString(DouyinSilentChatProtocol.KEY_WEB_RID).orEmpty()
        val rawCookie = data?.getString(DouyinSilentChatProtocol.KEY_COOKIE).orEmpty()
        val cleanRid = rawRid.trim().removePrefix("https://live.douyin.com/").trim('/')
        if (cleanRid.isEmpty()) return

        val cookieHash = rawCookie.hashCode()
        val alreadyTargeting = webView != null && loadedWebRid == cleanRid && loadedCookieHash == cookieHash
        if (alreadyTargeting) return

        val wv = ensureWebView()
        wv.onResume()
        wv.resumeTimers()

        if (loadedCookieHash != cookieHash) {
            seedCookiesForDouyin(rawCookie)
            loadedCookieHash = cookieHash
        }

        loadedWebRid = cleanRid
        isPageLoaded = false
        Log.i(TAG, "Pre-warming silent room=$cleanRid")
        wv.loadUrl("https://live.douyin.com/$cleanRid")
        scheduleHydrationNudges()
    }

    private fun handleSendMessage(data: Bundle?, replyTo: Messenger?) {
        val requestId = data?.getLong(DouyinSilentChatProtocol.KEY_REQUEST_ID, 0L) ?: 0L
        val rawRid = data?.getString(DouyinSilentChatProtocol.KEY_WEB_RID).orEmpty()
        val rawCookie = data?.getString(DouyinSilentChatProtocol.KEY_COOKIE).orEmpty()
        val text = data?.getString(DouyinSilentChatProtocol.KEY_DANMAKU_TEXT).orEmpty().trim()

        val cleanRid = rawRid.trim().removePrefix("https://live.douyin.com/").trim('/')
        if (requestId <= 0L || cleanRid.isEmpty() || text.isEmpty()) {
            sendReply(
                replyTo = replyTo,
                requestId = requestId,
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "发送参数不完整"
            )
            return
        }
        if (activeRequest != null) {
            sendReply(
                replyTo = replyTo,
                requestId = requestId,
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "上一条抖音弹幕正在确认中，请稍候"
            )
            return
        }

        val hadWebView = webView != null
        val wv = ensureWebView()
        wv.onResume()
        wv.resumeTimers()

        val now = SystemClock.elapsedRealtime()
        val req = PendingRequest(
            requestId = requestId,
            webRid = cleanRid,
            text = text,
            replyTo = replyTo,
            startedAtMs = now
        )
        activeRequest = req

        val cookieHash = rawCookie.hashCode()
        val cookieChanged = loadedCookieHash != cookieHash
        val alreadyTargetingRoom = hadWebView && loadedWebRid == cleanRid && !cookieChanged

        if (cookieChanged) {
            seedCookiesForDouyin(rawCookie)
            loadedCookieHash = cookieHash
        }

        mainHandler.removeCallbacks(composerPollRunnable)
        mainHandler.removeCallbacks(requestTimeoutRunnable)

        if (alreadyTargetingRoom) {
            if (isPageLoaded) {
                req.pageFinishedAtMs = now
            }
            Log.i(TAG, "Reusing warm/loading room=$cleanRid loaded=$isPageLoaded req=#$requestId")
            mainHandler.postDelayed(
                requestTimeoutRunnable,
                if (isPageLoaded) WARM_REQUEST_TIMEOUT_MS else COLD_REQUEST_TIMEOUT_MS
            )
            mainHandler.post(composerPollRunnable)
        } else {
            Log.i(TAG, "Cold load for room=$cleanRid req=#$requestId")
            loadedWebRid = cleanRid
            isPageLoaded = false
            mainHandler.postDelayed(requestTimeoutRunnable, COLD_REQUEST_TIMEOUT_MS)
            wv.loadUrl("https://live.douyin.com/$cleanRid")
            mainHandler.postDelayed(composerPollRunnable, INITIAL_POLL_DELAY_MS)
        }
    }

    private fun scheduleHydrationNudges() {
        mainHandler.removeCallbacks(hydrationNudgeRunnable)
        mainHandler.postDelayed(hydrationNudgeRunnable, 1_500L)
        mainHandler.postDelayed(hydrationNudgeRunnable, 3_500L)
        mainHandler.postDelayed(hydrationNudgeRunnable, 6_000L)
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun ensureWebView(): WebView {
        webView?.let { return it }

        // Force desktop 1.0x density (160 dpi) with 1280×800 CSS viewport so live.douyin.com
        // mounts the full desktop chat sidebar regardless of host phone screen DPI, while keeping
        // Chromium's backing tile surface compact.
        val desktopConfig = Configuration(resources.configuration).apply {
            densityDpi = DisplayMetrics.DENSITY_MEDIUM
            screenWidthDp = OFFSCREEN_WIDTH_PX
            screenHeightDp = OFFSCREEN_HEIGHT_PX
            smallestScreenWidthDp = OFFSCREEN_HEIGHT_PX
        }
        val themedContext = ContextThemeWrapper(
            createConfigurationContext(desktopConfig),
            android.R.style.Theme_DeviceDefault
        )
        val wv = WebView(themedContext).apply {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = false
                blockNetworkImage = true
                mediaPlaybackRequiresUserGesture = true
                useWideViewPort = false
                loadWithOverviewMode = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = DouyinCrypto.DOUYIN_USER_AGENT
            }
            setInitialScale(100)

            val wSpec = View.MeasureSpec.makeMeasureSpec(OFFSCREEN_WIDTH_PX, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(OFFSCREEN_HEIGHT_PX, View.MeasureSpec.EXACTLY)
            measure(wSpec, hSpec)
            layout(0, 0, OFFSCREEN_WIDTH_PX, OFFSCREEN_HEIGHT_PX)

            addJavascriptInterface(JsBridge(), DouyinSilentChatProtocol.JS_BRIDGE_NAME)

            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.cancel()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.cancel()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    result?.cancel()
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean = PlatformWebLoginHelper.shouldBlockNavigationScheme(request?.url?.scheme)

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    val accept = request.requestHeaders?.get("Accept")
                        ?: request.requestHeaders?.get("accept")
                    if (DouyinSilentChatProtocol.shouldBlockSilentResource(
                            host = uri.host.orEmpty(),
                            path = uri.encodedPath.orEmpty(),
                            acceptHeader = accept
                        )
                    ) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            204,
                            "No Content",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    return null
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    view?.evaluateJavascript(DouyinSilentChatProtocol.NO_MEDIA_JS, null)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    view?.evaluateJavascript(DouyinSilentChatProtocol.NO_MEDIA_JS, null)
                    view?.evaluateJavascript(TRIGGER_HYDRATION_JS, null)
                    val targetRid = loadedWebRid
                    if (!targetRid.isNullOrBlank() && url.orEmpty().contains("live.douyin.com")) {
                        isPageLoaded = true
                        activeRequest?.let { req ->
                            if (req.pageFinishedAtMs == 0L) {
                                req.pageFinishedAtMs = SystemClock.elapsedRealtime()
                            }
                            if (!req.submitDispatched) {
                                mainHandler.removeCallbacks(composerPollRunnable)
                                mainHandler.postDelayed(composerPollRunnable, 200L)
                            }
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        Log.w(TAG, "Main frame load error: ${error?.errorCode} ${error?.description}")
                        invalidateLoadedPage()
                        finishActiveRequest(
                            status = DouyinSilentChatProtocol.STATUS_ERROR,
                            message = "抖音直播间页面加载失败，请检查网络"
                        )
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    Log.w(TAG, "WebView render process gone (didCrash=${detail?.didCrash()})")
                    tearDownWebView("render_process_gone")
                    return true
                }
            }
        }

        webView = wv
        return wv
    }

    private fun handleComposerProbeResult(req: PendingRequest, rawEvalResult: String?) {
        val stateObj = parseEvaluateJsonObject(rawEvalResult)
        val ready = (stateObj?.get("ready") as? JsonPrimitive)?.booleanOrNull == true
        val wall = (stateObj?.get("wall") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val note = (stateObj?.get("note") as? JsonPrimitive)?.contentOrNull.orEmpty()

        when {
            ready -> {
                req.submitDispatched = true
                mainHandler.removeCallbacks(composerPollRunnable)
                val script = DouyinSilentChatProtocol.buildSendScript(
                    requestId = req.requestId,
                    danmakuText = req.text
                )
                Log.i(
                    TAG,
                    "Composer ready for room=${req.webRid} req=#${req.requestId} in ${SystemClock.elapsedRealtime() - req.startedAtMs}ms"
                )
                webView?.evaluateJavascript(script, null)
            }

            wall == "captcha" -> {
                invalidateLoadedPage()
                finishActiveRequest(
                    status = DouyinSilentChatProtocol.STATUS_CAPTCHA_REQUIRED,
                    message = note.ifBlank { "抖音需要完成安全验证后才能发言" }
                )
            }

            wall == "limited" -> {
                finishActiveRequest(
                    status = DouyinSilentChatProtocol.STATUS_REJECTED,
                    message = note.ifBlank { "当前直播间暂不能发言" }
                )
            }

            wall == "login" -> {
                val now = SystemClock.elapsedRealtime()
                val hydrated = isPageLoaded &&
                    (req.pageFinishedAtMs > 0L && now - req.pageFinishedAtMs >= LOGIN_WALL_HYDRATION_GRACE_MS)
                if (hydrated) {
                    req.loginWallHits++
                }
                if (req.loginWallHits >= 2) {
                    invalidateLoadedPage()
                    finishActiveRequest(
                        status = DouyinSilentChatProtocol.STATUS_AUTH_EXPIRED,
                        message = "抖音登录状态已失效，请重新登录"
                    )
                } else {
                    mainHandler.postDelayed(composerPollRunnable, COMPOSER_POLL_INTERVAL_MS)
                }
            }

            else -> {
                val elapsed = SystemClock.elapsedRealtime() - req.startedAtMs
                if (isPageLoaded && !req.warmReloadAttempted && elapsed >= 15_000L && req.pageFinishedAtMs == req.startedAtMs) {
                    // Warm page lost its composer (e.g. background eviction): reload once cleanly.
                    req.warmReloadAttempted = true
                    isPageLoaded = false
                    Log.i(TAG, "Warm page composer missing, reloading room=${req.webRid}")
                    webView?.loadUrl("https://live.douyin.com/${req.webRid}")
                }
                mainHandler.postDelayed(composerPollRunnable, COMPOSER_POLL_INTERVAL_MS)
            }
        }
    }

    private fun parseEvaluateJsonObject(raw: String?): JsonObject? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return runCatching {
            val first = json.parseToJsonElement(trimmed)
            when (first) {
                is JsonObject -> first
                is JsonPrimitive -> {
                    val inner = first.contentOrNull.orEmpty()
                    if (inner.startsWith("{")) {
                        json.parseToJsonElement(inner) as? JsonObject
                    } else {
                        null
                    }
                }
                else -> null
            }
        }.getOrNull()
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onSendResult(requestId: Long, payloadJson: String) {
            mainHandler.post {
                val req = activeRequest
                if (req == null || req.requestId != requestId) return@post

                val outcome = DouyinSilentChatProtocol.classifyJsSendPayload(payloadJson)
                Log.i(
                    TAG,
                    "Send result req=#$requestId status=${outcome.status} elapsed=${SystemClock.elapsedRealtime() - req.startedAtMs}ms"
                )
                val updatedCookie = if (outcome.status == DouyinSilentChatProtocol.STATUS_SENT) {
                    harvestLiveCookies()
                } else {
                    ""
                }
                if (outcome.status == DouyinSilentChatProtocol.STATUS_AUTH_EXPIRED ||
                    outcome.status == DouyinSilentChatProtocol.STATUS_CAPTCHA_REQUIRED
                ) {
                    invalidateLoadedPage()
                }
                finishActiveRequest(
                    status = outcome.status,
                    message = outcome.message,
                    msgId = outcome.msgId,
                    updatedCookie = updatedCookie
                )
            }
        }
    }

    private fun seedCookiesForDouyin(rawCookie: String) {
        val parsed = DouyinCookieHelper.parseCookieMap(rawCookie)
        if (parsed.isEmpty()) return
        val cm = CookieManager.getInstance()
        val hosts = listOf(
            "https://live.douyin.com",
            "https://www.douyin.com",
            "https://douyin.com"
        )
        for ((k, v) in parsed) {
            if (k.equals("douyin_nick", ignoreCase = true)) continue
            val pair = "$k=$v; Path=/; Domain=.douyin.com; Secure"
            for (host in hosts) {
                cm.setCookie(host, pair)
            }
        }
        cm.flush()
    }

    private fun harvestLiveCookies(): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        return PlatformWebLoginHelper.mergeCookieStrings(
            listOf(
                cm.getCookie("https://live.douyin.com"),
                cm.getCookie("https://www.douyin.com")
            )
        )
    }

    private fun finishActiveRequest(
        status: String,
        message: String,
        msgId: String = "",
        updatedCookie: String = ""
    ) {
        val req = activeRequest ?: return
        activeRequest = null
        mainHandler.removeCallbacks(composerPollRunnable)
        mainHandler.removeCallbacks(requestTimeoutRunnable)
        sendReply(
            replyTo = req.replyTo,
            requestId = req.requestId,
            status = status,
            message = message,
            msgId = msgId,
            updatedCookie = updatedCookie
        )
    }

    private fun sendReply(
        replyTo: Messenger?,
        requestId: Long,
        status: String,
        message: String,
        msgId: String = "",
        updatedCookie: String = ""
    ) {
        val target = replyTo ?: return
        val reply = Message.obtain(null, DouyinSilentChatProtocol.MSG_SEND_RESULT).apply {
            data = Bundle().apply {
                putLong(DouyinSilentChatProtocol.KEY_REQUEST_ID, requestId)
                putString(DouyinSilentChatProtocol.KEY_RESULT_STATUS, status)
                putString(DouyinSilentChatProtocol.KEY_RESULT_MESSAGE, message)
                putString(DouyinSilentChatProtocol.KEY_RESULT_MSG_ID, msgId)
                if (updatedCookie.isNotBlank()) {
                    putString(DouyinSilentChatProtocol.KEY_UPDATED_COOKIE, updatedCookie)
                }
            }
        }
        val _ = runCatching { target.send(reply) }
    }

    private fun invalidateLoadedPage() {
        loadedWebRid = null
        isPageLoaded = false
    }

    private fun tearDownWebView(reason: String) {
        mainHandler.removeCallbacksAndMessages(null)
        if (activeRequest != null) {
            finishActiveRequest(
                status = DouyinSilentChatProtocol.STATUS_ERROR,
                message = "抖音后台发送通道已关闭"
            )
        }
        invalidateLoadedPage()
        loadedCookieHash = null
        val wv = webView
        webView = null
        if (wv != null) {
            Log.i(TAG, "Destroying headless WebView ($reason)")
            val _ = runCatching {
                wv.stopLoading()
                wv.removeJavascriptInterface(DouyinSilentChatProtocol.JS_BRIDGE_NAME)
                wv.loadUrl("about:blank")
                wv.onPause()
                wv.destroy()
            }
        }
    }

    companion object {
        private const val TAG = "DouyinSilentChat"
        private const val OFFSCREEN_WIDTH_PX = 1280
        private const val OFFSCREEN_HEIGHT_PX = 800
        private const val INITIAL_POLL_DELAY_MS = 600L
        private const val COMPOSER_POLL_INTERVAL_MS = 400L
        private const val LOGIN_WALL_HYDRATION_GRACE_MS = 900L
        private const val COMPOSER_READY_TIMEOUT_MS = 24_000L
        private const val COLD_REQUEST_TIMEOUT_MS = 32_000L
        private const val WARM_REQUEST_TIMEOUT_MS = 22_000L

        private const val TRIGGER_HYDRATION_JS =
            "(function(){try{if(document.querySelectorAll('deferred-script').length>0&&typeof window.__pace_load_deferred_scripts==='function'){window.__pace_load_deferred_scripts();}if(window.__pace_start_hydration&&typeof window.startHydration==='function'){window.startHydration();}}catch(e){}})();"
    }
}
