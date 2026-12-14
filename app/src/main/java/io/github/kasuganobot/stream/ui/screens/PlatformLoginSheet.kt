package io.github.kasuganobot.stream.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cookie
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure ZXing QR Code encoder + Android [ImageBitmap] converter.
 */
object QrCodeGenerator {
    private const val BLACK_ARGB = 0xFF000000.toInt()
    private const val WHITE_ARGB = 0xFFFFFFFF.toInt()

    /**
     * Generates a square ARGB_8888 pixel array from [content] using [QRCodeWriter].
     * Pure JVM-compatible for fast unit testing.
     */
    fun encodeQrArgbPixels(content: String, sizePx: Int = 512): IntArray {
        require(content.isNotBlank()) { "QR content must not be blank" }
        require(sizePx >= 64) { "QR sizePx must be >= 64" }

        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 1
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) BLACK_ARGB else WHITE_ARGB
            }
        }
        return pixels
    }

    fun generateQrImageBitmap(content: String, sizePx: Int = 512): ImageBitmap {
        val pixels = encodeQrArgbPixels(content, sizePx)
        val bitmap = Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
        return bitmap.asImageBitmap()
    }
}

/**
 * Platform WebView login URLs, cookie probe domains, and cookie normalization utilities.
 */
object PlatformWebLoginHelper {
    fun loginUrlFor(platform: Platform): String = when (platform) {
        Platform.BILIBILI -> "https://passport.bilibili.com/h5-app/passport/login"
        Platform.HUYA -> "https://m.huya.com"
        Platform.DOUYU -> "https://passport.douyu.com/index/login"
    }

    fun cookieProbeUrlsFor(platform: Platform): List<String> = when (platform) {
        Platform.BILIBILI -> listOf(
            "https://www.bilibili.com",
            "https://live.bilibili.com",
            "https://api.bilibili.com",
            "https://passport.bilibili.com"
        )
        Platform.HUYA -> listOf(
            "https://www.huya.com",
            "https://m.huya.com",
            "https://udblgn.huya.com"
        )
        Platform.DOUYU -> listOf(
            "https://www.douyu.com",
            "https://m.douyu.com",
            "https://passport.douyu.com"
        )
    }

    /**
     * Deduplicates and merges raw cookie strings across subdomains into a clean `k1=v1; k2=v2` header.
     */
    fun mergeCookieStrings(rawCookies: Iterable<String?>): String {
        val map = LinkedHashMap<String, String>()
        for (raw in rawCookies) {
            if (raw.isNullOrBlank()) continue
            for (segment in raw.split(';')) {
                val trimmed = segment.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val key = trimmed.substring(0, eq).trim()
                    val value = trimmed.substring(eq + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        map[key] = value
                    }
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /**
     * Checks whether extracted cookie string contains authenticated session credentials for [platform].
     */
    fun hasAuthenticatedToken(platform: Platform, cookie: String): Boolean {
        if (cookie.isBlank()) return false
        return when (platform) {
            Platform.BILIBILI -> cookie.contains("SESSDATA=") && cookie.contains("DedeUserID=")
            Platform.HUYA -> cookie.contains("yyuid=") || cookie.contains("udb_biztoken=") || cookie.contains("udb_n=")
            Platform.DOUYU -> cookie.contains("acf_auth=") || cookie.contains("acf_uid=") || cookie.contains("wan_auth37wan=")
        }
    }
}

private enum class LoginTabMode {
    QR_SCAN,
    WEBVIEW,
    MANUAL_COOKIE
}

@Composable
fun PlatformLoginSheet(
    platform: Platform,
    existingCookie: String,
    bridge: StreamUiBridge,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val supportsQr = remember(platform) { bridge.supportsQrLogin(platform) }

    var selectedTab by remember(platform) {
        mutableStateOf(if (supportsQr) LoginTabMode.QR_SCAN else LoginTabMode.WEBVIEW)
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PlatformBrandPill(platform = platform, useFullName = true)
                    Text(
                        text = "账号登录",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (existingCookie.isNotBlank()) {
                    Text(
                        text = "当前已登录",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFF2EE59D),
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Login Method Switcher Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (supportsQr) {
                    ExpressiveMorphChip(
                        selected = selectedTab == LoginTabMode.QR_SCAN,
                        label = "扫码登录",
                        leadingIcon = Icons.Filled.QrCode2,
                        onClick = { selectedTab = LoginTabMode.QR_SCAN }
                    )
                }
                ExpressiveMorphChip(
                    selected = selectedTab == LoginTabMode.WEBVIEW,
                    label = "网页登录",
                    leadingIcon = Icons.Filled.Language,
                    onClick = { selectedTab = LoginTabMode.WEBVIEW }
                )
                ExpressiveMorphChip(
                    selected = selectedTab == LoginTabMode.MANUAL_COOKIE,
                    label = "Cookie 导入",
                    leadingIcon = Icons.Filled.Cookie,
                    onClick = { selectedTab = LoginTabMode.MANUAL_COOKIE }
                )
            }

            when (selectedTab) {
                LoginTabMode.QR_SCAN -> {
                    QrCodeLoginSection(
                        platform = platform,
                        bridge = bridge,
                        onLoginSuccess = { cookie ->
                            scope.launch {
                                bridge.savePlatformCookie(platform, cookie)
                                Toast.makeText(context, "${platform.displayName}扫码登录成功！", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                        }
                    )
                }

                LoginTabMode.WEBVIEW -> {
                    WebViewCookieLoginSection(
                        platform = platform,
                        onCookieExtracted = { cookie ->
                            scope.launch {
                                bridge.savePlatformCookie(platform, cookie)
                                Toast.makeText(context, "已提取并保存${platform.displayName}登录 Cookie", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                        }
                    )
                }

                LoginTabMode.MANUAL_COOKIE -> {
                    ManualCookieLoginSection(
                        platform = platform,
                        initialCookie = existingCookie,
                        onSaveCookie = { cookie ->
                            scope.launch {
                                bridge.savePlatformCookie(platform, cookie.trim())
                                Toast.makeText(context, "已保存${platform.displayName} Cookie", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun QrCodeLoginSection(
    platform: Platform,
    bridge: StreamUiBridge,
    onLoginSuccess: (String) -> Unit
) {
    var session by remember { mutableStateOf<QrLoginSession?>(null) }
    var qrBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var isLoadingQr by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("正在申请登录二维码...") }
    var isExpiredOrError by remember { mutableStateOf(false) }
    var refreshNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(platform, refreshNonce) {
        isLoadingQr = true
        isExpiredOrError = false
        qrBitmap = null
        session = null
        statusText = "正在生成${platform.displayName}安全登录二维码..."

        bridge.createQrLoginSession(platform).fold(
            onSuccess = { created ->
                val bmp = runCatching {
                    withContext(Dispatchers.Default) {
                        QrCodeGenerator.generateQrImageBitmap(created.qrContentUrl, sizePx = 512)
                    }
                }.getOrNull()
                if (bmp != null) {
                    session = created
                    qrBitmap = bmp
                    statusText = "请打开${platform.displayName}手机客户端扫码登录"
                } else {
                    isExpiredOrError = true
                    statusText = "生成二维码图像失败，请点击刷新重试"
                }
                isLoadingQr = false
            },
            onFailure = { err ->
                isExpiredOrError = true
                isLoadingQr = false
                statusText = err.message ?: "获取二维码失败，请切换网页登录或重试"
            }
        )
    }

    LaunchedEffect(session) {
        val activeSession = session ?: return@LaunchedEffect
        while (isActive && !isExpiredOrError) {
            delay(2_000L)
            bridge.pollQrLoginSession(platform, activeSession).fold(
                onSuccess = { poll ->
                    when (poll) {
                        QrPollStatus.WaitingScan -> {
                            statusText = "等待扫码中 · 请使用${platform.displayName} App 扫描二维码"
                        }
                        QrPollStatus.ScannedWaitingConfirm -> {
                            statusText = "已扫码！请在手机上点击「确认登录」"
                        }
                        is QrPollStatus.Success -> {
                            statusText = "登录成功！${poll.userSummary}"
                            onLoginSuccess(poll.cookie)
                            return@LaunchedEffect
                        }
                        is QrPollStatus.Expired -> {
                            isExpiredOrError = true
                            statusText = poll.message
                        }
                        is QrPollStatus.Error -> {
                            isExpiredOrError = true
                            statusText = poll.message
                        }
                    }
                },
                onFailure = {
                    // Transient poll hiccup: keep polling gently
                }
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = Color.White,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.size(228.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                contentAlignment = Alignment.Center
            ) {
                when {
                    isLoadingQr -> {
                        LoadingIndicator()
                    }
                    qrBitmap != null -> {
                        Image(
                            bitmap = qrBitmap!!,
                            contentDescription = "${platform.displayName}登录二维码",
                            modifier = Modifier.fillMaxSize()
                        )
                        if (isExpiredOrError) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.68f)),
                                contentAlignment = Alignment.Center
                            ) {
                                FilledTonalButton(onClick = { refreshNonce++ }) {
                                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("刷新二维码")
                                }
                            }
                        }
                    }
                    else -> {
                        FilledTonalButton(onClick = { refreshNonce++ }) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("重新获取")
                        }
                    }
                }
            }
        }

        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (isExpiredOrError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Text(
            text = "登录后可解锁原画 / 4K 高码率画质以及实名弹幕流（避免昵称打码）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        OutlinedButton(
            onClick = { refreshNonce++ },
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("手动刷新二维码")
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewCookieLoginSection(
    platform: Platform,
    onCookieExtracted: (String) -> Unit
) {
    val context = LocalContext.current
    val loginUrl = remember(platform) { PlatformWebLoginHelper.loginUrlFor(platform) }
    val probeUrls = remember(platform) { PlatformWebLoginHelper.cookieProbeUrlsFor(platform) }

    var pageProgress by remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf(loginUrl) }
    var latestMergedCookie by remember { mutableStateOf("") }
    var hasDetectedAuthToken by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun pollCookiesFromManager(): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        val rawList = buildList {
            add(cm.getCookie(currentUrl))
            probeUrls.forEach { add(cm.getCookie(it)) }
        }
        val merged = PlatformWebLoginHelper.mergeCookieStrings(rawList)
        latestMergedCookie = merged
        hasDetectedAuthToken = PlatformWebLoginHelper.hasAuthenticatedToken(platform, merged)
        return merged
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.stopLoading()
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "在下方官方网页完成登录后，点击「提取并保存登录状态」即可自动读取 Cookie：",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (pageProgress in 1..99) {
            LinearProgressIndicator(
                progress = { pageProgress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(99.dp))
            )
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .height(380.dp)
                .clip(RoundedCornerShape(16.dp))
        ) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)

                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            userAgentString = NetworkClientFactory.MOBILE_ANDROID_UA
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                pageProgress = newProgress
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                // Keep http/https inside WebView; block custom app-jump schemes
                                return scheme != "http" && scheme != "https"
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (!url.isNullOrBlank()) currentUrl = url
                                pollCookiesFromManager()
                            }
                        }

                        webViewRef = this
                        loadUrl(loginUrl)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = { webViewRef?.reload() },
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("刷新网页")
            }

            Button(
                onClick = {
                    val extracted = pollCookiesFromManager()
                    if (extracted.isBlank()) {
                        Toast.makeText(context, "尚未检测到网页 Cookie，请先在页面中登录", Toast.LENGTH_SHORT).show()
                    } else {
                        onCookieExtracted(extracted)
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (hasDetectedAuthToken) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("已检测到登录态 · 立即保存")
                } else {
                    Text("提取并保存当前网页 Cookie")
                }
            }
        }
    }
}

@Composable
private fun ManualCookieLoginSection(
    platform: Platform,
    initialCookie: String,
    onSaveCookie: (String) -> Unit
) {
    var cookieInput by remember(platform) { mutableStateOf(initialCookie) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val hint = when (platform) {
            Platform.BILIBILI -> "支持粘贴包含 SESSDATA=...; bili_jct=...; DedeUserID=... 的完整 Cookie 字符串"
            Platform.HUYA -> "支持粘贴包含 yyuid=...; udb_biztoken=... 的虎牙网页 Cookie 字符串"
            Platform.DOUYU -> "支持粘贴包含 acf_auth=...; acf_uid=... 的斗鱼网页 Cookie 字符串"
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = cookieInput,
            onValueChange = { cookieInput = it },
            label = { Text("${platform.displayName} Cookie") },
            minLines = 4,
            maxLines = 7,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Button(
            onClick = { onSaveCookie(cookieInput) },
            enabled = cookieInput.isNotBlank(),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text("保存 Cookie")
        }
    }
}
