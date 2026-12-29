package io.github.kasuganobot.stream.ui.components

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Precision
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.network.NetworkClientFactory

/** Shared TV and phone cover request. The caller supplies the themed placeholder. */
@Composable
internal fun PlatformThumbnail(
    url: String,
    contentDescription: String?,
    modifier: Modifier,
    platform: Platform?,
    widthPx: Int,
    heightPx: Int = (widthPx * 9) / 16,
    contentScale: ContentScale = ContentScale.Crop,
    fallback: @Composable () -> Unit
) {
    val context = LocalContext.current
    // Firmware can disable window acceleration even though MediaCodec still renders
    // to a SurfaceView. A software Canvas cannot draw Bitmap.Config.HARDWARE covers.
    val host = LocalView.current
    val hardware = host.isHardwareAccelerated && host.layerType != View.LAYER_TYPE_SOFTWARE
    val targetWidthPx = widthPx.coerceAtLeast(64)
    val targetHeightPx = heightPx.coerceAtLeast(64)
    val normalized = remember(url, targetWidthPx) {
        NetworkClientFactory.normalizeImageUrl(url, widthPx = targetWidthPx)
    }
    var loadFailed by remember(normalized) { mutableStateOf(normalized.isBlank()) }

    Box(modifier = modifier) {
        if (normalized.isNotBlank() && !loadFailed) {
            val request = remember(context, normalized, platform, targetWidthPx, targetHeightPx, hardware) {
                val headers = NetworkHeaders.Builder()
                    .set("User-Agent", NetworkClientFactory.DESKTOP_CHROME_UA)
                    .set("Referer", UiFormatters.platformReferer(platform))
                    .build()
                ImageRequest.Builder(context)
                    .data(normalized)
                    .httpHeaders(headers)
                    .size(targetWidthPx, targetHeightPx)
                    .precision(Precision.INEXACT)
                    .allowHardware(hardware)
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
            fallback()
        }
    }
}
