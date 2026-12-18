package io.github.kasuganobot.stream.ui.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.ui.screens.PlatformWebLoginHelper

/**
 * Process-isolated WebView login activity (`android:process=":login"`).
 *
 * Hosts Chromium WebView completely outside the main player process so 40–90 MiB of Blink/V8/Skia
 * native memory never contaminates the main process and is reclaimed immediately upon completion.
 */
class WebViewLoginActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var platform: Platform = Platform.BILIBILI
    private var loginUrl: String = ""
    private var probeUrls: List<String> = emptyList()
    private var currentUrl: String = ""
    private var initialManagerCookie: String? = null
    private var hasCompleted: Boolean = false
    private var webView: WebView? = null
    private var progressBar: ProgressBar? = null
    private var extractButton: Button? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (hasCompleted || isFinishing) return
            val merged = readCookiesFromManager(flushToDisk = false)
            tryAutoCompleteIfNewSession(merged)
            if (!hasCompleted && !isFinishing) {
                mainHandler.postDelayed(this, COOKIE_POLL_INTERVAL_MS)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IsolatedProcessLifecycle.onActivityCreated()

        val platformId = intent?.getStringExtra(EXTRA_PLATFORM_ID).orEmpty()
        platform = Platform.fromId(platformId) ?: Platform.BILIBILI
        if (!platform.supportsAccountLogin) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        loginUrl = PlatformWebLoginHelper.loginUrlFor(platform)
        probeUrls = PlatformWebLoginHelper.cookieProbeUrlsFor(platform)
        currentUrl = loginUrl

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

        val closeBtn = Button(this).apply {
            text = "关闭"
            setTextColor(textColor)
            setBackgroundColor(Color.TRANSPARENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        val titleView = TextView(this).apply {
            text = "${platform.displayName} · 安全网页登录"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(8)
            }
        }

        val actionBtn = Button(this).apply {
            text = "提取 Cookie"
            setTextColor(Color.WHITE)
            setBackgroundColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                val merged = readCookiesFromManager(flushToDisk = true)
                if (merged.isBlank()) {
                    Toast.makeText(
                        this@WebViewLoginActivity,
                        "暂未检测到有效登录 Cookie，请先完成页面登录",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    completeWithCookie(merged)
                }
            }
        }
        extractButton = actionBtn

        topBar.addView(closeBtn)
        topBar.addView(titleView)
        topBar.addView(actionBtn)

        val hintBanner = TextView(this).apply {
            text = if (platform == Platform.DOUYIN) {
                "独立安全进程运行 · 支持验证码/密码直登，登录完成后自动保存并回收 WebView 内存"
            } else {
                "独立安全进程运行 · 完成官方登录后自动识别保存，退出即回收全部 WebView 内存"
            }
            setTextColor(subTextColor)
            setBackgroundColor(barColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(2), dp(14), dp(8))
        }

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
            visibility = View.GONE
        }
        progressBar = progress

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)
            initialManagerCookie = readCookiesFromManager(flushToDisk = false)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                javaScriptCanOpenWindowsAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = PlatformWebLoginHelper.userAgentFor(platform)
            }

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

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) currentUrl = url
                    val merged = readCookiesFromManager(flushToDisk = false)
                    tryAutoCompleteIfNewSession(merged)
                }
            }
            loadUrl(loginUrl)
        }
        webView = wv

        root.addView(topBar)
        root.addView(hintBanner)
        root.addView(progress)
        root.addView(wv)
        setContentView(root)

        mainHandler.postDelayed(pollRunnable, COOKIE_POLL_INTERVAL_MS)
    }

    private fun readCookiesFromManager(flushToDisk: Boolean): String {
        val cm = CookieManager.getInstance()
        if (flushToDisk) {
            cm.flush()
        }
        val rawList = buildList {
            if (currentUrl.isNotBlank()) add(cm.getCookie(currentUrl))
            if (loginUrl.isNotBlank()) add(cm.getCookie(loginUrl))
            probeUrls.forEach { add(cm.getCookie(it)) }
        }
        val merged = PlatformWebLoginHelper.mergeCookieStrings(rawList)
        val detected = PlatformWebLoginHelper.hasAuthenticatedToken(platform, merged)
        extractButton?.text = if (detected) "保存已检测登录态" else "提取 Cookie"
        return merged
    }

    private fun tryAutoCompleteIfNewSession(merged: String) {
        if (hasCompleted) return
        val baseline = initialManagerCookie ?: return
        if (PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = platform,
                initialCookie = baseline,
                currentCookie = merged
            )
        ) {
            val finalCookie = readCookiesFromManager(flushToDisk = true)
            completeWithCookie(finalCookie.ifBlank { merged })
        }
    }

    private fun completeWithCookie(cookie: String) {
        if (hasCompleted) return
        hasCompleted = true
        mainHandler.removeCallbacks(pollRunnable)
        val resultIntent = Intent().apply {
            putExtra(EXTRA_PLATFORM_ID, platform.id)
            putExtra(EXTRA_CAPTURED_COOKIE, cookie)
        }
        setResult(RESULT_OK, resultIntent)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            return
        }
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        val wv = webView
        webView = null
        if (wv != null) {
            wv.stopLoading()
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
        const val EXTRA_PLATFORM_ID = "extra_platform_id"
        const val EXTRA_CAPTURED_COOKIE = "extra_captured_cookie"
        private const val COOKIE_POLL_INTERVAL_MS = 1_200L

        fun createIntent(context: Context, platform: Platform): Intent =
            Intent(context, WebViewLoginActivity::class.java).apply {
                putExtra(EXTRA_PLATFORM_ID, platform.id)
            }
    }
}
