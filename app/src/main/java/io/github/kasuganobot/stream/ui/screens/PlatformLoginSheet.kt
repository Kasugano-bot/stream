package io.github.kasuganobot.stream.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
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
import io.github.kasuganobot.stream.platform.douyin.DouyinCookieHelper
import io.github.kasuganobot.stream.platform.douyin.DouyinCrypto
import io.github.kasuganobot.stream.platform.huya.HuyaCookieHelper
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouCookieHelper
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure ZXing QR Code encoder + Android [ImageBitmap] converter.
 */
object QrCodeGenerator {
    const val DATA_IMAGE_PNG_BASE64_PREFIX = "data:image/png;base64,"
    private const val BLACK_ARGB = 0xFF000000.toInt()
    private const val WHITE_ARGB = 0xFFFFFFFF.toInt()

    fun isBase64PngDataUri(content: String): Boolean =
        content.trim().startsWith(DATA_IMAGE_PNG_BASE64_PREFIX, ignoreCase = true)

    /**
     * Decodes a `"data:image/png;base64,..."` URI into verified raw PNG bytes (`\x89PNG` header).
     * Pure JVM-compatible for fast unit testing.
     */
    fun decodeBase64PngDataUri(content: String): ByteArray {
        val trimmed = content.trim()
        require(isBase64PngDataUri(trimmed)) {
            "Expected data:image/png;base64, prefix"
        }
        val rawBase64 = trimmed.substring(DATA_IMAGE_PNG_BASE64_PREFIX.length)
            .filterNot { it.isWhitespace() }
        require(rawBase64.isNotEmpty()) { "Empty base64 PNG payload" }
        val bytes = Base64.getDecoder().decode(rawBase64)
        require(
            bytes.size >= 4 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
        ) {
            "Decoded QR payload does not carry a valid PNG header"
        }
        return bytes
    }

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

    /**
     * Renders either an official server-issued `"data:image/png;base64,..."` PNG QR image (Huya / Douyin / Kuaishou)
     * or a ZXing-encoded QR matrix for URL strings (Bilibili / Douyu / Kuaishou).
     */
    fun resolveQrImageBitmap(qrContentUrl: String, sizePx: Int = 512): ImageBitmap {
        if (isBase64PngDataUri(qrContentUrl)) {
            val pngBytes = decodeBase64PngDataUri(qrContentUrl)
            val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: throw IllegalArgumentException("Unable to decode base64 PNG QR bitmap")
            return decoded.asImageBitmap()
        }
        return generateQrImageBitmap(qrContentUrl, sizePx = sizePx)
    }
}

/**
 * Platform WebView login URLs, User-Agent selection, cookie probe domains, and cookie normalization utilities.
 */
object PlatformWebLoginHelper {
    fun loginUrlFor(platform: Platform): String = when (platform) {
        Platform.BILIBILI -> "https://passport.bilibili.com/h5-app/passport/login"
        Platform.HUYA -> "https://www.huya.com/"
        Platform.DOUYU -> "https://passport.douyu.com/index/login"
        Platform.DOUYIN -> "https://live.douyin.com/"
        Platform.KUAISHOU -> "https://passport.kuaishou.com/pc/account/login/?sid=kuaishou.live.web&callback=https%3A%2F%2Flive.kuaishou.com%2F"
    }

    /**
     * Huya, Douyin, and Kuaishou mobile sites block browser login or force an "打开App" prompt;
     * use platform-matched Desktop UA so WebView renders the official desktop login modal cleanly
     * and any UA-bound anti-abuse cookies (`__ac_signature`) match the extractor's HTTP UA.
     */
    fun userAgentFor(platform: Platform): String = when (platform) {
        Platform.HUYA -> NetworkClientFactory.DESKTOP_CHROME_UA
        Platform.DOUYIN -> DouyinCrypto.DOUYIN_USER_AGENT
        Platform.KUAISHOU -> KuaishouCookieHelper.KUAISHOU_DESKTOP_UA
        Platform.BILIBILI, Platform.DOUYU -> NetworkClientFactory.MOBILE_ANDROID_UA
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
            "https://lgn.huya.com",
            "https://udblgn.huya.com",
            "https://l.huya.com",
            "https://m.huya.com"
        )
        Platform.DOUYU -> listOf(
            "https://www.douyu.com",
            "https://m.douyu.com",
            "https://passport.douyu.com"
        )
        Platform.DOUYIN -> listOf(
            "https://live.douyin.com",
            "https://www.douyin.com",
            "https://login.douyin.com",
            "https://sso.douyin.com"
        )
        Platform.KUAISHOU -> listOf(
            "https://live.kuaishou.com",
            "https://id.kuaishou.com",
            "https://passport.kuaishou.com",
            "https://www.kuaishou.com"
        )
    }

    fun appClientNameFor(platform: Platform): String = when (platform) {
        Platform.BILIBILI -> "哔哩哔哩"
        Platform.HUYA -> "虎牙直播"
        Platform.DOUYU -> "斗鱼直播"
        Platform.DOUYIN -> "抖音"
        Platform.KUAISHOU -> "快手"
    }

    /**
     * Keeps standard `http`/`https` navigation inside WebView while blocking custom App-jump schemes
     * (`snssdk1128://`, `aweme://`, `kwai://`, `ksnebula://`, `bilibili://`, etc.).
     */
    fun shouldBlockNavigationScheme(scheme: String?): Boolean {
        val normalized = scheme?.trim()?.lowercase().orEmpty()
        return normalized != "http" && normalized != "https"
    }

    /**
     * Deduplicates and merges raw cookie strings across subdomains into a clean `k1=v1; k2=v2` header,
     * ignoring blank or `"deleted"` placeholder values so logout tombstones on secondary domains
     * do not overwrite valid credentials.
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
                    if (key.isNotEmpty() && isValidCookieValue(value)) {
                        map[key] = value
                    }
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /**
     * Checks whether extracted cookie string contains authenticated session credentials for [platform],
     * ignoring empty or `"deleted"` values.
     */
    fun hasAuthenticatedToken(platform: Platform, cookie: String): Boolean {
        if (cookie.isBlank()) return false
        return when (platform) {
            Platform.BILIBILI ->
                hasNonEmptyCookieKey(cookie, "SESSDATA") && hasNonEmptyCookieKey(cookie, "DedeUserID")
            Platform.HUYA -> HuyaCookieHelper.hasAuthenticatedToken(cookie)
            Platform.DOUYU ->
                hasNonEmptyCookieKey(cookie, "acf_auth", "acf_uid", "wan_auth37wan")
            Platform.DOUYIN -> DouyinCookieHelper.hasAuthenticatedToken(cookie)
            Platform.KUAISHOU -> KuaishouCookieHelper.hasAuthenticatedToken(cookie)
        }
    }

    private fun isValidCookieValue(rawValue: String): Boolean {
        val unquoted = rawValue.trim().trim('"')
        return unquoted.isNotEmpty() && !unquoted.equals("deleted", ignoreCase = true)
    }

    private fun hasNonEmptyCookieKey(cookie: String, vararg keys: String): Boolean {
        for (segment in cookie.split(';')) {
            val trimmed = segment.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val k = trimmed.substring(0, eq).trim()
                val v = trimmed.substring(eq + 1).trim()
                if (isValidCookieValue(v) && keys.any { it.equals(k, ignoreCase = true) }) {
                    return true
                }
            }
        }
        return false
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
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val isCompactHeight = screenHeightDp < 480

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
                .padding(bottom = if (isCompactHeight) 12.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 10.dp else 14.dp)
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
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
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
    val appClientName = remember(platform) { PlatformWebLoginHelper.appClientNameFor(platform) }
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
                        QrCodeGenerator.resolveQrImageBitmap(created.qrContentUrl, sizePx = 512)
                    }
                }.getOrNull()
                if (bmp != null) {
                    session = created
                    qrBitmap = bmp
                    statusText = "请使用${appClientName} App 扫描二维码登录"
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
                            statusText = "等待扫码中 · 请使用${appClientName} App 扫描二维码"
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

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val isCompactHeight = screenHeightDp < 480
    val qrBoxSize = if (isCompactHeight) 188.dp else 228.dp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 10.dp else 14.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = Color.White,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.size(qrBoxSize)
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
                            filterQuality = FilterQuality.None,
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

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val webViewHeightDp = (screenHeightDp - 230).coerceIn(144, 380)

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
                .height(webViewHeightDp.dp)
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
                                pageProgress = newProgress
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                // Keep http/https inside WebView; block custom app-jump schemes
                                return PlatformWebLoginHelper.shouldBlockNavigationScheme(request?.url?.scheme)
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
            .verticalScroll(rememberScrollState())
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val hint = when (platform) {
            Platform.BILIBILI -> "支持粘贴包含 SESSDATA=...; bili_jct=...; DedeUserID=... 的完整 Cookie 字符串"
            Platform.HUYA -> "支持粘贴包含 yyuid=... / udb_uid=... 与 udb_biztoken=... / udb_cred=... 的虎牙网页 Cookie 字符串"
            Platform.DOUYU -> "支持粘贴包含 acf_auth=...; acf_uid=... 的斗鱼网页 Cookie 字符串"
            Platform.DOUYIN -> "支持粘贴包含 sessionid=... / sid_tt=... 与 ttwid=... 的抖音网页 Cookie 字符串"
            Platform.KUAISHOU -> "支持粘贴包含 kuaishou.live.web_st=... / passToken=...; userId=...; did=... 的快手网页 Cookie 字符串"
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
