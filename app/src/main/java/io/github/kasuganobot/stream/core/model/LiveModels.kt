package io.github.kasuganobot.stream.core.model

import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
enum class Platform(
    val id: String,
    val displayName: String,
    val shortName: String,
    val brandColorArgb: Long,
    val supportsAccountLogin: Boolean = true
) {
    BILIBILI("bilibili", "哔哩哔哩", "B站", 0xFFFB7299),
    HUYA("huya", "虎牙直播", "虎牙", 0xFFFF9500),
    DOUYU("douyu", "斗鱼直播", "斗鱼", 0xFFFF5D23),
    DOUYIN("douyin", "抖音直播", "抖音", 0xFFFE2C55),
    KUAISHOU("kuaishou", "快手直播", "快手", 0xFFFF4906),
    TWITCH("twitch", "Twitch", "Twitch", 0xFF9146FF, supportsAccountLogin = false),
    KICK("kick", "Kick", "Kick", 0xFF53FC18, supportsAccountLogin = false);

    companion object {
        val loginSupportedEntries: List<Platform> = entries.filter { it.supportsAccountLogin }

        fun fromId(id: String): Platform? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

@Serializable
enum class LiveStatus {
    LIVE,
    REPLAY,
    OFFLINE
}

@Serializable
data class LiveRoom(
    val platform: Platform,
    val roomId: String,
    val realRoomId: String = roomId,
    val title: String,
    val coverUrl: String = "",
    val streamerName: String,
    val streamerAvatar: String = "",
    val areaName: String = "",
    val viewerCount: Long = 0L,
    val onlineText: String = formatViewerCount(viewerCount),
    val status: LiveStatus = LiveStatus.LIVE,
    val introduction: String = "",
    val isFollowed: Boolean = false,
    val isPinned: Boolean = false,
    val extraData: Map<String, String> = emptyMap()
) {
    val uniqueKey: String get() = "${platform.id}:$roomId"

    companion object {
        fun formatViewerCount(count: Long): String = when {
            count <= 0L -> "0"
            count >= 100_000_000L -> String.format(Locale.US, "%.1f亿", count / 100_000_000.0)
            count >= 10_000L -> String.format(Locale.US, "%.1f万", count / 10_000.0)
            else -> count.toString()
        }
    }
}

const val ROOM_ALIASES_EXTRA_KEY: String = "room_aliases"

fun isMeaningfulRoomAlias(id: String?): Boolean {
    val trimmed = id?.trim() ?: return false
    return trimmed.isNotEmpty() && trimmed != "0"
}

/**
 * Parses all meaningful persisted room aliases stored in [ROOM_ALIASES_EXTRA_KEY].
 */
fun parsePersistedRoomAliases(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(',', ';', '|')
        .map { it.trim() }
        .filter { isMeaningfulRoomAlias(it) }
}

/**
 * All canonical lowercase identity keys (`"<platform>:<id>"`) representing this room across
 * public room IDs, resolved real room IDs, and platform aliases such as Bilibili `short_id`
 * and merged historical aliases in [ROOM_ALIASES_EXTRA_KEY].
 */
fun LiveRoom.identityKeys(): Set<String> {
    val prefix = "${platform.id}:"
    val keys = LinkedHashSet<String>(6)
    val primary = roomId.trim()
    if (primary.isNotEmpty()) {
        keys.add((prefix + primary).lowercase(Locale.ROOT))
    }
    if (isMeaningfulRoomAlias(realRoomId)) {
        keys.add((prefix + realRoomId.trim()).lowercase(Locale.ROOT))
    }
    val shortId = extraData["short_id"]
    if (isMeaningfulRoomAlias(shortId)) {
        keys.add((prefix + shortId!!.trim()).lowercase(Locale.ROOT))
    }
    val requestedId = extraData["requestedRoomId"]
    if (isMeaningfulRoomAlias(requestedId)) {
        keys.add((prefix + requestedId!!.trim()).lowercase(Locale.ROOT))
    }
    for (alias in parsePersistedRoomAliases(extraData[ROOM_ALIASES_EXTRA_KEY])) {
        keys.add((prefix + alias).lowercase(Locale.ROOT))
    }
    return keys
}

fun LiveRoom.matchesRoomId(targetPlatform: Platform, targetRoomId: String): Boolean {
    if (platform != targetPlatform) return false
    val cleanTarget = targetRoomId.trim()
    if (cleanTarget.isEmpty()) return false
    if (roomId.trim().equals(cleanTarget, ignoreCase = true)) return true
    if (!isMeaningfulRoomAlias(cleanTarget)) return false
    if (isMeaningfulRoomAlias(realRoomId) && realRoomId.trim().equals(cleanTarget, ignoreCase = true)) {
        return true
    }
    val shortId = extraData["short_id"]
    if (isMeaningfulRoomAlias(shortId) && shortId!!.trim().equals(cleanTarget, ignoreCase = true)) {
        return true
    }
    val requestedId = extraData["requestedRoomId"]
    if (isMeaningfulRoomAlias(requestedId) && requestedId!!.trim().equals(cleanTarget, ignoreCase = true)) {
        return true
    }
    for (alias in parsePersistedRoomAliases(extraData[ROOM_ALIASES_EXTRA_KEY])) {
        if (alias.equals(cleanTarget, ignoreCase = true)) return true
    }
    return false
}

fun LiveRoom.matchesSameRoom(other: LiveRoom): Boolean {
    if (platform != other.platform) return false
    val aPrimary = roomId.trim()
    val bPrimary = other.roomId.trim()
    if (aPrimary.isNotEmpty() && aPrimary.equals(bPrimary, ignoreCase = true)) return true
    val aKeys = identityKeys()
    val bKeys = other.identityKeys()
    return aKeys.any { it in bKeys }
}

/**
 * Builds an O(1) lookup index from all canonical room identity keys to their saved [LiveRoom].
 * Primary `followKey` entries take precedence over secondary aliases.
 */
fun Iterable<LiveRoom>.buildRoomIdentityIndex(): Map<String, LiveRoom> {
    val index = LinkedHashMap<String, LiveRoom>()
    for (room in this) {
        val primary = room.roomId.trim()
        if (primary.isNotEmpty()) {
            index["${room.platform.id}:$primary".lowercase(Locale.ROOT)] = room
        }
    }
    for (room in this) {
        for (key in room.identityKeys()) {
            index.putIfAbsent(key, room)
        }
    }
    return index
}

fun Map<String, LiveRoom>.findMatchingRoom(room: LiveRoom): LiveRoom? {
    val primary = room.roomId.trim()
    if (primary.isNotEmpty()) {
        this["${room.platform.id}:$primary".lowercase(Locale.ROOT)]?.let { return it }
    }
    for (key in room.identityKeys()) {
        this[key]?.let { return it }
    }
    return null
}

@Serializable
data class LiveCategoryGroup(
    val platform: Platform,
    val id: String,
    val name: String,
    val children: List<LiveCategory>
)

@Serializable
data class LiveCategory(
    val platform: Platform,
    val id: String,
    val parentId: String,
    val name: String,
    val parentName: String = "",
    val iconUrl: String = ""
) {
    val uniqueKey: String get() = "${platform.id}:$parentId:$id"
}

@Serializable
data class StreamQuality(
    val id: String,
    val name: String,
    val bitrate: Int = 0,
    val sortOrder: Int = 0
) {
    val isAudioOnly: Boolean get() = id.equals("audio_only", ignoreCase = true)
}

@Serializable
data class StreamLine(
    val id: String,
    val name: String,
    val cdnTag: String = id,
    /** Codec advertised by the platform, when available. Never infer it from the URL. */
    val videoCodec: String? = null
)

@Serializable
enum class StreamFormat {
    FLV,
    HLS
}

data class StreamCandidateUrl(
    val line: StreamLine,
    val url: String,
    val format: StreamFormat,
    val headers: Map<String, String> = emptyMap(),
    /** True when the master HLS playlist declared this variant requires external `#EXT-X-MEDIA:TYPE=AUDIO`. */
    val hasExternalDemuxedAudio: Boolean = false
)

data class PlayableStream(
    val platform: Platform,
    val roomId: String,
    val realRoomId: String,
    val qualities: List<StreamQuality>,
    val lines: List<StreamLine>,
    val currentQuality: StreamQuality,
    val currentLine: StreamLine,
    val url: String,
    val candidateUrls: List<StreamCandidateUrl> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val format: StreamFormat = if (url.contains(".m3u8", ignoreCase = true)) StreamFormat.HLS else StreamFormat.FLV,
    val expiresAtEpochSec: Long? = null,
    /** Separate from video quality ranking on platforms which expose an optional audio playlist. */
    val audioOnlyQuality: StreamQuality? = null,
    /** True when the chosen HLS media playlist relies on an external demuxed audio rendition. */
    val hasExternalDemuxedAudio: Boolean = false
)

@Serializable
enum class DanmakuType {
    SCROLL,
    TOP,
    BOTTOM,
    SUPER_CHAT,
    SYSTEM
}

data class DanmakuMessage(
    val id: Long,
    val platform: Platform,
    val userName: String,
    val content: String,
    val colorRgb: Int = 0xFFFFFF,
    val type: DanmakuType = DanmakuType.SCROLL,
    val priceText: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
    val isSelf: Boolean = false
)

sealed interface DanmakuSendCapability {
    data class Supported(
        val maxLength: Int = 40,
        val cooldownMs: Long = 2_000L
    ) : DanmakuSendCapability

    data class Unsupported(
        val reason: String
    ) : DanmakuSendCapability
}

sealed interface DanmakuSendResult {
    data class Success(val serverMessageId: String = "") : DanmakuSendResult
    data class AuthRequired(val message: String = "请先登录该平台账号后再发送弹幕") : DanmakuSendResult
    data class AuthExpired(val message: String = "登录凭证已过期，请重新登录后再发送弹幕") : DanmakuSendResult
    data class RateLimited(
        val message: String = "发言过于频繁，请稍后再试",
        val retryAfterMs: Long = 3_000L
    ) : DanmakuSendResult
    data class Rejected(val message: String) : DanmakuSendResult
    data class Unsupported(val message: String) : DanmakuSendResult
    data class NetworkError(
        val message: String,
        val canFallbackHttp: Boolean = false
    ) : DanmakuSendResult
    /**
     * The danmaku payload was already handed off to the transport, but the connection dropped or timed
     * out before the server acknowledged it. Callers MUST NOT silently auto-retry (to avoid duplicates)
     * and MUST inform the user that delivery status is uncertain.
     */
    data class DeliveryUncertain(
        val message: String = "弹幕已发出但连接中断，送达状态未知，请勿重复发送"
    ) : DanmakuSendResult
}

sealed interface DanmakuEvent {
    data object Connected : DanmakuEvent
    data object Disconnected : DanmakuEvent
    data class Popularity(val count: Long) : DanmakuEvent
    data class Message(val message: DanmakuMessage) : DanmakuEvent
    data class Error(val reason: String) : DanmakuEvent
}

@Serializable
enum class DecodeMode(val displayName: String) {
    HARDWARE_DEFAULT("硬件解码（默认）"),
    SOFTWARE_ONLY("软件解码（兼容回退）")
}

@Serializable
enum class VideoAspectMode(val displayName: String) {
    CONTAIN("适应屏幕"),
    COVER("铺满裁剪"),
    FILL("拉伸全屏"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3")
}

@Serializable
data class DanmakuConfig(
    val enabled: Boolean = true,
    val areaFraction: Float = 0.5f,
    val opacity: Float = 0.85f,
    val fontSizeSp: Float = 16f,
    val speedFactor: Float = 1.0f,
    val strokeWidthDp: Float = 1.4f,
    val showScroll: Boolean = true,
    val showTop: Boolean = true,
    val showBottom: Boolean = true,
    val maxOnScreen: Int = 90
)

@Serializable
enum class ThemeModePreference(val displayName: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色模式"),
    DARK("深色模式"),
    AMOLED("纯黑省电 (AMOLED)")
}

@Serializable
data class AppPreferences(
    val defaultPlatform: Platform = Platform.BILIBILI,
    val decodeMode: DecodeMode = DecodeMode.HARDWARE_DEFAULT,
    val preferredQualityRank: Int = 0, // 0 = 原画/最高, 1 = 蓝光, 2 = 超清, 3 = 流畅
    val themeMode: ThemeModePreference = ThemeModePreference.SYSTEM,
    val dynamicColor: Boolean = true,
    val highRefreshRate: Boolean = true,
    val backgroundPlay: Boolean = true,
    val autoPiP: Boolean = true,
    val autoRefreshOnStall: Boolean = true,
    val autoCheckUpdate: Boolean = true,
    val compactFavorites: Boolean = false,
    val favoritesRefreshIntervalSec: Int = 60,
    val githubOwner: String = "Kasugano-bot",
    val githubRepo: String = "stream",
    val githubToken: String = "",
    val danmakuConfig: DanmakuConfig = DanmakuConfig(),
    val danmakuFilters: DanmakuFilters = DanmakuFilters()
)

@Serializable
data class RecordedVideoItem(
    val id: String,
    val platform: Platform,
    val roomId: String,
    val streamerName: String,
    val title: String,
    val fileName: String,
    val uriString: String,
    val filePath: String = "",
    val sizeBytes: Long,
    val durationSec: Long,
    val createdAtMs: Long,
    val isPartial: Boolean = false,
    val warning: String? = null
)

sealed interface RecordingState {
    data object Idle : RecordingState
    data class Recording(
        val fileName: String,
        val startedAtMs: Long,
        val bytesWritten: Long,
        val durationSec: Long
    ) : RecordingState
    data class Saved(
        val item: RecordedVideoItem,
        val isPartial: Boolean = item.isPartial,
        val warning: String? = item.warning
    ) : RecordingState
    data class Failed(val reason: String) : RecordingState
}

@Serializable
data class ReleaseApkCandidate(
    val apkAssetName: String,
    val apkSizeBytes: Long,
    val browserDownloadUrl: String?,
    val apiAssetUrl: String?
)

@Serializable
data class ReleaseUpdateInfo(
    val currentVersionName: String,
    val latestTagName: String,
    val latestVersionName: String,
    val hasUpdate: Boolean,
    val releaseTitle: String,
    val releaseNotes: String,
    val publishedAt: String,
    val apkAssetName: String?,
    val apkSizeBytes: Long,
    val browserDownloadUrl: String?,
    val apiAssetUrl: String?,
    val htmlReleaseUrl: String,
    val fallbackApkCandidates: List<ReleaseApkCandidate> = emptyList()
)

@Serializable
enum class PlatformAuthStatus {
    NOT_LOGGED_IN,
    UNVERIFIED,
    VERIFYING,
    VALID,
    EXPIRED,
    INVALID_FORMAT
}

@Serializable
data class PlatformAuthHealth(
    val platform: Platform,
    val status: PlatformAuthStatus = PlatformAuthStatus.NOT_LOGGED_IN,
    val accountName: String = "",
    val accountId: String = "",
    val statusMessage: String = "",
    val lastCheckedAtEpochMs: Long = 0L,
    val lastVerifiedValidAtEpochMs: Long = 0L,
    val lastAutoRenewedAtEpochMs: Long = 0L,
    val expiresAtEpochSec: Long? = null
) {
    val hasExpiredAlert: Boolean
        get() = status == PlatformAuthStatus.EXPIRED || status == PlatformAuthStatus.INVALID_FORMAT

    val isAuthenticatedValid: Boolean
        get() = status == PlatformAuthStatus.VALID

    val displayAccountSummary: String
        get() = when {
            accountName.isNotBlank() && accountId.isNotBlank() && accountName != accountId ->
                "$accountName ($accountId)"
            accountName.isNotBlank() -> accountName
            accountId.isNotBlank() -> "UID $accountId"
            else -> ""
        }
}

/**
 * Parses pasted URLs, mobile App share texts, or shorthand inputs across all 7 platforms:
 * - Bilibili: "https://live.bilibili.com/6" / "b站 6" / "bili:6"
 * - Huya: "https://www.huya.com/lpl" / "虎牙 lpl" / "huya:880205"
 * - Douyu: "https://www.douyu.com/9999" / "斗鱼 9999" / "douyu:9999"
 * - Douyin: "https://live.douyin.com/954422906607" / "https://v.douyin.com/iYAbCd/" / "抖音 954422906607"
 * - Kuaishou: "https://live.kuaishou.com/u/3xabtjri8u2svtg" / "https://v.kuaishou.com/2y3z4A" / "快手 3xabtjri8u2svtg"
 * - Twitch: "https://www.twitch.tv/shroud" / "https://m.twitch.tv/caedrel" / "twitch shroud" / "twitch:shroud"
 * - Kick: "https://kick.com/xqc" / "kick xqc" / "kick:xqc"
 */
data class DirectRoomTarget(val platform: Platform, val roomId: String)

object RoomInputParser {
    private val biliUrlRegex = Regex("""live\.bilibili\.com/(?:blanc/|h5/)?(\d+)""", RegexOption.IGNORE_CASE)
    private val huyaUrlRegex = Regex("""(?:www\.|m\.)?huya\.com/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val douyuUrlRegex = Regex("""(?:www\.|m\.)?douyu\.com/(?:topic/[^?]+\?rid=|beta/)?(\d+)""", RegexOption.IGNORE_CASE)

    // Douyin URL & share short-link patterns
    private val douyinShortUrlRegex = Regex("""v\.douyin\.com/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val douyinLiveWebRegex = Regex("""live\.douyin\.com/(\d{5,22})""", RegexOption.IGNORE_CASE)
    private val douyinMainLiveRegex = Regex(
        """(?:www\.|m\.)?douyin\.com/(?:(?:root/|follow/)?live/|\+)(\d{5,22})""",
        RegexOption.IGNORE_CASE
    )
    private val douyinReflowOrShareRegex = Regex(
        """(?:webcast\.amemv\.com/douyin/webcast/reflow|iesdouyin\.com/share/live)/(\d{10,22})""",
        RegexOption.IGNORE_CASE
    )
    private val douyinSecUidParamRegex = Regex("""[?&]sec_user_id=([A-Za-z0-9_-]+)""")

    // Kuaishou URL & share short-link patterns
    private val kuaishouShortUrlRegex = Regex("""v\.kuaishou\.com/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val kuaishouPrincipalParamRegex = Regex(
        """(?:kuaishou|gifshow|chenzhongtech)\.com/[^\s]*?[?&](?:principalId|userId|eid)=([A-Za-z0-9_-]{3,48})""",
        RegexOption.IGNORE_CASE
    )
    private val kuaishouLivePathRegex = Regex(
        """(?:live\.kuaishou\.com/(?:u|profile)|(?:www\.|m\.|c\.)?(?:kuaishou|gifshow)\.com/(?:fw/live|u|profile))/([A-Za-z0-9_-]{3,48})""",
        RegexOption.IGNORE_CASE
    )
    private val kuaishouShareTokenRegex = Regex(
        """(?:www\.|m\.)?kuaishou\.com/f/([A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE
    )

    // Twitch URL patterns (channel path, popout/moderator path, and player.twitch.tv/?channel=...)
    private val twitchPlayerParamRegex = Regex(
        """player\.twitch\.tv/\?(?:[^\s#]*?&)?channel=([A-Za-z0-9_]{2,25})(?:[&#\s]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val twitchChannelUrlRegex = Regex(
        """(?:(?:www\.|m\.|go\.)?twitch\.tv)/(?:(?:popout|moderator)/)?([A-Za-z0-9_]{2,25})(?:/([A-Za-z0-9_-]+))?(?:[/?#\s]|$)""",
        RegexOption.IGNORE_CASE
    )

    // Kick URL patterns
    private val kickChannelUrlRegex = Regex(
        """(?:(?:www\.|m\.|player\.)?kick\.com)/(?:popout/)?([A-Za-z0-9_-]{2,32})(?:/([A-Za-z0-9_-]+))?(?:[/?#\s]|$)""",
        RegexOption.IGNORE_CASE
    )

    private val prefixRegex = Regex(
        """^(b站|bilibili|bili|虎牙|huya|hy|斗鱼|douyu|dy|抖音|douyin|tiktok|快手|kuaishou|ks|twitch|tw|ttv|kick|kk)[\s:/：#-]+([A-Za-z0-9_.:-]{1,64})$""",
        RegexOption.IGNORE_CASE
    )
    private val pureRoomRegex = Regex("""^[A-Za-z0-9_-]{1,32}$""")

    private val huyaReservedPaths = setOf("g", "l", "cache.php")
    private val kuaishouReservedPaths = setOf("cate", "search", "live_api", "rest", "404", "undefined", "null")
    internal val TWITCH_RESERVED_PATHS = setOf(
        "directory", "videos", "video", "clip", "clips", "downloads", "jobs", "p", "products",
        "search", "settings", "subscriptions", "subs", "turbo", "user", "u", "wallet", "inventory",
        "drops", "friends", "messages", "prime", "store", "team", "teams", "login", "signup",
        "logout", "activate", "broadcast", "dashboard", "popout", "moderator", "embed", "bits",
        "privacy", "terms", "security", "about", "annual-recap", "moderator-dashboard"
    )
    private val twitchNonLiveSubpaths = setOf("clip", "clips", "video", "videos")
    internal val KICK_RESERVED_PATHS = setOf(
        "categories", "category", "browse", "search", "video", "videos", "clip", "clips",
        "following", "leaderboards", "transactions", "dashboard", "settings", "auth", "login",
        "register", "signup", "terms-of-service", "privacy-policy", "dmca-policy",
        "community-guidelines", "help", "about", "api", "sanctum", "cdn-cgi", "popout", "embed",
        "logout"
    )
    private val kickNonLiveSubpaths = setOf("clip", "clips", "video", "videos")

    fun parseUrlOrPrefixed(raw: String): DirectRoomTarget? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        biliUrlRegex.find(text)?.groupValues?.getOrNull(1)?.let {
            return DirectRoomTarget(Platform.BILIBILI, it)
        }
        douyuUrlRegex.find(text)?.groupValues?.getOrNull(1)?.let {
            return DirectRoomTarget(Platform.DOUYU, it)
        }
        huyaUrlRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf {
            it.lowercase(Locale.ROOT) !in huyaReservedPaths
        }?.let {
            return DirectRoomTarget(Platform.HUYA, it)
        }

        // Douyin URLs & share links
        douyinLiveWebRegex.find(text)?.groupValues?.getOrNull(1)?.let {
            return DirectRoomTarget(Platform.DOUYIN, it)
        }
        douyinMainLiveRegex.find(text)?.groupValues?.getOrNull(1)?.let {
            return DirectRoomTarget(Platform.DOUYIN, it)
        }
        douyinReflowOrShareRegex.find(text)?.groupValues?.getOrNull(1)?.let { roomId ->
            val secUid = douyinSecUidParamRegex.find(text)?.groupValues?.getOrNull(1).orEmpty()
            val encodedTarget = if (secUid.isNotEmpty()) "reflow:$roomId:$secUid" else roomId
            return DirectRoomTarget(Platform.DOUYIN, encodedTarget)
        }
        douyinShortUrlRegex.find(text)?.groupValues?.getOrNull(1)?.let { code ->
            return DirectRoomTarget(Platform.DOUYIN, "v.douyin.com:$code")
        }

        // Kuaishou URLs & share links
        kuaishouPrincipalParamRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf {
            it.lowercase(Locale.ROOT) !in kuaishouReservedPaths
        }?.let {
            return DirectRoomTarget(Platform.KUAISHOU, it)
        }
        kuaishouLivePathRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf {
            it.lowercase(Locale.ROOT) !in kuaishouReservedPaths
        }?.let {
            return DirectRoomTarget(Platform.KUAISHOU, it)
        }
        kuaishouShareTokenRegex.find(text)?.groupValues?.getOrNull(1)?.let { token ->
            return DirectRoomTarget(Platform.KUAISHOU, "ks_f:$token")
        }
        kuaishouShortUrlRegex.find(text)?.groupValues?.getOrNull(1)?.let { code ->
            return DirectRoomTarget(Platform.KUAISHOU, "v.kuaishou.com:$code")
        }

        // Twitch URLs
        twitchPlayerParamRegex.find(text)?.groupValues?.getOrNull(1)?.let { ch ->
            val lower = ch.lowercase(Locale.ROOT)
            if (lower !in TWITCH_RESERVED_PATHS) {
                return DirectRoomTarget(Platform.TWITCH, lower)
            }
        }
        twitchChannelUrlRegex.find(text)?.let { match ->
            val ch = match.groupValues[1].lowercase(Locale.ROOT)
            val subpath = match.groupValues.getOrNull(2).orEmpty().lowercase(Locale.ROOT)
            if (ch !in TWITCH_RESERVED_PATHS && subpath !in twitchNonLiveSubpaths) {
                return DirectRoomTarget(Platform.TWITCH, ch)
            }
        }

        // Kick URLs
        kickChannelUrlRegex.find(text)?.let { match ->
            val slug = match.groupValues[1].lowercase(Locale.ROOT)
            val subpath = match.groupValues.getOrNull(2).orEmpty().lowercase(Locale.ROOT)
            if (slug !in KICK_RESERVED_PATHS && subpath !in kickNonLiveSubpaths) {
                return DirectRoomTarget(Platform.KICK, slug)
            }
        }

        prefixRegex.find(text)?.let { match ->
            val p = when (match.groupValues[1].lowercase(Locale.ROOT)) {
                "b站", "bilibili", "bili" -> Platform.BILIBILI
                "虎牙", "huya", "hy" -> Platform.HUYA
                "斗鱼", "douyu", "dy" -> Platform.DOUYU
                "抖音", "douyin", "tiktok" -> Platform.DOUYIN
                "快手", "kuaishou", "ks" -> Platform.KUAISHOU
                "twitch", "tw", "ttv" -> Platform.TWITCH
                "kick", "kk" -> Platform.KICK
                else -> null
            }
            if (p != null) {
                val targetId = if (p == Platform.TWITCH || p == Platform.KICK) {
                    match.groupValues[2].lowercase(Locale.ROOT)
                } else {
                    match.groupValues[2]
                }
                return DirectRoomTarget(p, targetId)
            }
        }
        return null
    }

    fun isCandidateRoomId(raw: String): Boolean = pureRoomRegex.matches(raw.trim())
}
