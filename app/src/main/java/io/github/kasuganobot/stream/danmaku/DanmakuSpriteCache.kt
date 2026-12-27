package io.github.kasuganobot.stream.danmaku

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin, byte-bounded access-order LRU cache for pre-baked danmaku sprites.
 *
 * Evicted entries are simply unreferenced without synchronous `Bitmap.recycle()` calls so
 * Android's `RenderThread` can finish any in-flight hardware draw commands safely while API 28+
 * `NativeAllocationRegistry` reclaims pixel memory once unreferenced.
 */
class DanmakuByteLruCache<K, V>(
    val maxBytes: Int = MAX_CACHE_BYTES,
    private val sizeOfBytes: (K, V) -> Int
) {
    init {
        require(maxBytes > 0) { "maxBytes must be > 0, got $maxBytes" }
    }

    private class CacheEntry<V>(
        val value: V,
        val bytes: Int
    )

    private val map = LinkedHashMap<K, CacheEntry<V>>(256, 0.75f, true)

    var currentBytes: Int = 0
        private set

    val size: Int
        get() = map.size

    var hitCount: Int = 0
        private set

    var missCount: Int = 0
        private set

    var evictionCount: Int = 0
        private set

    operator fun get(key: K): V? {
        val entry = map[key]
        return if (entry != null) {
            hitCount++
            entry.value
        } else {
            missCount++
            null
        }
    }

    fun put(key: K, value: V): V? {
        val entryBytes = sizeOfBytes(key, value).coerceAtLeast(1)
        val previous = map.remove(key)
        if (previous != null) {
            currentBytes -= previous.bytes
        }
        map[key] = CacheEntry(value = value, bytes = entryBytes)
        currentBytes += entryBytes
        trimToSize(maxBytes)
        return previous?.value
    }

    inline fun getOrPut(key: K, create: () -> V): V {
        get(key)?.let { return it }
        val created = create()
        put(key, created)
        return created
    }

    fun containsKey(key: K): Boolean = map.containsKey(key)

    fun trimToSize(targetBytes: Int) {
        val clampedTarget = targetBytes.coerceAtLeast(0)
        val iterator = map.entries.iterator()
        while (currentBytes > clampedTarget && iterator.hasNext()) {
            val eldest = iterator.next()
            iterator.remove()
            currentBytes -= eldest.value.bytes
            evictionCount++
        }
        if (map.isEmpty()) {
            currentBytes = 0
        }
    }

    fun clear() {
        map.clear()
        currentBytes = 0
    }

    companion object {
        const val MAX_CACHE_BYTES: Int = 4 * 1024 * 1024
    }
}

/**
 * Normalized cache key pairing clamped display text with 24-bit opaque fill RGB (`0x000000..0xFFFFFF`).
 * Opacity is deliberately excluded so live opacity slider adjustments run at 120fps without invalidating sprites.
 */
data class DanmakuSpriteKey(
    val text: String,
    val fillColorRgb: Int
) {
    companion object {
        fun of(text: String, fillColorRgb: Int): DanmakuSpriteKey =
            DanmakuSpriteKey(text = text, fillColorRgb = fillColorRgb and 0xFFFFFF)
    }
}

/**
 * Pre-baked [ImageBitmap] sprite cache using single reusable [TextPaint] instances and a scratch
 * [Canvas] so the 120Hz [DanmakuStage] draw loop blits each bullet in a single hardware texture quad.
 */
class DanmakuSpriteCache internal constructor(
    maxCacheBytes: Int,
    private val customBaker: ((
        text: String,
        scanEnd: Int,
        fillColorRgb: Int,
        fontSizePx: Float,
        strokeWidthPx: Float,
        padPx: Int
    ) -> DanmakuLaneAllocator.MeasuredGlyph<ImageBitmap>)?
) {
    constructor(maxCacheBytes: Int = DanmakuByteLruCache.MAX_CACHE_BYTES) : this(
        maxCacheBytes = maxCacheBytes,
        customBaker = null
    )

    private val fillPaint: TextPaint = TextPaint(SHARED_PAINT_FLAGS).apply {
        style = Paint.Style.FILL
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
        isFakeBoldText = false
        alpha = 255
    }

    private val strokePaint: TextPaint = TextPaint(SHARED_PAINT_FLAGS).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
        isFakeBoldText = false
        alpha = 255
    }

    private val fontMetrics: Paint.FontMetrics = Paint.FontMetrics()
    private val scratchCanvas: Canvas = Canvas()
    private val measuredWidthScratch: FloatArray = FloatArray(1)

    private val cache = DanmakuByteLruCache<DanmakuSpriteKey, DanmakuLaneAllocator.MeasuredGlyph<ImageBitmap>>(
        maxBytes = maxCacheBytes,
        sizeOfBytes = { _, glyph ->
            val img = glyph.payload
            computeArgb8888Bytes(
                widthPx = max(img.width, glyph.widthPx.toInt()),
                heightPx = max(img.height, glyph.heightPx.toInt())
            )
        }
    )

    var configuredFontSizePx: Float = -1f
        private set

    var configuredStrokeWidthPx: Float = -1f
        private set

    val currentBytes: Int
        get() = cache.currentBytes

    val entryCount: Int
        get() = cache.size

    val hitCount: Int
        get() = cache.hitCount

    val missCount: Int
        get() = cache.missCount

    val evictionCount: Int
        get() = cache.evictionCount

    /**
     * Updates shared [fillPaint] and [strokePaint] metrics and clears cached sprites whenever
     * either [fontSizePx] or [strokeWidthPx] changes.
     */
    fun configure(fontSizePx: Float, strokeWidthPx: Float): Boolean {
        val safeFontPx = fontSizePx.coerceAtLeast(8f)
        val safeStrokePx = strokeWidthPx.coerceAtLeast(0f)
        val changed = configuredFontSizePx < 0f ||
            abs(configuredFontSizePx - safeFontPx) > METRIC_CHANGE_EPSILON ||
            abs(configuredStrokeWidthPx - safeStrokePx) > METRIC_CHANGE_EPSILON
        if (!changed) return false

        configuredFontSizePx = safeFontPx
        configuredStrokeWidthPx = safeStrokePx

        fillPaint.textSize = safeFontPx
        strokePaint.textSize = safeFontPx
        strokePaint.strokeWidth = safeStrokePx * 2f
        fillPaint.getFontMetrics(fontMetrics)

        cache.clear()
        return true
    }

    fun getOrBake(
        text: String,
        fillColorRgb: Int
    ): DanmakuLaneAllocator.MeasuredGlyph<ImageBitmap> {
        if (configuredFontSizePx < 0f) {
            configure(fontSizePx = DEFAULT_FONT_SIZE_PX, strokeWidthPx = DEFAULT_STROKE_WIDTH_PX)
        }
        val normalizedRgb = fillColorRgb and 0xFFFFFF
        val scanEnd = clampSurrogateSafeEnd(text, MAX_SCAN_CODE_UNITS)
        val keyText = if (scanEnd == text.length) text else text.substring(0, scanEnd)
        val key = DanmakuSpriteKey(text = keyText, fillColorRgb = normalizedRgb)

        return cache.getOrPut(key) {
            val padPx = computePaddingPx(configuredStrokeWidthPx)
            val baker = customBaker
            if (baker != null) {
                baker(
                    keyText,
                    keyText.length,
                    normalizedRgb,
                    configuredFontSizePx,
                    configuredStrokeWidthPx,
                    padPx
                )
            } else {
                bakeAndroidSprite(
                    text = keyText,
                    scanEnd = keyText.length,
                    normalizedFillRgb = normalizedRgb,
                    padPx = padPx
                )
            }
        }
    }

    fun clear() {
        cache.clear()
    }

    fun trimToSize(targetBytes: Int) {
        cache.trimToSize(targetBytes)
    }

    /** The same clipping and padding as a rendered sprite, without allocating its pixels. */
    internal fun measureWidth(text: String): Float {
        if (configuredFontSizePx < 0f) configure(DEFAULT_FONT_SIZE_PX, DEFAULT_STROKE_WIDTH_PX)
        val padding = computePaddingPx(configuredStrokeWidthPx)
        return measureLayout(text, clampSurrogateSafeEnd(text), padding) { _, width -> width.toFloat() }
    }

    private inline fun <T> measureLayout(
        text: String, scanEnd: Int, padPx: Int, result: (Int, Int) -> T
    ): T {
        val maxContentWidthPx = (MAX_TEXTURE_WIDTH_PX - padPx * 2).coerceAtLeast(1).toFloat()
        var drawEnd = scanEnd
        var rawAdvance = if (scanEnd > 0) fillPaint.measureText(text, 0, scanEnd) else 0f

        if (rawAdvance > maxContentWidthPx && scanEnd > 0) {
            val brokenCount = fillPaint.breakText(
                text,
                0,
                scanEnd,
                true,
                maxContentWidthPx,
                measuredWidthScratch
            ).coerceIn(0, scanEnd)
            drawEnd = clampSurrogateSafeEnd(text, brokenCount)
            rawAdvance = when {
                drawEnd <= 0 -> 0f
                drawEnd == brokenCount -> measuredWidthScratch[0]
                else -> fillPaint.measureText(text, 0, drawEnd)
            }
        }

        return result(drawEnd, clampTextureWidthPx(rawAdvancePx = rawAdvance, padPx = padPx))
    }

    private fun bakeAndroidSprite(
        text: String,
        scanEnd: Int,
        normalizedFillRgb: Int,
        padPx: Int
    ): DanmakuLaneAllocator.MeasuredGlyph<ImageBitmap> = measureLayout(text, scanEnd, padPx) { drawEnd, bitmapWidth ->
        val ascentPx = (-fontMetrics.ascent).takeIf { it > 0f } ?: configuredFontSizePx
        val descentPx = fontMetrics.descent.coerceAtLeast(0f)
        val rawTextHeightPx = ceil(ascentPx + descentPx).toInt().coerceAtLeast(1)

        val bitmapHeight = clampTextureHeightPx(rawTextHeightPx = rawTextHeightPx, padPx = padPx)

        val bitmap = createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
        scratchCanvas.setBitmap(bitmap)
        try {
            if (drawEnd > 0) {
                val drawX = padPx.toFloat()
                val baselineY = (padPx.toFloat() + ascentPx)
                    .coerceAtMost((bitmapHeight - padPx).toFloat())
                    .coerceAtLeast(padPx.toFloat())

                if (configuredStrokeWidthPx > 0.05f) {
                    val outlineRgb = DanmakuKinematics.selectContrastOutlineRgb(normalizedFillRgb)
                    strokePaint.color = OPAQUE_ALPHA_MASK or outlineRgb
                    strokePaint.alpha = 255
                    scratchCanvas.drawText(text, 0, drawEnd, drawX, baselineY, strokePaint)
                }

                fillPaint.color = OPAQUE_ALPHA_MASK or normalizedFillRgb
                fillPaint.alpha = 255
                scratchCanvas.drawText(text, 0, drawEnd, drawX, baselineY, fillPaint)
            }
        } finally {
            scratchCanvas.setBitmap(null)
        }

        bitmap.prepareToDraw()
        DanmakuLaneAllocator.MeasuredGlyph(
            widthPx = bitmapWidth.toFloat(),
            heightPx = bitmapHeight.toFloat(),
            payload = bitmap.asImageBitmap()
        )
    }

    companion object {
        const val MAX_SCAN_CODE_UNITS: Int = 120
        const val MAX_TEXTURE_WIDTH_PX: Int = 2048
        const val MAX_TEXTURE_HEIGHT_PX: Int = 256
        const val BYTES_PER_PIXEL_ARGB_8888: Int = 4

        private const val SHARED_PAINT_FLAGS: Int = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG
        private const val OPAQUE_ALPHA_MASK: Int = 0xFF shl 24
        private const val METRIC_CHANGE_EPSILON: Float = 1e-3f
        private const val DEFAULT_FONT_SIZE_PX: Float = 32f
        private const val DEFAULT_STROKE_WIDTH_PX: Float = 3f

        fun computePaddingPx(strokeWidthPx: Float): Int =
            ceil(strokeWidthPx.coerceAtLeast(0f)).toInt() + 2

        /**
         * Caps [text] to at most [maxCodeUnits] UTF-16 code units, stepping back 1 code unit
         * whenever `text[limit - 1]` is a UTF-16 high surrogate so Emoji surrogate pairs are
         * never split into broken `\uFFFD` replacement glyphs.
         */
        fun clampSurrogateSafeEnd(
            text: CharSequence,
            maxCodeUnits: Int = MAX_SCAN_CODE_UNITS
        ): Int {
            if (text.isEmpty() || maxCodeUnits <= 0) return 0
            var limit = min(text.length, maxCodeUnits)
            if (limit > 0 && Character.isHighSurrogate(text[limit - 1])) {
                limit -= 1
            }
            return limit
        }

        fun clampTextureWidthPx(rawAdvancePx: Float, padPx: Int): Int =
            (ceil(rawAdvancePx.coerceAtLeast(0f)).toInt() + padPx * 2)
                .coerceIn(1, MAX_TEXTURE_WIDTH_PX)

        fun clampTextureHeightPx(rawTextHeightPx: Int, padPx: Int): Int =
            (rawTextHeightPx.coerceAtLeast(1) + padPx * 2)
                .coerceIn(1, MAX_TEXTURE_HEIGHT_PX)

        fun computeArgb8888Bytes(widthPx: Int, heightPx: Int): Int =
            widthPx.coerceAtLeast(1) * heightPx.coerceAtLeast(1) * BYTES_PER_PIXEL_ARGB_8888
    }
}
