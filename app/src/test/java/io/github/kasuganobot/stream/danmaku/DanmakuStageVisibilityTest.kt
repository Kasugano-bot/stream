package io.github.kasuganobot.stream.danmaku

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuStageVisibilityTest {

    private class FakeSpriteBitmap(
        override val width: Int,
        override val height: Int
    ) : ImageBitmap {
        override val config: ImageBitmapConfig get() = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace get() = ColorSpaces.Srgb
        override val hasAlpha: Boolean get() = true
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    @Test
    fun effectiveEnabledAndIncomingFilterGateOnVisibilityAndPause() {
        val enabledCfg = DanmakuConfig(enabled = true)
        val disabledCfg = DanmakuConfig(enabled = false)

        assertTrue(isDanmakuStageEffectiveEnabled(enabledCfg, isVisible = true))
        assertFalse(isDanmakuStageEffectiveEnabled(enabledCfg, isVisible = false))
        assertFalse(isDanmakuStageEffectiveEnabled(disabledCfg, isVisible = true))
        assertFalse(isDanmakuStageEffectiveEnabled(disabledCfg, isVisible = false))

        assertTrue(shouldAcceptIncomingDanmaku(effectiveEnabled = true, isPaused = false))
        assertFalse(shouldAcceptIncomingDanmaku(effectiveEnabled = true, isPaused = true))
        assertFalse(shouldAcceptIncomingDanmaku(effectiveEnabled = false, isPaused = false))
    }

    @Test
    fun hidingStageForPiPImmediatelyPurgesFrozenBulletsSpriteCacheAndActiveState() {
        val cache = DanmakuSpriteCache(
            maxCacheBytes = DanmakuByteLruCache.MAX_CACHE_BYTES,
            customBaker = { _, scanEnd, _, _, _, padPx ->
                val w = (scanEnd.coerceAtLeast(1) * 24) + padPx * 2
                val h = 36 + padPx * 2
                DanmakuLaneAllocator.MeasuredGlyph(
                    widthPx = w.toFloat(),
                    heightPx = h.toFloat(),
                    payload = FakeSpriteBitmap(w, h)
                )
            }
        )
        cache.configure(fontSizePx = 32f, strokeWidthPx = 3f)

        val allocator = DanmakuLaneAllocator<ImageBitmap>()
        allocator.updateEnvironment(
            viewportWidthPx = 1920f,
            viewportHeightPx = 1080f,
            widthDp = 800f,
            fontSizePx = 32f,
            config = DanmakuConfig(enabled = true),
            strokeWidthPx = 3f,
            remeasureActive = { text, rgb -> cache.getOrBake(text, rgb) }
        )

        val emitter = ActiveStateEmitter()
        val emittedStates = mutableListOf<Boolean>()

        for (i in 1L..4L) {
            allocator.enqueue(
                DanmakuMessage(
                    id = i,
                    platform = Platform.BILIBILI,
                    userName = "u$i",
                    content = "画中画测试弹幕-$i",
                    type = DanmakuType.SCROLL,
                    timestampMs = 1_000L + i
                ),
                1_000L
            )
        }
        allocator.stepFrame(
            dtSec = 0.016f,
            nowMs = 1_016L,
            maxSpawnsPerFrame = 6,
            measurer = { text, rgb -> cache.getOrBake(text, rgb) }
        )
        emitter.emit(true, emittedStates::add)

        assertTrue(allocator.activeBullets.isNotEmpty())
        assertTrue(cache.currentBytes > 0)
        assertEquals(listOf(true), emittedStates)

        // Transitioning into PiP (isVisible = false) purges all active bullets, sprites, and resets active work
        purgeInactiveDanmakuStage(
            spriteCache = cache,
            allocator = allocator,
            activeStateEmitter = emitter,
            onActiveStateChanged = emittedStates::add
        )

        assertTrue(allocator.activeBullets.isEmpty())
        assertEquals(0, allocator.queuedCount)
        assertFalse(allocator.hasWork)
        assertEquals(0, cache.currentBytes)
        assertEquals(listOf(true, false), emittedStates)
        // A background stop and disposal can arrive back-to-back, then playback resumes.
        purgeInactiveDanmakuStage(cache, allocator, emitter, emittedStates::add)
        emitter.emit(true, emittedStates::add)
        assertEquals(listOf(true, false, true), emittedStates)
    }
}
