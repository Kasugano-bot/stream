package io.github.kasuganobot.stream.player

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput

/** Both players use only audio and video. Danmaku are rendered separately in Compose. */
@OptIn(UnstableApi::class)
internal open class StreamRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildTextRenderers(
        context: Context, output: TextOutput, outputLooper: Looper,
        extensionRendererMode: Int, out: ArrayList<Renderer>
    ) = Unit

    override fun buildImageRenderers(context: Context, out: ArrayList<Renderer>) = Unit

    @Suppress("OVERRIDE_DEPRECATION")
    override fun buildImageRenderers(out: ArrayList<Renderer>) = Unit

    override fun buildCameraMotionRenderers(
        context: Context, extensionRendererMode: Int, out: ArrayList<Renderer>
    ) = Unit
}
