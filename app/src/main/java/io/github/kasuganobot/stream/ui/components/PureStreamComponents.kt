package io.github.kasuganobot.stream.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.LiveStatus
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.ui.theme.ExpressiveMotionSpecs
import io.github.kasuganobot.stream.ui.theme.LocalIsAmoledTheme
import io.github.kasuganobot.stream.ui.theme.adaptiveBrandColor
import io.github.kasuganobot.stream.ui.theme.brandColor
import java.util.Locale

// Modal sheets have their own window. Respect the larger inset on each edge
// without adding the navigation bar and the camera cutout together.
@Composable
internal fun Modifier.sheetSystemPadding(): Modifier = windowInsetsPadding(
    WindowInsets.navigationBars.union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
)

object UiFormatters {
    fun formatDurationClock(durationSec: Long): String {
        val safe = durationSec.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val seconds = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatByteSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
            safe >= 1_048_576L -> String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)
            safe >= 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun formatMediaBitrate(bps: Long): String {
        val safe = bps.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000L -> String.format(Locale.US, "%.1f Mbps", safe / 1_000_000.0)
            safe >= 1_000L -> String.format(Locale.US, "%d kbps", (safe + 500L) / 1_000L)
            else -> "0 kbps"
        }
    }

    fun formatNetworkSpeed(bytesPerSec: Long): String {
        val safe = bytesPerSec.coerceAtLeast(0L)
        return when {
            safe >= 10L * 1_048_576L -> String.format(Locale.US, "%.1f MB/s", safe / 1_048_576.0)
            safe >= 1_048_576L -> String.format(Locale.US, "%.2f MB/s", safe / 1_048_576.0)
            safe >= 1_024L -> String.format(Locale.US, "%d KB/s", (safe + 512L) / 1_024L)
            else -> "$safe B/s"
        }
    }

    fun formatStreamTelemetryLabel(
        mediaBitrateBps: Long,
        networkBytesPerSec: Long
    ): String {
        return "码率 ${formatMediaBitrate(mediaBitrateBps)} · 网速 ${formatNetworkSpeed(networkBytesPerSec)}"
    }

    fun platformRoomShareUrl(platform: Platform, roomId: String): String = when (platform) {
        Platform.BILIBILI -> "https://live.bilibili.com/$roomId"
        Platform.HUYA -> "https://www.huya.com/$roomId"
        Platform.DOUYU -> "https://www.douyu.com/$roomId"
        Platform.DOUYIN -> "https://live.douyin.com/$roomId"
        Platform.KUAISHOU -> "https://live.kuaishou.com/u/$roomId"
        Platform.TWITCH -> "https://www.twitch.tv/$roomId"
        Platform.KICK -> "https://kick.com/$roomId"
    }

    fun platformReferer(platform: Platform?): String = when (platform) {
        Platform.BILIBILI -> "https://live.bilibili.com/"
        Platform.HUYA -> "https://www.huya.com/"
        Platform.DOUYU -> "https://www.douyu.com/"
        Platform.DOUYIN -> "https://live.douyin.com/"
        Platform.KUAISHOU -> "https://live.kuaishou.com/"
        Platform.TWITCH -> "https://www.twitch.tv/"
        Platform.KICK -> "https://kick.com/"
        null -> "https://live.bilibili.com/"
    }

    /**
     * Adjusts danmaku RGB color so dark messages remain readable on dark/AMOLED surfaces
     * and white messages remain readable on light surfaces.
     */
    fun readableDanmakuColor(colorRgb: Int, isDarkSurface: Boolean): Color {
        val raw = Color((0xFF000000L or (colorRgb.toLong() and 0xFFFFFFL)).toInt())
        val lum = raw.luminance()
        return when {
            isDarkSurface && lum < 0.14f -> Color(0xFFE6EAFF)
            !isDarkSurface && lum > 0.85f -> Color(0xFF283048)
            else -> raw
        }
    }
}

fun copyTextToClipboard(context: Context, label: String, text: String, toastMsg: String = "已复制到剪贴板") {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
}

/**
 * Anti-hotlink aware Coil 3 image loader with sleek gradient monogram / cover fallback.
 */
@Composable
fun PlatformAsyncImage(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    platform: Platform? = null,
    widthPx: Int = 420,
    heightPx: Int = (widthPx * 9) / 16,
    contentScale: ContentScale = ContentScale.Crop,
    fallbackText: String = ""
) {
    val context = LocalContext.current
    val targetWidthPx = widthPx.coerceAtLeast(64)
    val targetHeightPx = heightPx.coerceAtLeast(64)
    val normalized = remember(url, targetWidthPx) {
        NetworkClientFactory.normalizeImageUrl(url, widthPx = targetWidthPx)
    }
    var loadFailed by remember(normalized) { mutableStateOf(normalized.isBlank()) }

    val accent = platform?.adaptiveBrandColor() ?: MaterialTheme.colorScheme.primary

    Box(modifier = modifier) {
        if (normalized.isNotBlank() && !loadFailed) {
            val request = remember(normalized, platform, targetWidthPx, targetHeightPx) {
                val headers = NetworkHeaders.Builder()
                    .set("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .set("Referer", UiFormatters.platformReferer(platform))
                    .build()
                ImageRequest.Builder(context)
                    .data(normalized)
                    .httpHeaders(headers)
                    .size(targetWidthPx, targetHeightPx)
                    .precision(Precision.INEXACT)
                    .allowHardware(true)
                    .crossfade(true)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = contentScale,
                onError = { loadFailed = true },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                accent.copy(alpha = 0.28f),
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (fallbackText.isNotBlank()) {
                    Text(
                        text = fallbackText.take(2),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/**
 * Material 3 Expressive shape-morphing filter pill:
 * morphs between a full 22.dp capsule (unselected) and a crisp 11.dp squircle (selected)
 * with bouncy spring physics and press scale feedback.
 */
@Composable
fun ExpressiveMorphChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentColor: Color = MaterialTheme.colorScheme.primary,
    leadingIcon: ImageVector? = null,
    leadingDotColor: Color? = null,
    trailingBadge: String? = null
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val cornerRadius by animateDpAsState(
        targetValue = when {
            isPressed -> 8.dp
            selected -> 12.dp
            else -> 22.dp
        },
        animationSpec = ExpressiveMotionSpecs.bouncySpatialSpring(),
        label = "chipCorner"
    )
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.95f else 1f,
        animationSpec = ExpressiveMotionSpecs.snappySpatialSpring(),
        label = "chipScale"
    )
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            accentColor.copy(alpha = 0.18f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        animationSpec = ExpressiveMotionSpecs.smoothEffectsSpring(),
        label = "chipBg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) {
            accentColor
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = ExpressiveMotionSpecs.smoothEffectsSpring(),
        label = "chipFg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            accentColor.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        },
        animationSpec = ExpressiveMotionSpecs.smoothEffectsSpring(),
        label = "chipBorder"
    )

    val shape = RoundedCornerShape(cornerRadius)
    Surface(
        shape = shape,
        color = containerColor,
        border = BorderStroke(if (selected) 1.4.dp else 1.dp, borderColor),
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(16.dp)
                )
            } else if (leadingDotColor != null) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(leadingDotColor)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) MaterialTheme.colorScheme.onSurface else contentColor,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
            if (!trailingBadge.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) accentColor.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        text = trailingBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }
            }
        }
    }
}

/**
 * Platform Filter Row supporting:
 * - `null` -> 精选聚合 (Cross-Platform Interleaved)
 * - [Platform.BILIBILI] -> 哔哩哔哩 (#FB7299)
 * - [Platform.HUYA] -> 虎牙直播 (#FF9500)
 * - [Platform.DOUYU] -> 斗鱼直播 (#FF5D23)
 * - [Platform.DOUYIN] -> 抖音直播 (#FE2C55)
 * - [Platform.KUAISHOU] -> 快手直播 (#FF4906)
 * - [Platform.TWITCH] -> Twitch (#9146FF / #A970FF)
 * - [Platform.KICK] -> Kick (#158800 light / #53FC18 dark)
 */
@Composable
fun PlatformFilterRow(
    selectedPlatform: Platform?,
    onSelectPlatform: (Platform?) -> Unit,
    modifier: Modifier = Modifier,
    includeAggregated: Boolean = true,
    aggregatedLabel: String = "精选聚合",
    countsByPlatform: Map<Platform?, Int>? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp)
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (includeAggregated) {
            ExpressiveMorphChip(
                selected = selectedPlatform == null,
                label = aggregatedLabel,
                accentColor = MaterialTheme.colorScheme.primary,
                leadingIcon = Icons.Default.AutoAwesome,
                trailingBadge = countsByPlatform?.get(null)?.toString(),
                onClick = { onSelectPlatform(null) }
            )
        }
        Platform.entries.forEach { platform ->
            val brand = platform.adaptiveBrandColor()
            ExpressiveMorphChip(
                selected = selectedPlatform == platform,
                label = platform.displayName,
                accentColor = brand,
                leadingDotColor = brand,
                trailingBadge = countsByPlatform?.get(platform)?.toString(),
                onClick = { onSelectPlatform(platform) }
            )
        }
    }
}

@Composable
fun PlatformBrandPill(
    platform: Platform,
    modifier: Modifier = Modifier,
    useFullName: Boolean = false
) {
    val brand = platform.brandColor()
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color.Black.copy(alpha = 0.62f),
        border = BorderStroke(1.dp, brand.copy(alpha = 0.72f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(brand)
            )
            Text(
                text = if (useFullName) platform.displayName else platform.shortName,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
fun LiveStatusBadge(
    status: LiveStatus,
    modifier: Modifier = Modifier,
    isPinned: Boolean = false
) {
    // Allocate infinite animation ONLY for active LIVE badges, and read its animated alpha
    // strictly inside GraphicsLayer (Draw phase) so feed grids and live rooms incur 0 idle recompositions.
    val pulseAlphaState = if (status == LiveStatus.LIVE) {
        val pulseTransition = rememberInfiniteTransition(label = "liveDotPulse")
        pulseTransition.animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(
                animation = tween(900),
                repeatMode = RepeatMode.Reverse
            ),
            label = "liveDotAlpha"
        )
    } else {
        null
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isPinned) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.PushPin,
                        contentDescription = "置顶",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(11.dp)
                    )
                    Text(
                        text = "置顶",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        val (bgColor, dotColor, label) = when (status) {
            LiveStatus.LIVE -> Triple(Color(0xCC0D1F18), Color(0xFF2EE59D), "直播中")
            LiveStatus.REPLAY -> Triple(Color(0xCC2A1F0A), Color(0xFFFFB74D), "轮播")
            LiveStatus.OFFLINE -> Triple(Color(0xB81D2028), Color(0xFF9EA4B8), "未开播")
        }

        Surface(
            shape = RoundedCornerShape(8.dp),
            color = bgColor,
            border = BorderStroke(0.8.dp, dotColor.copy(alpha = 0.45f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .graphicsLayer {
                            alpha = pulseAlphaState?.value ?: 1f
                        }
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/**
 * Adaptive Material 3 Expressive LiveRoomCard with:
 * - 16:9 Coil 3 cover + bottom gradient scrim
 * - Live status dot / 轮播 / 未开播 + 置顶 badge
 * - Human-readable viewer count pill & area tag
 * - Platform brand chip
 * - Streamer circular avatar + room title + streamer name + followed indicator
 * - Long-press callback for quick room info & follow/pin bottom sheet
 */
@Composable
fun LiveRoomCard(
    room: LiveRoom,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    isFollowed: Boolean = room.isFollowed,
    compact: Boolean = false
) {
    val isAmoled = LocalIsAmoledTheme.current
    val cardShape = RoundedCornerShape(if (compact) 14.dp else 18.dp)

    val containerColor = if (isAmoled) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }

    ElevatedCard(
        shape = cardShape,
        colors = CardDefaults.elevatedCardColors(containerColor = containerColor),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = if (isAmoled) 0.dp else 2.dp),
        modifier = modifier
            .then(
                if (isAmoled) {
                    Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, cardShape)
                } else {
                    Modifier
                }
            )
            .clip(cardShape)
            .combinedClickable(
                onClick = onClick,
                onLongClickLabel = "打开房间快捷菜单",
                onLongClick = onLongClick
            )
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
            ) {
                PlatformAsyncImage(
                    url = room.coverUrl.ifBlank { room.streamerAvatar },
                    contentDescription = room.title,
                    platform = room.platform,
                    widthPx = if (compact) 360 else 560,
                    fallbackText = room.streamerName.ifBlank { room.platform.shortName },
                    modifier = Modifier.fillMaxSize()
                )

                // Top & bottom cinema scrim for crisp badge legibility
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.36f),
                                0.35f to Color.Transparent,
                                0.62f to Color.Transparent,
                                1.0f to Color.Black.copy(alpha = 0.78f)
                            )
                        )
                )

                LiveStatusBadge(
                    status = room.status,
                    isPinned = room.isPinned,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                )

                PlatformBrandPill(
                    platform = room.platform,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                )

                if (room.areaName.isNotBlank() && !compact) {
                    Text(
                        text = room.areaName,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(horizontal = 8.dp, vertical = 7.dp)
                            .fillMaxWidth(0.55f)
                    )
                }

                if (room.status != LiveStatus.OFFLINE && (room.viewerCount > 0L || room.onlineText != "0")) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Black.copy(alpha = 0.54f),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.LocalFireDepartment,
                                contentDescription = null,
                                tint = Color(0xFFFF8A65),
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = room.onlineText,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = if (compact) 8.dp else 10.dp,
                        vertical = if (compact) 7.dp else 9.dp
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val avatarSize: Dp = if (compact) 26.dp else 34.dp
                val adaptiveBrand = room.platform.adaptiveBrandColor()
                PlatformAsyncImage(
                    url = room.streamerAvatar,
                    contentDescription = room.streamerName,
                    platform = room.platform,
                    widthPx = 140,
                    heightPx = 140,
                    fallbackText = room.streamerName,
                    modifier = Modifier
                        .size(avatarSize)
                        .clip(CircleShape)
                        .border(1.dp, adaptiveBrand.copy(alpha = 0.45f), CircleShape)
                )

                Spacer(modifier = Modifier.width(8.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = room.title.ifBlank { "${room.streamerName} 的直播间" },
                        style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(1.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = room.streamerName.ifBlank { "房间 ${room.roomId}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isFollowed) {
                            Icon(
                                imageVector = Icons.Filled.Favorite,
                                contentDescription = "已关注",
                                tint = adaptiveBrand,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Long-press Quick Room Info & Follow/Pin/Share Bottom Sheet used across Explore, Favorites, Categories, Search & History.
 */
@Composable
fun RoomQuickActionsSheet(
    room: LiveRoom,
    isFollowed: Boolean,
    isPinned: Boolean,
    onDismiss: () -> Unit,
    onEnterRoom: () -> Unit,
    onToggleFollow: () -> Unit,
    onTogglePin: () -> Unit,
    onSetGroups: (() -> Unit)? = null
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .sheetSystemPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PlatformAsyncImage(
                    url = room.coverUrl.ifBlank { room.streamerAvatar },
                    contentDescription = room.title,
                    platform = room.platform,
                    widthPx = 320,
                    fallbackText = room.streamerName,
                    modifier = Modifier
                        .width(116.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PlatformBrandPill(platform = room.platform, useFullName = true)
                        LiveStatusBadge(status = room.status, isPinned = isPinned)
                    }
                    Text(
                        text = room.title.ifBlank { "${room.streamerName} 的直播间" },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            append(room.streamerName)
                            append(" · 房间号 ")
                            append(room.roomId)
                            if (room.areaName.isNotBlank()) {
                                append(" · ")
                                append(room.areaName)
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (room.introduction.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Text(
                        text = room.introduction,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 18.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp)
                    )
                }
            }

            Button(
                onClick = {
                    onDismiss()
                    onEnterRoom()
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("立即进入直播间", style = MaterialTheme.typography.titleSmall)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        onToggleFollow()
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (isFollowed) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        }
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (isFollowed) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (isFollowed) "取消关注" else "关注主播")
                }

                if (isFollowed) {
                    FilledTonalButton(
                        onClick = { onTogglePin() },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (isPinned) "取消置顶" else "置顶主播")
                    }
                }
            }

            if (isFollowed && onSetGroups != null) {
                FilledTonalButton(
                    onClick = { onDismiss(); onSetGroups() },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("设置关注分组")
                }
            }

            OutlinedButton(
                onClick = {
                    val shareUrl = UiFormatters.platformRoomShareUrl(room.platform, room.roomId)
                    copyTextToClipboard(
                        context = context,
                        label = "PureStream Room URL",
                        text = shareUrl,
                        toastMsg = "已复制直播间链接：$shareUrl"
                    )
                    onDismiss()
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("复制直播间链接 (${room.platform.shortName} #${room.roomId})")
            }
        }
    }
}
