package io.github.kasuganobot.stream.danmaku

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSpriteCacheTest {

    private class FakeImageBitmap(
        override val width: Int,
        override val height: Int,
        val tag: String = ""
    ) : ImageBitmap {
        override val config: ImageBitmapConfig
            get() = ImageBitmapConfig.Argb8888
        override val colorSpace: ColorSpace
            get() = ColorSpaces.Srgb
        override val hasAlpha: Boolean
            get() = true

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
    fun byteLruCacheEnforces12MbFootprintAndPromotesHotSpritesOnHit() {
        assertEquals(12 * 1024 * 1024, DanmakuByteLruCache.MAX_CACHE_BYTES)

        val lru = DanmakuByteLruCache<DanmakuSpriteKey, FakeImageBitmap>(
            maxBytes = DanmakuByteLruCache.MAX_CACHE_BYTES,
            sizeOfBytes = { _, bmp ->
                DanmakuSpriteCache.computeArgb8888Bytes(bmp.width, bmp.height)
            }
        )

        // Each 512 x 128 ARGB_8888 sprite occupies 512 * 128 * 4 = 262,144 bytes (256 KB).
        // 12 MB (12,582,912 bytes) holds at most 48 such sprites simultaneously.
        val hotKey = DanmakuSpriteKey.of("666666", 0xFFFFFF)
        val hotSprite = FakeImageBitmap(width = 512, height = 128, tag = "hot-666666")
        lru.put(hotKey, hotSprite)
        assertEquals(262_144, lru.currentBytes)

        for (i in 1..60) {
            if (i % 10 == 0) {
                // Touch "666666" periodically to keep it at MRU position
                assertSame(hotSprite, lru[hotKey])
            }
            val key = DanmakuSpriteKey.of("弹幕-$i", 0xFFFFFF)
            lru.put(key, FakeImageBitmap(width = 512, height = 128, tag = "item-$i"))
            assertTrue(
                "Cache footprint (${lru.currentBytes}) must never exceed 12 MB",
                lru.currentBytes <= DanmakuByteLruCache.MAX_CACHE_BYTES
            )
        }

        // 61 unique 256 KB sprites inserted into 12 MB (48-slot capacity) -> 13 eldest evicted
        assertEquals(48, lru.size)
        assertEquals(12 * 1024 * 1024, lru.currentBytes)
        assertEquals(13, lru.evictionCount)

        // Frequently hit "666666" sprite must remain resident, while untouched early items evicted
        assertSame(hotSprite, lru[hotKey])
        assertNull(lru[DanmakuSpriteKey.of("弹幕-1", 0xFFFFFF)])
        assertNotNull(lru[DanmakuSpriteKey.of("弹幕-60", 0xFFFFFF)])

        lru.clear()
        assertEquals(0, lru.currentBytes)
        assertEquals(0, lru.size)
    }

    @Test
    fun spriteCacheShares666666HitsAcrossIdenticalRgbAndInvalidatesOnFontOrStrokeChange() {
        var bakeCount = 0
        var lastPadPx = -1
        var lastFontSizePx = -1f
        var lastStrokeWidthPx = -1f

        val cache = DanmakuSpriteCache(
            maxCacheBytes = DanmakuByteLruCache.MAX_CACHE_BYTES,
            customBaker = { text, scanEnd, fillRgb, fontPx, strokePx, padPx ->
                bakeCount++
                lastPadPx = padPx
                lastFontSizePx = fontPx
                lastStrokeWidthPx = strokePx
                val w = DanmakuSpriteCache.clampTextureWidthPx(scanEnd * 24f, padPx)
                val h = DanmakuSpriteCache.clampTextureHeightPx(fontPx.toInt(), padPx)
                DanmakuLaneAllocator.MeasuredGlyph(
                    widthPx = w.toFloat(),
                    heightPx = h.toFloat(),
                    payload = FakeImageBitmap(width = w, height = h, tag = "$text:$fillRgb")
                )
            }
        )

        assertTrue(cache.configure(fontSizePx = 36f, strokeWidthPx = 3.2f))
        // Re-configuring with identical metrics (e.g. during opacity slider drag) is a no-op
        assertFalse(cache.configure(fontSizePx = 36f, strokeWidthPx = 3.2f))

        val first666 = cache.getOrBake("666666", 0xFFFFFF)
        // pad = ceil(3.2) + 2 = 4 + 2 = 6
        assertEquals(6, lastPadPx)
        assertEquals(1, bakeCount)

        // 99 subsequent "666666" lookups (including ARGB-prefixed 0xFFFFFFFF) share the exact sprite!
        repeat(50) {
            val hit = cache.getOrBake("666666", 0xFFFFFF)
            assertSame(first666, hit)
            assertSame(first666.payload, hit.payload)
        }
        repeat(49) {
            val hitWithAlphaBits = cache.getOrBake("666666", 0xFFFFFFFF.toInt())
            assertSame(first666, hitWithAlphaBits)
        }
        assertEquals(1, bakeCount)
        assertEquals(1, cache.missCount)
        assertEquals(99, cache.hitCount)
        assertEquals(1, cache.entryCount)

        // Different fill color RGB bakes a distinct sprite without evicting white "666666"
        val red666 = cache.getOrBake("666666", 0xFF3333)
        assertNotSame(first666.payload, red666.payload)
        assertEquals(2, bakeCount)
        assertEquals(2, cache.entryCount)
        assertSame(first666, cache.getOrBake("666666", 0xFFFFFF))

        // Changing strokeWidthPx alone invalidates cached sprites and updates padding
        assertTrue(cache.configure(fontSizePx = 36f, strokeWidthPx = 5.4f))
        assertEquals(0, cache.currentBytes)
        assertEquals(0, cache.entryCount)

        val rebakedStroke = cache.getOrBake("666666", 0xFFFFFF)
        // pad = ceil(5.4) + 2 = 6 + 2 = 8
        assertEquals(8, lastPadPx)
        assertEquals(5.4f, lastStrokeWidthPx, 0.001f)
        assertNotSame(first666.payload, rebakedStroke.payload)

        // Changing fontSizePx alone also invalidates cached sprites
        assertTrue(cache.configure(fontSizePx = 44f, strokeWidthPx = 5.4f))
        assertEquals(0, cache.currentBytes)
        cache.getOrBake("666666", 0xFFFFFF)
        assertEquals(44f, lastFontSizePx, 0.001f)
    }

    @Test
    fun surrogateSafeTruncationAndGpuTextureClampingPreventBrokenEmojiAnd2048Overflow() {
        // Emoji 🔥 = "\uD83D\uDD25" (2 UTF-16 code units: high surrogate at 119, low at 120)
        val splitBoundaryText = "A".repeat(119) + "\uD83D\uDD25" + "尾部超长文本"
        val safeEndSplit = DanmakuSpriteCache.clampSurrogateSafeEnd(splitBoundaryText, 120)
        assertEquals(
            "Must step back 1 code unit when index 119 is a high surrogate",
            119,
            safeEndSplit
        )
        assertFalse(Character.isHighSurrogate(splitBoundaryText[safeEndSplit - 1]))

        // Emoji fits cleanly at indices 118..119 (total 120 code units)
        val exactFitEmojiText = "A".repeat(118) + "\uD83D\uDD25" + "多余字符"
        val safeEndExact = DanmakuSpriteCache.clampSurrogateSafeEnd(exactFitEmojiText, 120)
        assertEquals(120, safeEndExact)
        assertTrue(Character.isLowSurrogate(exactFitEmojiText[safeEndExact - 1]))

        // GPU max texture dimensions strictly clamped to (1..2048) x (1..256)
        val pad = DanmakuSpriteCache.computePaddingPx(4.2f) // ceil(4.2) + 2 = 7
        assertEquals(7, pad)
        assertEquals(2048, DanmakuSpriteCache.clampTextureWidthPx(rawAdvancePx = 9_500f, padPx = pad))
        assertEquals(256, DanmakuSpriteCache.clampTextureHeightPx(rawTextHeightPx = 600, padPx = pad))
        assertTrue(DanmakuSpriteCache.clampTextureWidthPx(rawAdvancePx = 0f, padPx = 0) >= 1)
        assertTrue(DanmakuSpriteCache.clampTextureHeightPx(rawTextHeightPx = 0, padPx = 0) >= 1)
    }
}
