package io.github.kasuganobot.stream.ui.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import io.github.kasuganobot.stream.platform.douyin.DouyinCookieHelper
import io.github.kasuganobot.stream.platform.douyin.DouyinCrypto
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Route A: Process-isolated Douyin official WebView danmaku sender (`android:process=":login"`).
 *
 * Why this exists:
 * - Douyin's `/webcast/room/chat/` endpoint enforces session-bound `bd-ticket-guard` +
 *   `x-tt-session-dtrait` device attestation headers and revokes the user's entire login session
 *   when unsigned HTTP writes are attempted.
 * - This isolated activity seeds the user's saved Douyin cookie into `live.douyin.com`, blocks
 *   duplicate video/FLV/HLS media streams so playback stays exclusively in the main player,
 *   lets Douyin's own official page JS SDK sign and submit the danmaku, intercepts the genuine
 *   `/webcast/room/chat/` JSON response, returns the verified status to the main process, and
 *   kills the `:login` process immediately upon exit so 100% of WebView RAM is reclaimed.
 */
class DouyinIsolatedChatActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var progressBar: ProgressBar? = null
    private var statusText: TextView? = null
    private var roomUrl: String = ""
    private var danmakuText: String = ""
    private var hasFinishedResult: Boolean = false
    private var autoSubmitAttempts: Int = 0

    private val autoSubmitPoller = object : Runnable {
        override fun run() {
            if (hasFinishedResult || isFinishing) return
            if (autoSubmitAttempts >= MAX_AUTO_SUBMIT_ATTEMPTS) {
                statusText?.text = "未能自动定位发送框，请在下方官方聊天区手动发送，或点右上角重填"
                return
            }
            autoSubmitAttempts++
            injectHookAndAttemptSubmit(allowAutoSubmit = true)
            mainHandler.postDelayed(this, AUTO_SUBMIT_POLL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IsolatedProcessLifecycle.onActivityCreated()

        roomUrl = intent?.getStringExtra(EXTRA_ROOM_URL).orEmpty().trim()
        val roomTitle = intent?.getStringExtra(EXTRA_ROOM_TITLE).orEmpty().trim()
        val rawCookie = intent?.getStringExtra(EXTRA_COOKIE).orEmpty()
        danmakuText = intent?.getStringExtra(EXTRA_DANMAKU_TEXT).orEmpty().trim()

        if (roomUrl.isBlank() || danmakuText.isBlank()) {
            finishWithStatus(STATUS_CANCELLED, "参数不完整")
            return
        }

        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isDark) Color.parseColor("#121316") else Color.parseColor("#FAFBFD")
        val barColor = if (isDark) Color.parseColor("#1C1E24") else Color.parseColor("#FFFFFF")
        val textColor = if (isDark) Color.parseColor("#ECEEF2") else Color.parseColor("#181A1F")
        val subTextColor = if (isDark) Color.parseColor("#A8B0BC") else Color.parseColor("#5C6470")
        val accentColor = Color.parseColor("#2563EB")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            fitsSystemWindows = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(barColor)
            setPadding(dp(8), dp(8), dp(12), dp(8))
        }

        val cancelBtn = Button(this).apply {
            text = "取消"
            setTextColor(textColor)
            setBackgroundColor(Color.TRANSPARENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setOnClickListener {
                finishWithStatus(STATUS_CANCELLED, "已取消发送")
            }
        }

        val titleView = TextView(this).apply {
            text = if (roomTitle.isNotEmpty()) "抖音安全弹幕 · $roomTitle" else "抖音官方安全发弹幕"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(8)
            }
        }

        val retryBtn = Button(this).apply {
            text = "重填发送"
            setTextColor(Color.WHITE)
            setBackgroundColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                statusText?.text = "正在重新填入「$danmakuText」并提交..."
                autoSubmitAttempts = 0
                injectHookAndAttemptSubmit(allowAutoSubmit = true)
            }
        }

        topBar.addView(cancelBtn)
        topBar.addView(titleView)
        topBar.addView(retryBtn)

        val status = TextView(this).apply {
            text = "正在通过独立进程官方签名通道发送「$danmakuText」（已拦截视频流，发完即销毁进程）..."
            setTextColor(subTextColor)
            setBackgroundColor(barColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(2), dp(14), dp(8))
        }
        statusText = status

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        progressBar = progress

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)
            seedCookiesForDouyin(cm, rawCookie)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = DouyinCrypto.DOUYIN_USER_AGENT
            }

            addJavascriptInterface(JsBridge(), JS_BRIDGE_NAME)

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressBar?.progress = newProgress
                    progressBar?.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    return PlatformWebLoginHelper.shouldBlockNavigationScheme(request?.url?.scheme)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (shouldBlockDuplicateMediaUrl(uri)) {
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

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (hasFinishedResult || isFinishing) return
                    view?.evaluateJavascript(DouyinSilentChatProtocol.NO_MEDIA_JS, null)
                    injectHookAndAttemptSubmit(allowAutoSubmit = true)
                    mainHandler.removeCallbacks(autoSubmitPoller)
                    mainHandler.postDelayed(autoSubmitPoller, AUTO_SUBMIT_POLL_MS)
                }
            }

            loadUrl(roomUrl)
        }
        webView = wv

        root.addView(topBar)
        root.addView(status)
        root.addView(progress)
        root.addView(wv)
        setContentView(root)
    }

    private fun seedCookiesForDouyin(cm: CookieManager, rawCookie: String) {
        val parsed = DouyinCookieHelper.parseCookieMap(rawCookie)
        if (parsed.isEmpty()) return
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

    private fun injectHookAndAttemptSubmit(allowAutoSubmit: Boolean) {
        val wv = webView ?: return
        val quotedMsg = JSONObject.quote(danmakuText)
        val js = """
            (function() {
              try {
                if (!window.__pureStreamChatHookInstalled) {
                  window.__pureStreamChatHookInstalled = true;
                  var handleChatResponse = function(httpStatus, bodyText) {
                    try {
                      if (httpStatus === 401 || httpStatus === 403) {
                        window.$JS_BRIDGE_NAME.onAuthExpired('抖音登录态已失效 (HTTP ' + httpStatus + ')');
                        return;
                      }
                      var obj = JSON.parse(bodyText || '{}');
                      var code = Number(obj.status_code);
                      if (code === 0) {
                        var mid = (obj.data && (obj.data.msg_id_str || obj.data.msg_id || obj.data.id)) || '';
                        window.$JS_BRIDGE_NAME.onChatSent(String(mid));
                      } else if (code === 8 || code === 10008 || code === 10011 || code === 20003) {
                        var emsg = (obj.data && (obj.data.prompts || obj.data.message)) || obj.status_msg || '抖音登录状态已失效';
                        window.$JS_BRIDGE_NAME.onAuthExpired(String(emsg));
                      } else if (!isNaN(code)) {
                        var rmsg = (obj.data && (obj.data.prompts || obj.data.message)) || obj.status_msg || ('发送被拒绝 (' + code + ')');
                        window.$JS_BRIDGE_NAME.onChatRejected(code, String(rmsg));
                      }
                    } catch (e) {}
                  };

                  var origFetch = window.fetch;
                  if (typeof origFetch === 'function') {
                    window.fetch = function(input, init) {
                      var url = typeof input === 'string' ? input : (input && input.url) || '';
                      var p = origFetch.apply(this, arguments);
                      if (url.indexOf('/webcast/room/chat/') >= 0) {
                        p.then(function(res) {
                          try {
                            res.clone().text().then(function(txt) {
                              handleChatResponse(res.status, txt);
                            });
                          } catch (e) {}
                        }).catch(function() {});
                      }
                      return p;
                    };
                  }

                  var origOpen = XMLHttpRequest.prototype.open;
                  var origSend = XMLHttpRequest.prototype.send;
                  XMLHttpRequest.prototype.open = function(method, url) {
                    this.__psUrl = String(url || '');
                    return origOpen.apply(this, arguments);
                  };
                  XMLHttpRequest.prototype.send = function() {
                    if (this.__psUrl && this.__psUrl.indexOf('/webcast/room/chat/') >= 0) {
                      this.addEventListener('load', function() {
                        handleChatResponse(this.status, this.responseText);
                      });
                    }
                    return origSend.apply(this, arguments);
                  };
                }

                if (${if (allowAutoSubmit) "true" else "false"} && !window.__pureStreamSubmitted) {
                  var msg = $quotedMsg;
                  var selectors = [
                    '[data-e2e="chat-input"] [contenteditable="true"]',
                    '[data-e2e="chat-input"] textarea',
                    '.webcast-chatroom___textarea [contenteditable="true"]',
                    '.webcast-chatroom___textarea textarea',
                    'div[contenteditable="true"][role="textbox"]',
                    'textarea[placeholder*="聊"]',
                    'textarea[placeholder*="弹幕"]',
                    'textarea'
                  ];
                  var el = null;
                  for (var i = 0; i < selectors.length; i++) {
                    var found = document.querySelector(selectors[i]);
                    if (found && found.offsetParent !== null) { el = found; break; }
                  }
                  if (!el) return;

                  window.__pureStreamSubmitted = true;
                  el.focus();
                  if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                    var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                    var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                    if (setter && setter.set) {
                      setter.set.call(el, msg);
                    } else {
                      el.value = msg;
                    }
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                  } else {
                    try {
                      document.execCommand('selectAll', false, null);
                      document.execCommand('insertText', false, msg);
                    } catch (e) {
                      el.textContent = msg;
                      el.dispatchEvent(new InputEvent('input', { bubbles: true, data: msg, inputType: 'insertText' }));
                    }
                  }

                  setTimeout(function() {
                    var sendBtn = document.querySelector('[data-e2e="chat-send-btn"], button[class*="send"], [class*="webcast-chatroom___send-btn"]');
                    if (sendBtn && !sendBtn.disabled) {
                      sendBtn.click();
                    } else {
                      var evInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
                      el.dispatchEvent(new KeyboardEvent('keydown', evInit));
                      el.dispatchEvent(new KeyboardEvent('keypress', evInit));
                      el.dispatchEvent(new KeyboardEvent('keyup', evInit));
                    }
                    window.$JS_BRIDGE_NAME.onSubmitTriggered();
                  }, 180);
                }
              } catch (err) {}
            })();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onSubmitTriggered() {
            mainHandler.post {
                if (!hasFinishedResult) {
                    statusText?.text = "已通过官方安全接口提交，等待抖音服务端回执..."
                }
            }
        }

        @JavascriptInterface
        fun onChatSent(msgId: String) {
            mainHandler.post {
                val updatedCookie = harvestLiveCookies()
                finishWithStatus(
                    status = STATUS_SENT,
                    message = msgId,
                    updatedCookie = updatedCookie
                )
            }
        }

        @JavascriptInterface
        fun onAuthExpired(message: String) {
            mainHandler.post {
                finishWithStatus(
                    status = STATUS_AUTH_EXPIRED,
                    message = message.ifBlank { "抖音登录状态已失效，请重新登录" }
                )
            }
        }

        @JavascriptInterface
        fun onChatRejected(code: Int, message: String) {
            mainHandler.post {
                statusText?.text = "抖音返回提示：$message（可在下方检查或取消）"
                finishWithStatus(
                    status = STATUS_REJECTED,
                    message = message.ifBlank { "抖音弹幕发送被拒绝 ($code)" }
                )
            }
        }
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

    private fun finishWithStatus(
        status: String,
        message: String = "",
        updatedCookie: String = ""
    ) {
        if (hasFinishedResult) return
        hasFinishedResult = true
        mainHandler.removeCallbacksAndMessages(null)
        val data = Intent().apply {
            putExtra(EXTRA_RESULT_STATUS, status)
            putExtra(EXTRA_RESULT_MESSAGE, message)
            putExtra(EXTRA_DANMAKU_TEXT, danmakuText)
            if (updatedCookie.isNotBlank()) {
                putExtra(EXTRA_UPDATED_COOKIE, updatedCookie)
            }
        }
        setResult(if (status == STATUS_CANCELLED) RESULT_CANCELED else RESULT_OK, data)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWithStatus(STATUS_CANCELLED, "已取消发送")
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        val wv = webView
        webView = null
        if (wv != null) {
            wv.stopLoading()
            wv.removeJavascriptInterface(JS_BRIDGE_NAME)
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        super.onDestroy()
        IsolatedProcessLifecycle.onActivityDestroyed()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    companion object {
        const val EXTRA_ROOM_URL = "extra_room_url"
        const val EXTRA_ROOM_TITLE = "extra_room_title"
        const val EXTRA_COOKIE = "extra_cookie"
        const val EXTRA_DANMAKU_TEXT = "extra_danmaku_text"
        const val EXTRA_RESULT_STATUS = "extra_result_status"
        const val EXTRA_RESULT_MESSAGE = "extra_result_message"
        const val EXTRA_UPDATED_COOKIE = "extra_updated_cookie"

        const val STATUS_SENT = "sent"
        const val STATUS_AUTH_EXPIRED = "auth_expired"
        const val STATUS_REJECTED = "rejected"
        const val STATUS_CANCELLED = "cancelled"

        private const val JS_BRIDGE_NAME = "PureStreamDouyinChatBridge"
        private const val AUTO_SUBMIT_POLL_MS = 1_100L
        private const val MAX_AUTO_SUBMIT_ATTEMPTS = 8

        private val BLOCKED_MEDIA_EXTENSIONS = listOf(
            ".flv", ".m3u8", ".ts", ".m4s", ".mp4", ".aac", ".m4a", ".webm", ".mp3"
        )

        /**
         * Pure helper blocking duplicate video/audio media streams inside the isolated WebView
         * while allowing all HTML/JS/CSS/auth/chat API traffic (`live.douyin.com/webcast/...`).
         */
        internal fun shouldBlockDuplicateMediaUrl(uri: Uri): Boolean =
            shouldBlockDuplicateMediaUrl(
                host = uri.host.orEmpty(),
                path = uri.encodedPath.orEmpty()
            )

        internal fun shouldBlockDuplicateMediaUrl(host: String, path: String): Boolean {
            val lowerHost = host.lowercase(Locale.US)
            val lowerPath = path.lowercase(Locale.US)
            if (lowerPath.contains("/webcast/")) return false
            if (lowerHost.startsWith("pull-flv") ||
                lowerHost.startsWith("pull-hls") ||
                lowerHost.startsWith("pull-cmaf") ||
                lowerHost.contains(".pull-flv") ||
                lowerHost.contains(".pull-hls")
            ) {
                return true
            }
            return BLOCKED_MEDIA_EXTENSIONS.any { lowerPath.endsWith(it) }
        }

        fun createIntent(
            context: Context,
            webRid: String,
            roomTitle: String,
            cookie: String,
            danmakuText: String
        ): Intent = Intent(context, DouyinIsolatedChatActivity::class.java).apply {
            val cleanRid = webRid.trim().removePrefix("https://live.douyin.com/").trim('/')
            putExtra(EXTRA_ROOM_URL, "https://live.douyin.com/$cleanRid")
            putExtra(EXTRA_ROOM_TITLE, roomTitle)
            putExtra(EXTRA_COOKIE, cookie)
            putExtra(EXTRA_DANMAKU_TEXT, danmakuText)
        }
    }
}
