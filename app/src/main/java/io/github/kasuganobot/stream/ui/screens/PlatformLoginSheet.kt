package io.github.kasuganobot.stream.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.MotionEvent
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
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.core.platform.QrLoginSession
import io.github.kasuganobot.stream.core.platform.QrPollStatus
import io.github.kasuganobot.stream.platform.douyin.DouyinCookieHelper
import io.github.kasuganobot.stream.platform.kuaishou.KuaishouCookieHelper
import io.github.kasuganobot.stream.ui.StreamUiBridge
import io.github.kasuganobot.stream.ui.components.ExpressiveMorphChip
import io.github.kasuganobot.stream.ui.components.PlatformBrandPill
import java.util.Base64
import java.util.Locale
import java.util.TreeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    private val BILIBILI_AUTH_KEYS = setOf("sessdata", "dedeuserid")
    private val HUYA_AUTH_KEYS = setOf("yyuid", "udb_uid", "udb_biztoken", "udb_cred", "udb_l", "udb_oar", "udb_c")
    private val DOUYU_AUTH_KEYS = setOf("acf_auth", "acf_jwt_token", "ltp0", "acf_uid")
    private val DOUYIN_AUTH_KEYS = setOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard")
    private val KUAISHOU_AUTH_KEYS = setOf("kuaishou.live.web_st", "passtoken", "userid")

    fun loginUrlFor(platform: Platform): String = when (platform) {
        Platform.BILIBILI -> "https://passport.bilibili.com/h5-app/passport/login"
        Platform.HUYA -> "https://www.huya.com/"
        Platform.DOUYU -> "https://passport.douyu.com/index/login"
        Platform.DOUYIN -> "https://www.douyin.com/login_page?service=https%3A%2F%2Flive.douyin.com%2F"
        Platform.KUAISHOU -> "https://passport.kuaishou.com/pc/account/login/?sid=kuaishou.live.web&callback=https%3A%2F%2Flive.kuaishou.com%2F"
        Platform.TWITCH -> "https://www.twitch.tv/"
        Platform.KICK -> "https://kick.com/"
    }

    /**
     * Huya and Kuaishou mobile sites block browser login or force an "打开App" prompt, so they use
     * platform-matched Desktop UA to render the official desktop login modal cleanly.
     * Douyin uses [NetworkClientFactory.MOBILE_ANDROID_UA] paired with `www.douyin.com/login_page`
     * so its `isH5` mode renders a 1:1 native mobile SMS/password login panel without background
     * `<video>` streams or `snssdk1128://` app-jump overlays (backend [DouyinCookieHelper]
     * automatically recomputes Desktop-UA `__ac_signature` when needed).
     */
    fun userAgentFor(platform: Platform): String = when (platform) {
        Platform.HUYA -> NetworkClientFactory.DESKTOP_CHROME_UA
        Platform.KUAISHOU -> KuaishouCookieHelper.KUAISHOU_DESKTOP_UA
        Platform.TWITCH, Platform.KICK -> NetworkClientFactory.DESKTOP_CHROME_UA
        Platform.BILIBILI, Platform.DOUYU, Platform.DOUYIN -> NetworkClientFactory.MOBILE_ANDROID_UA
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
            "https://douyin.com",
            "https://www.douyin.com",
            "https://live.douyin.com",
            "https://login.douyin.com",
            "https://sso.douyin.com",
            "https://passport.douyin.com"
        )
        Platform.KUAISHOU -> listOf(
            "https://live.kuaishou.com",
            "https://id.kuaishou.com",
            "https://passport.kuaishou.com",
            "https://www.kuaishou.com"
        )
        Platform.TWITCH, Platform.KICK -> emptyList()
    }

    /**
     * Defaults Douyin login on single-screen phones (`smallestScreenWidthDp < 600`) to the
     * built-in mobile WebView SMS/password login tab, avoiding Douyin's anti-phishing restriction
     * that blocks local screenshot / gallery QR scanning on the same phone.
     */
    fun shouldDefaultToWebLogin(platform: Platform, smallestScreenWidthDp: Int): Boolean =
        platform == Platform.DOUYIN && smallestScreenWidthDp < 600

    fun appClientNameFor(platform: Platform): String = when (platform) {
        Platform.BILIBILI -> "哔哩哔哩"
        Platform.HUYA -> "虎牙直播"
        Platform.DOUYU -> "斗鱼直播"
        Platform.DOUYIN -> "抖音"
        Platform.KUAISHOU -> "快手"
        Platform.TWITCH -> "Twitch"
        Platform.KICK -> "Kick"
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
            Platform.HUYA ->
                hasValidUidCookieKey(cookie, "yyuid", "udb_uid") &&
                    hasNonEmptyCookieKey(cookie, "udb_biztoken", "udb_cred", "udb_l", "udb_oar", "udb_c")
            Platform.DOUYU ->
                hasNonEmptyCookieKey(cookie, "acf_auth") &&
                    (hasNonEmptyCookieKey(cookie, "acf_jwt_token") || hasNonEmptyCookieKey(cookie, "LTP0"))
            Platform.DOUYIN -> DouyinCookieHelper.hasAuthenticatedToken(cookie)
            Platform.KUAISHOU -> KuaishouCookieHelper.hasAuthenticatedToken(cookie)
            Platform.TWITCH, Platform.KICK -> false
        }
    }

    /**
     * Extracts a canonical `"k=v;..."` fingerprint sorted by lowercase core authentication cookie
     * keys for [platform], or `""` when [cookie] is not authenticated.
     * Ignores volatile non-auth cookies (`ttwid`, `msToken`, `__ac_signature`, `buvid3`, `did`, etc.)
     * so background anti-bot token refreshes do not count as account switches.
     */
    fun extractAuthFingerprint(platform: Platform, cookie: String): String {
        if (!hasAuthenticatedToken(platform, cookie)) return ""
        val allowedKeys = coreAuthKeysFor(platform)
        val sorted = TreeMap<String, String>()
        val cleaned = cookie.replace('\r', ';').replace('\n', ';')
        for (segment in cleaned.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val normalizedKey = trimmed.substring(0, eq).trim().lowercase(Locale.ROOT)
            val rawVal = trimmed.substring(eq + 1).trim()
            if (normalizedKey in allowedKeys && isValidAuthFingerprintValue(rawVal)) {
                sorted[normalizedKey] = rawVal.trim().trim('"').trim()
            }
        }
        if (sorted.isEmpty()) return ""
        return sorted.entries.joinToString(";") { "${it.key}=${it.value}" }
    }

    /**
     * Returns `true` only when [currentCookie] carries valid authenticated credentials for [platform]
     * whose [extractAuthFingerprint] is non-empty and differs from [initialCookie]'s fingerprint.
     * This auto-completes fresh logins and account switches within ~1s while preventing premature
     * sheet dismissal when an already-logged-in user opens WebView to switch accounts.
     */
    fun shouldAutoCompleteWebLogin(
        platform: Platform,
        initialCookie: String,
        currentCookie: String
    ): Boolean {
        if (!hasAuthenticatedToken(platform, currentCookie)) return false
        // Wait for Kuaishou's live service token (kuaishou.live.web_st) after passport redirect before auto-closing
        // (manual extract button works with either passToken or kuaishou.live.web_st via enrichSavedCookie STS exchange).
        if (platform == Platform.KUAISHOU && !hasNonEmptyCookieKey(currentCookie, "kuaishou.live.web_st")) {
            return false
        }
        val currentFingerprint = extractAuthFingerprint(platform, currentCookie)
        if (currentFingerprint.isEmpty()) return false
        val initialFingerprint = extractAuthFingerprint(platform, initialCookie)
        return currentFingerprint != initialFingerprint
    }

    private fun coreAuthKeysFor(platform: Platform): Set<String> = when (platform) {
        Platform.BILIBILI -> BILIBILI_AUTH_KEYS
        Platform.HUYA -> HUYA_AUTH_KEYS
        Platform.DOUYU -> DOUYU_AUTH_KEYS
        Platform.DOUYIN -> DOUYIN_AUTH_KEYS
        Platform.KUAISHOU -> KUAISHOU_AUTH_KEYS
        Platform.TWITCH, Platform.KICK -> emptySet()
    }

    private fun isValidCookieValue(rawValue: String): Boolean {
        val unquoted = rawValue.trim().trim('"').trim()
        return unquoted.isNotEmpty() &&
            !unquoted.equals("deleted", ignoreCase = true) &&
            !unquoted.equals("null", ignoreCase = true) &&
            !unquoted.equals("undefined", ignoreCase = true)
    }

    private fun isValidAuthFingerprintValue(rawValue: String): Boolean {
        val unquoted = rawValue.trim().trim('"').trim()
        if (unquoted.isEmpty()) return false
        val lower = unquoted.lowercase(Locale.ROOT)
        return lower != "deleted" && lower != "null" && lower != "undefined" && lower != "0"
    }

    private fun hasNonEmptyCookieKey(cookie: String, vararg keys: String): Boolean {
        val cleaned = cookie.replace('\r', ';').replace('\n', ';')
        for (segment in cleaned.split(';')) {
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

    private fun hasValidUidCookieKey(cookie: String, vararg keys: String): Boolean {
        val cleaned = cookie.replace('\r', ';').replace('\n', ';')
        for (segment in cleaned.split(';')) {
            val trimmed = segment.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val k = trimmed.substring(0, eq).trim()
                val v = trimmed.substring(eq + 1).trim()
                if (isValidAuthFingerprintValue(v) && keys.any { it.equals(k, ignoreCase = true) }) {
                    return true
                }
            }
        }
        return false
    }
}

internal enum class LoginHeaderBadgeTone {
    VALID,
    EXPIRED,
    PENDING
}

internal data class LoginHeaderBadgeUi(
    val label: String,
    val tone: LoginHeaderBadgeTone
)

internal fun resolveLoginSheetHeaderBadge(
    existingCookie: String,
    authHealth: PlatformAuthHealth?
): LoginHeaderBadgeUi? {
    return when (authHealth?.status) {
        PlatformAuthStatus.VALID -> {
            val summary = authHealth.accountName.trim()
                .ifBlank { authHealth.displayAccountSummary.trim() }
            val label = if (summary.isNotEmpty()) "已登录 · $summary" else "当前已登录"
            LoginHeaderBadgeUi(label = label, tone = LoginHeaderBadgeTone.VALID)
        }
        PlatformAuthStatus.EXPIRED,
        PlatformAuthStatus.INVALID_FORMAT -> LoginHeaderBadgeUi(
            label = "凭证已过期 · 请重新登录",
            tone = LoginHeaderBadgeTone.EXPIRED
        )
        PlatformAuthStatus.UNVERIFIED,
        PlatformAuthStatus.VERIFYING -> LoginHeaderBadgeUi(
            label = "已存凭证 · 校验中",
            tone = LoginHeaderBadgeTone.PENDING
        )
        PlatformAuthStatus.NOT_LOGGED_IN, null -> {
            if (existingCookie.isNotBlank()) {
                LoginHeaderBadgeUi(
                    label = "已存凭证 · 校验中",
                    tone = LoginHeaderBadgeTone.PENDING
                )
            } else {
                null
            }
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
    authHealth: PlatformAuthHealth? = null,
    onLoginSaved: () -> Unit = {},
    onDismiss: () -> Unit
) {
    if (!platform.supportsAccountLogin) {
        LaunchedEffect(platform) { onDismiss() }
        return
    }
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val scope = rememberCoroutineScope()
    val bridgeAuthHealthMap by bridge.platformAuthHealth.collectAsState()
    val effectiveAuthHealth = authHealth ?: bridgeAuthHealthMap[platform]
    val headerBadge = remember(existingCookie, effectiveAuthHealth) {
        resolveLoginSheetHeaderBadge(existingCookie = existingCookie, authHealth = effectiveAuthHealth)
    }
    val supportsQr = remember(platform) { bridge.supportsQrLogin(platform) }
    val defaultToWebLogin = PlatformWebLoginHelper.shouldDefaultToWebLogin(
        platform = platform,
        smallestScreenWidthDp = configuration.smallestScreenWidthDp
    )

    var selectedTab by remember(platform) {
        mutableStateOf(
            when {
                defaultToWebLogin -> LoginTabMode.WEBVIEW
                supportsQr -> LoginTabMode.QR_SCAN
                else -> LoginTabMode.WEBVIEW
            }
        )
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val screenHeightDp = configuration.screenHeightDp
    val isCompactHeight = screenHeightDp < 480

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = selectedTab != LoginTabMode.WEBVIEW,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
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
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    PlatformBrandPill(platform = platform, useFullName = true)
                    Text(
                        text = "账号登录",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                headerBadge?.let { badge ->
                    val badgeColor = when (badge.tone) {
                        LoginHeaderBadgeTone.VALID -> Color(0xFF2EE59D)
                        LoginHeaderBadgeTone.EXPIRED -> MaterialTheme.colorScheme.error
                        LoginHeaderBadgeTone.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = badge.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = badgeColor,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp)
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
                        onSwitchToWebLogin = { selectedTab = LoginTabMode.WEBVIEW },
                        onLoginSuccess = { cookie ->
                            scope.launch {
                                val currentSaved = bridge.platformCookies.value[platform].orEmpty().trim()
                                if (currentSaved.isEmpty() ||
                                    (currentSaved == existingCookie.trim() && cookie.trim() != existingCookie.trim())
                                ) {
                                    bridge.savePlatformCookie(platform, cookie)
                                }
                                Toast.makeText(context, "${platform.displayName}扫码登录成功！", Toast.LENGTH_SHORT).show()
                                onLoginSaved()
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
                                onLoginSaved()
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
                                onLoginSaved()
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
    onSwitchToWebLogin: () -> Unit,
    onLoginSuccess: (String) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val appClientName = remember(platform) { PlatformWebLoginHelper.appClientNameFor(platform) }
    var session by remember(platform) { mutableStateOf<QrLoginSession?>(null) }
    var qrBitmap by remember(platform) { mutableStateOf<ImageBitmap?>(null) }
    var isLoadingQr by remember(platform) { mutableStateOf(false) }
    var statusText by remember(platform) { mutableStateOf("正在申请登录二维码...") }
    var isExpiredOrError by remember(platform) { mutableStateOf(false) }
    var refreshNonce by remember(platform) { mutableIntStateOf(0) }
    var hasScannedOnce by remember(platform, refreshNonce) { mutableStateOf(false) }
    var autoRefreshCount by remember(platform) { mutableIntStateOf(0) }
    val resumePollChannel = remember { Channel<Unit>(Channel.CONFLATED) }

    val triggerManualRefresh: () -> Unit = {
        autoRefreshCount = 0
        refreshNonce += 1
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumePollChannel.trySend(Unit)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(platform, refreshNonce) {
        isLoadingQr = true
        isExpiredOrError = false
        qrBitmap = null
        session = null
        statusText = if (autoRefreshCount > 0 && platform == Platform.DOUYIN) {
            "二维码已满 60 秒，正在自动刷新安全二维码..."
        } else {
            "正在生成${platform.displayName}安全登录二维码..."
        }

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
        // Drain any initial ON_RESUME event emitted before this session was created
        resumePollChannel.tryReceive()
        while (isActive && !isExpiredOrError) {
            withTimeoutOrNull(2_000L) {
                resumePollChannel.receive()
            }
            if (!isActive || isExpiredOrError) break
            bridge.pollQrLoginSession(platform, activeSession).fold(
                onSuccess = { poll ->
                    when (poll) {
                        QrPollStatus.WaitingScan -> {
                            statusText = "等待扫码中 · 请使用${appClientName} App 扫描二维码"
                        }
                        QrPollStatus.ScannedWaitingConfirm -> {
                            hasScannedOnce = true
                            statusText = if (platform == Platform.DOUYIN) {
                                "已扫码！请在抖音 App 点击「确认登录」（如遇安全验证请按提示完成）"
                            } else {
                                "已扫码！请在手机上点击「确认登录」"
                            }
                        }
                        is QrPollStatus.Success -> {
                            statusText = "登录成功！${poll.userSummary}"
                            onLoginSuccess(poll.cookie)
                            return@LaunchedEffect
                        }
                        is QrPollStatus.Expired -> {
                            if (platform == Platform.DOUYIN && !hasScannedOnce && autoRefreshCount < 3) {
                                autoRefreshCount++
                                refreshNonce++
                                return@LaunchedEffect
                            }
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
    val qrBoxSize = when {
        isCompactHeight -> 184.dp
        platform == Platform.DOUYIN -> 208.dp
        else -> 228.dp
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 10.dp else 12.dp)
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
                                FilledTonalButton(onClick = triggerManualRefresh) {
                                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("刷新二维码")
                                }
                            }
                        }
                    }
                    else -> {
                        FilledTonalButton(onClick = triggerManualRefresh) {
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

        if (platform == Platform.DOUYIN) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "抖音安全策略禁止本机截屏 / 相册选图扫码（会提示“请使用抖音扫一扫”）。二维码仅供另一台手机或平板摄像头对屏扫描；单手机本机请直接用验证码或密码登录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.fillMaxWidth()
                    )
                    FilledTonalButton(
                        onClick = onSwitchToWebLogin,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Language,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "本机免扫码 · 验证码 / 密码登录",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        Text(
            text = "登录后可解锁原画 / 4K 高码率画质以及实名弹幕流（避免昵称打码）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        OutlinedButton(
            onClick = triggerManualRefresh,
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("手动刷新二维码")
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun WebViewCookieLoginSection(
    platform: Platform,
    onCookieExtracted: (String) -> Unit
) {
    val context = LocalContext.current
    val loginUrl = remember(platform) { PlatformWebLoginHelper.loginUrlFor(platform) }
    val probeUrls = remember(platform) { PlatformWebLoginHelper.cookieProbeUrlsFor(platform) }

    var pageProgress by remember(platform) { mutableIntStateOf(0) }
    var currentUrl by remember(platform) { mutableStateOf(loginUrl) }
    var hasDetectedAuthToken by remember(platform) { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var initialManagerCookie by remember(platform) { mutableStateOf<String?>(null) }
    var hasAutoCompleted by remember(platform) { mutableStateOf(false) }

    fun readCookiesFromManager(flushToDisk: Boolean): String {
        val cm = CookieManager.getInstance()
        if (flushToDisk) {
            cm.flush()
        }
        val rawList = buildList {
            add(cm.getCookie(currentUrl))
            add(cm.getCookie(loginUrl))
            probeUrls.forEach { add(cm.getCookie(it)) }
        }
        val merged = PlatformWebLoginHelper.mergeCookieStrings(rawList)
        hasDetectedAuthToken = PlatformWebLoginHelper.hasAuthenticatedToken(platform, merged)
        return merged
    }

    fun tryAutoCompleteIfNewSession(merged: String) {
        if (hasAutoCompleted) return
        val baseline = initialManagerCookie ?: return
        if (PlatformWebLoginHelper.shouldAutoCompleteWebLogin(
                platform = platform,
                initialCookie = baseline,
                currentCookie = merged
            )
        ) {
            hasAutoCompleted = true
            val finalCookie = readCookiesFromManager(flushToDisk = true)
            onCookieExtracted(finalCookie.ifBlank { merged })
        }
    }

    LaunchedEffect(platform) {
        while (isActive && !hasAutoCompleted) {
            delay(1_200L)
            if (hasAutoCompleted || initialManagerCookie == null) continue
            val merged = readCookiesFromManager(flushToDisk = false)
            tryAutoCompleteIfNewSession(merged)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val view = webViewRef
            view?.stopLoading()
            (view?.parent as? ViewGroup)?.removeView(view)
            view?.destroy()
            webViewRef = null
        }
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val webViewHeightDp = (screenHeightDp - 210).coerceIn(220, 460)
    val guideText = if (platform == Platform.DOUYIN) {
        "支持本机手机号验证码或密码直接登录，登录成功后将自动提取并保存状态："
    } else {
        "在下方官方网页完成登录后将自动识别并保存，也可点击底部按钮手动提取 Cookie："
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = guideText,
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
                        if (initialManagerCookie == null) {
                            initialManagerCookie = readCookiesFromManager(flushToDisk = false)
                        }

                        setOnTouchListener { v, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN,
                                MotionEvent.ACTION_MOVE -> v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            false
                        }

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
                                val merged = readCookiesFromManager(flushToDisk = false)
                                tryAutoCompleteIfNewSession(merged)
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
                    if (hasAutoCompleted) return@Button
                    val extracted = readCookiesFromManager(flushToDisk = true)
                    if (extracted.isBlank()) {
                        Toast.makeText(context, "尚未检测到网页 Cookie，请先在页面中登录", Toast.LENGTH_SHORT).show()
                    } else {
                        hasAutoCompleted = true
                        onCookieExtracted(extracted)
                    }
                },
                enabled = !hasAutoCompleted,
                colors = if (hasDetectedAuthToken) {
                    ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2EE59D),
                        contentColor = Color(0xFF002114)
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (hasDetectedAuthToken) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("已检测到登录态 · 立即保存", fontWeight = FontWeight.Bold)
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
            Platform.TWITCH, Platform.KICK -> "${platform.displayName} 免登录即可完整使用全部功能，无需配置 Cookie"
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
