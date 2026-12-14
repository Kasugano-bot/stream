package io.github.kasuganobot.stream.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class Platform(
    val id: String,
    val displayName: String,
    val shortName: String,
    val brandColorArgb: Long
) {
    BILIBILI("bilibili", "哔哩哔哩", "B站", 0xFFFB7299),
    HUYA("huya", "虎牙直播", "虎牙", 0xFFFF9500),
    DOUYU("douyu", "斗鱼直播", "斗鱼", 0xFFFF5D23);

    companion object {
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
            count >= 100_000_000L -> String.format("%.1f亿", count / 100_000_000.0)
            count >= 10_000L -> String.format("%.1f万", count / 10_000.0)
            else -> count.toString()
        }
    }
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
)

@Serializable
data class StreamLine(
    val id: String,
    val name: String,
    val cdnTag: String = id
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
    val headers: Map<String, String> = emptyMap()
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
    val expiresAtEpochSec: Long? = null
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
    val timestampMs: Long = System.currentTimeMillis()
)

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
    val danmakuConfig: DanmakuConfig = DanmakuConfig()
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
    val createdAtMs: Long
)

sealed interface RecordingState {
    data object Idle : RecordingState
    data class Recording(
        val fileName: String,
        val startedAtMs: Long,
        val bytesWritten: Long,
        val durationSec: Long
    ) : RecordingState
    data class Saved(val item: RecordedVideoItem) : RecordingState
    data class Failed(val reason: String) : RecordingState
}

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
    val htmlReleaseUrl: String
)

/**
 * Parses pasted URLs or shorthand inputs like:
 * - "https://live.bilibili.com/6" / "b站 6" / "bili:6"
 * - "https://www.huya.com/lpl" / "虎牙 lpl" / "huya:880205"
 * - "https://www.douyu.com/9999" / "斗鱼 9999" / "douyu:9999"
 */
data class DirectRoomTarget(val platform: Platform, val roomId: String)

object RoomInputParser {
    private val biliUrlRegex = Regex("""live\.bilibili\.com/(?:blanc/|h5/)?(\d+)""", RegexOption.IGNORE_CASE)
    private val huyaUrlRegex = Regex("""(?:www\.|m\.)?huya\.com/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val douyuUrlRegex = Regex("""(?:www\.|m\.)?douyu\.com/(?:topic/[^?]+\?rid=|beta/)?(\d+)""", RegexOption.IGNORE_CASE)
    private val prefixRegex = Regex("""^(b站|bilibili|bili|虎牙|huya|hy|斗鱼|douyu|dy)[\s:/：#-]+([A-Za-z0-9_-]+)$""", RegexOption.IGNORE_CASE)
    private val pureRoomRegex = Regex("""^[A-Za-z0-9_-]{1,24}$""")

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
            it.lowercase() !in setOf("g", "l", "cache.php")
        }?.let {
            return DirectRoomTarget(Platform.HUYA, it)
        }
        prefixRegex.find(text)?.let { match ->
            val p = when (match.groupValues[1].lowercase()) {
                "b站", "bilibili", "bili" -> Platform.BILIBILI
                "虎牙", "huya", "hy" -> Platform.HUYA
                "斗鱼", "douyu", "dy" -> Platform.DOUYU
                else -> null
            }
            if (p != null) return DirectRoomTarget(p, match.groupValues[2])
        }
        return null
    }

    fun isCandidateRoomId(raw: String): Boolean = pureRoomRegex.matches(raw.trim())
}
