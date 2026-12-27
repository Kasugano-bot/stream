package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure-Kotlin mathematical kinematics, `areaFraction` track layout, luminance contrast outline
 * calculation, and collision-free lane allocator for PureStream's 120Hz Danmaku Engine.
 */
object DanmakuKinematics {
    const val BASE_WIDTH_DP: Float = 360f
    const val BASE_SCROLL_DURATION_SEC: Float = 6.8f
    const val FIXED_BULLET_DURATION_SEC: Float = 4.0f
    const val DEFAULT_SPAWN_GAP_PX: Float = 20f
    const val QUEUE_STALE_TIMEOUT_MS: Long = 1_600L
    const val MAX_PENDING_QUEUE: Int = 140
    private const val DARK_LUMA_THRESHOLD: Float = 0.22f

    data class LaneMetrics(
        val laneHeightPx: Float,
        val laneCount: Int,
        val maxViewportClipHeightPx: Float
    )

    data class ScrollBulletSnapshot(
        val x: Float,
        val width: Float,
        val speedPxPerSec: Float
    )

    /**
     * Computes strictly bounded track lanes within the top [areaFraction] (`0.1f..1.0f`) of the viewport.
     */
    fun computeLaneMetrics(
        viewportHeightPx: Float,
        fontSizePx: Float,
        areaFraction: Float
    ): LaneMetrics {
        val safeHeight = viewportHeightPx.coerceAtLeast(0f)
        val safeFontPx = fontSizePx.coerceAtLeast(8f)
        val clampedArea = areaFraction.coerceIn(0.1f, 1.0f)

        val availableHeightPx = safeHeight * clampedArea
        val laneHeightPx = ceil(safeFontPx * 1.42f)
        val laneCount = if (availableHeightPx > 0f) {
            max(1, floor(availableHeightPx / laneHeightPx).toInt())
        } else {
            1
        }
        val clipHeight = if (availableHeightPx >= laneHeightPx) {
            availableHeightPx
        } else {
            min(safeHeight, laneHeightPx)
        }
        return LaneMetrics(
            laneHeightPx = laneHeightPx,
            laneCount = laneCount,
            maxViewportClipHeightPx = clipHeight
        )
    }

    /**
     * Computes effective scroll duration with `(widthDp / 360f).pow(0.45f)` landscape width
     * compensation so fullscreen wide viewports keep natural angular velocity instead of doubling speed.
     */
    fun computeScrollDurationSec(
        widthDp: Float,
        speedFactor: Float
    ): Float {
        val clampedSpeed = speedFactor.coerceIn(0.25f, 3.0f)
        val baseDuration = BASE_SCROLL_DURATION_SEC / clampedSpeed
        val widthScale = if (widthDp > BASE_WIDTH_DP) {
            (widthDp / BASE_WIDTH_DP).pow(0.45f).coerceAtMost(1.85f)
        } else {
            1.0f
        }
        return baseDuration * widthScale
    }

    fun computeScrollSpeedPxPerSec(
        viewportWidthPx: Float,
        bulletWidthPx: Float,
        widthDp: Float,
        speedFactor: Float
    ): Float {
        val durationSec = computeScrollDurationSec(widthDp, speedFactor)
        return (viewportWidthPx.coerceAtLeast(1f) + bulletWidthPx.coerceAtLeast(1f)) / durationSec
    }

    /**
     * Zero-allocation primitive collision-free check guaranteeing a newly spawned bullet at
     * `x = viewportWidthPx` neither overlaps the previous bullet right now nor catches up before
     * the previous bullet exits `x = 0`.
     */
    fun canFitScrollLane(
        hasLastBullet: Boolean,
        lastX: Float,
        lastWidth: Float,
        lastSpeedPxPerSec: Float,
        viewportWidthPx: Float,
        newSpeedPxPerSec: Float,
        gapPx: Float = DEFAULT_SPAWN_GAP_PX
    ): Boolean {
        if (!hasLastBullet) return true
        val lastRight = lastX + lastWidth
        if (lastRight + gapPx > viewportWidthPx) return false
        if (newSpeedPxPerSec <= lastSpeedPxPerSec || lastSpeedPxPerSec <= 0f) {
            return true
        }

        val timeToExitSec = (lastRight.coerceAtLeast(0f)) / lastSpeedPxPerSec
        val newLeftAtExit = viewportWidthPx - newSpeedPxPerSec * timeToExitSec
        return newLeftAtExit >= gapPx
    }

    fun canFitScrollLane(
        lastBullet: ScrollBulletSnapshot?,
        viewportWidthPx: Float,
        newSpeedPxPerSec: Float,
        gapPx: Float = DEFAULT_SPAWN_GAP_PX
    ): Boolean {
        if (lastBullet == null) return true
        return canFitScrollLane(
            hasLastBullet = true,
            lastX = lastBullet.x,
            lastWidth = lastBullet.width,
            lastSpeedPxPerSec = lastBullet.speedPxPerSec,
            viewportWidthPx = viewportWidthPx,
            newSpeedPxPerSec = newSpeedPxPerSec,
            gapPx = gapPx
        )
    }

    /**
     * Selects a luminance-aware contrast outline RGB (`0x000000` black for bright/medium fills,
     * `0xFFFFFF` white for very dark fills) so bullets remain legible over any video background.
     */
    fun selectContrastOutlineRgb(fillColorRgb: Int): Int {
        val rgb = fillColorRgb and 0xFFFFFF
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
        return if (luma < DARK_LUMA_THRESHOLD) 0xFFFFFF else 0x000000
    }

    fun normalizeBulletMode(type: DanmakuType): DanmakuType? = when (type) {
        DanmakuType.SCROLL -> DanmakuType.SCROLL
        DanmakuType.TOP -> DanmakuType.TOP
        DanmakuType.BOTTOM -> DanmakuType.BOTTOM
        DanmakuType.SUPER_CHAT -> DanmakuType.TOP
        DanmakuType.SYSTEM -> null
    }

    fun isModeVisible(mode: DanmakuType, config: DanmakuConfig): Boolean = when (mode) {
        DanmakuType.SCROLL -> config.showScroll
        DanmakuType.TOP -> config.showTop
        DanmakuType.BOTTOM -> config.showBottom
        DanmakuType.SUPER_CHAT -> config.showTop || config.showScroll
        DanmakuType.SYSTEM -> false
    }
}

/**
 * Stateful, zero-allocation pooled pure-Kotlin 120Hz danmaku lane & timeline engine parameterized
 * over [TPayload] (e.g., pre-baked `ImageBitmap` sprites in production or mock dimensions in JUnit tests).
 */
class DanmakuLaneAllocator<TPayload>(
    private val measureWidth: ((String) -> Float)? = null
) {

    data class MeasuredGlyph<TPayload>(
        val widthPx: Float,
        val heightPx: Float,
        val payload: TPayload
    )

    class ActiveBullet<TPayload>(
        id: Long,
        text: String,
        mode: DanmakuType,
        fillColorRgb: Int,
        lane: Int,
        x: Float,
        y: Float,
        widthPx: Float,
        heightPx: Float,
        speedPxPerSec: Float,
        elapsedSec: Float,
        payload: TPayload
    ) {
        var id: Long = id
            internal set
        var text: String = text
            internal set
        var mode: DanmakuType = mode
            internal set
        var fillColorRgb: Int = fillColorRgb
            internal set
        var lane: Int = lane
        var x: Float = x
        var y: Float = y
        var widthPx: Float = widthPx
        var heightPx: Float = heightPx
        var speedPxPerSec: Float = speedPxPerSec
        var elapsedSec: Float = elapsedSec

        internal var _payload: TPayload? = payload

        @Suppress("UNCHECKED_CAST")
        var payload: TPayload
            get() = _payload as TPayload
            set(value) {
                _payload = value
            }

        internal fun populate(
            id: Long,
            text: String,
            mode: DanmakuType,
            fillColorRgb: Int,
            lane: Int,
            x: Float,
            y: Float,
            widthPx: Float,
            heightPx: Float,
            speedPxPerSec: Float,
            elapsedSec: Float,
            payload: TPayload
        ) {
            this.id = id
            this.text = text
            this.mode = mode
            this.fillColorRgb = fillColorRgb
            this.lane = lane
            this.x = x
            this.y = y
            this.widthPx = widthPx
            this.heightPx = heightPx
            this.speedPxPerSec = speedPxPerSec
            this.elapsedSec = elapsedSec
            this._payload = payload
        }

        internal fun resetForPool() {
            id = 0L
            text = ""
            mode = DanmakuType.SCROLL
            fillColorRgb = 0
            lane = -1
            x = 0f
            y = 0f
            widthPx = 0f
            heightPx = 0f
            speedPxPerSec = 0f
            elapsedSec = 0f
            _payload = null
        }
    }

    private class QueuedBullet(
        var id: Long,
        var mode: DanmakuType,
        var fillColorRgb: Int,
        var displayText: String,
        var enqueuedAtMs: Long
    ) {
        // Queued text never holds a bitmap. Cache only the measured pixel width.
        var measuredWidth = 0f

        fun populate(
            id: Long,
            mode: DanmakuType,
            fillColorRgb: Int,
            displayText: String,
            enqueuedAtMs: Long
        ) {
            this.id = id
            this.mode = mode
            this.fillColorRgb = fillColorRgb
            this.displayText = displayText
            this.enqueuedAtMs = enqueuedAtMs
        }

        fun resetForPool() {
            id = 0L
            mode = DanmakuType.SCROLL
            fillColorRgb = 0
            displayText = ""
            enqueuedAtMs = 0L
            measuredWidth = 0f
        }
    }

    private val _activeBullets = ArrayList<ActiveBullet<TPayload>>(128)
    val activeBullets: List<ActiveBullet<TPayload>>
        get() = _activeBullets

    private val bulletPool = ArrayList<ActiveBullet<TPayload>>(MAX_BULLET_POOL_SIZE)
    private val queuedBulletPool = ArrayList<QueuedBullet>(DanmakuKinematics.MAX_PENDING_QUEUE)
    private val waitingQueue = ArrayDeque<QueuedBullet>(DanmakuKinematics.MAX_PENDING_QUEUE)

    // Pre-allocated burst flood coalescing ring buffer (0 allocations per enqueue)
    private val recentEnqueueTexts = arrayOfNulls<String>(RECENT_ENQUEUE_HISTORY_SIZE)
    private val recentEnqueueTimesMs = LongArray(RECENT_ENQUEUE_HISTORY_SIZE)
    private var recentEnqueueHead: Int = 0
    private var recentEnqueueCount: Int = 0

    // Pre-allocated reusable primitive lane occupancy arrays (0 allocations per 120Hz frame)
    private var laneArrayCapacity: Int = INITIAL_LANE_ARRAY_CAPACITY
    private var laneHasScroll: BooleanArray = BooleanArray(laneArrayCapacity)
    private var laneRightmostX: FloatArray = FloatArray(laneArrayCapacity)
    private var laneRightmostWidth: FloatArray = FloatArray(laneArrayCapacity)
    private var laneRightmostSpeed: FloatArray = FloatArray(laneArrayCapacity)
    private var laneHasFixed = BooleanArray(laneArrayCapacity)

    private var viewportWidthPx: Float = 0f
    private var viewportHeightPx: Float = 0f
    private var widthDp: Float = DanmakuKinematics.BASE_WIDTH_DP
    private var fontSizePx: Float = 32f
    private var strokeWidthPx: Float = DanmakuConfig().strokeWidthDp.coerceAtLeast(0f)
    private var currentConfig: DanmakuConfig = DanmakuConfig()
    private var activeScrollingCount: Int = 0

    var currentLaneMetrics: DanmakuKinematics.LaneMetrics =
        DanmakuKinematics.computeLaneMetrics(0f, 32f, 0.5f)
        private set

    val hasWork: Boolean
        get() = _activeBullets.isNotEmpty() || waitingQueue.isNotEmpty()

    val hasScrollingBullets: Boolean
        get() = activeScrollingCount > 0

    val queuedCount: Int
        get() = waitingQueue.size

    /**
     * Once a frame cannot place more bullets, a fixed lane cannot change again
     * before its first expiry. New input and configuration changes wake us early.
     */
    internal fun stationaryWaitMs(nowMs: Long): Long {
        if (hasScrollingBullets || !hasWork) return 0
        var nextMs = (DanmakuKinematics.FIXED_BULLET_DURATION_SEC * 1000f).toLong()
        for (i in _activeBullets.indices) {
            val remaining = DanmakuKinematics.FIXED_BULLET_DURATION_SEC - _activeBullets[i].elapsedSec
            nextMs = minOf(nextMs, ceil(remaining * 1_000f).toLong())
        }
        waitingQueue.firstOrNull()?.let { head ->
            nextMs = minOf(nextMs, head.enqueuedAtMs + DanmakuKinematics.QUEUE_STALE_TIMEOUT_MS + 1L - nowMs)
        }
        return nextMs.coerceAtLeast(1L)
    }

    internal val pooledBulletCount: Int
        get() = bulletPool.size

    fun clear() {
        for (i in 0 until _activeBullets.size) {
            recycleBullet(_activeBullets[i])
        }
        _activeBullets.clear()
        activeScrollingCount = 0

        while (waitingQueue.isNotEmpty()) {
            recycleQueuedBullet(waitingQueue.removeFirst())
        }

        recentEnqueueTexts.fill(null)
        recentEnqueueHead = 0
        recentEnqueueCount = 0
    }

    fun enqueue(message: DanmakuMessage, nowMs: Long = System.nanoTime() / 1_000_000L) {
        if (!currentConfig.enabled) return
        val mode = DanmakuKinematics.normalizeBulletMode(message.type) ?: return
        if (!DanmakuKinematics.isModeVisible(mode, currentConfig)) return
        val displayText = formatDisplayContent(message)
        if (displayText.isEmpty()) return

        // Barrage flood coalescing: when queue backlog >= 16, drop duplicate non-SuperChat spam
        // if >= 2 identical displayText items were already enqueued within the last 450 ms.
        if (waitingQueue.size >= BURST_COALESCE_QUEUE_THRESHOLD &&
            message.type != DanmakuType.SUPER_CHAT
        ) {
            var recentIdenticalCount = 0
            for (i in 0 until recentEnqueueCount) {
                val idx = (recentEnqueueHead - 1 - i + RECENT_ENQUEUE_HISTORY_SIZE) %
                    RECENT_ENQUEUE_HISTORY_SIZE
                val deltaMs = nowMs - recentEnqueueTimesMs[idx]
                if (deltaMs in 0L..BURST_COALESCE_WINDOW_MS &&
                    recentEnqueueTexts[idx] == displayText
                ) {
                    recentIdenticalCount++
                    if (recentIdenticalCount >= BURST_COALESCE_MAX_DUPLICATES) {
                        return
                    }
                }
            }
        }

        recordRecentEnqueue(displayText, nowMs)

        if (waitingQueue.size >= DanmakuKinematics.MAX_PENDING_QUEUE) {
            recycleQueuedBullet(waitingQueue.removeFirst())
        }

        val fillRgb = resolveFillColorRgb(message.type, message.colorRgb)
        waitingQueue.addLast(
            obtainQueuedBullet(
                id = message.id,
                mode = mode,
                fillColorRgb = fillRgb,
                displayText = displayText,
                enqueuedAtMs = nowMs
            )
        )
    }

    /**
     * Backwards-compatible `(String) -> MeasuredGlyph<TPayload>` overload of [updateEnvironment].
     */
    fun updateEnvironment(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        widthDp: Float,
        fontSizePx: Float,
        config: DanmakuConfig,
        remeasureActive: ((String) -> MeasuredGlyph<TPayload>)? = null,
        strokeWidthPx: Float = config.strokeWidthDp.coerceAtLeast(0f)
    ) {
        updateEnvironmentInternal(
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            widthDp = widthDp,
            fontSizePx = fontSizePx,
            strokeWidthPx = strokeWidthPx,
            config = config,
            remeasureWithColor = null,
            remeasureTextOnly = remeasureActive
        )
    }

    /**
     * Color-aware `(text: String, fillColorRgb: Int) -> MeasuredGlyph<TPayload>` overload of
     * [updateEnvironment] for pre-baked sprite caches.
     */
    fun updateEnvironment(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        widthDp: Float,
        fontSizePx: Float,
        config: DanmakuConfig,
        strokeWidthPx: Float = config.strokeWidthDp.coerceAtLeast(0f),
        remeasureActive: (text: String, fillColorRgb: Int) -> MeasuredGlyph<TPayload>
    ) {
        updateEnvironmentInternal(
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            widthDp = widthDp,
            fontSizePx = fontSizePx,
            strokeWidthPx = strokeWidthPx,
            config = config,
            remeasureWithColor = remeasureActive,
            remeasureTextOnly = null
        )
    }

    private fun updateEnvironmentInternal(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        widthDp: Float,
        fontSizePx: Float,
        strokeWidthPx: Float,
        config: DanmakuConfig,
        remeasureWithColor: ((String, Int) -> MeasuredGlyph<TPayload>)?,
        remeasureTextOnly: ((String) -> MeasuredGlyph<TPayload>)?
    ) {
        val prevWidth = this.viewportWidthPx
        val prevFontPx = this.fontSizePx
        val prevStrokePx = this.strokeWidthPx

        val safeFontPx = fontSizePx.coerceAtLeast(8f)
        val safeStrokePx = strokeWidthPx.coerceAtLeast(0f)

        val fontChanged = abs(prevFontPx - safeFontPx) > FONT_CHANGE_EPSILON
        val strokeChanged = abs(prevStrokePx - safeStrokePx) > STROKE_CHANGE_EPSILON
        val glyphStyleChanged = fontChanged || strokeChanged
        val widthChanged = prevWidth > 0f && viewportWidthPx > 0f &&
            abs(prevWidth - viewportWidthPx) > 1f

        this.viewportWidthPx = viewportWidthPx
        this.viewportHeightPx = viewportHeightPx
        this.widthDp = widthDp.coerceAtLeast(120f)
        this.fontSizePx = safeFontPx
        this.strokeWidthPx = safeStrokePx
        val invalidateWidths = prevFontPx != safeFontPx || prevStrokePx != safeStrokePx
        if (config.enabled && (currentConfig != config || invalidateWidths)) {
            repeat(waitingQueue.size) {
                val queued = waitingQueue.removeFirst()
                if (invalidateWidths) queued.measuredWidth = 0f
                if (DanmakuKinematics.isModeVisible(queued.mode, config)) waitingQueue.addLast(queued)
                else recycleQueuedBullet(queued)
            }
        }
        this.currentConfig = config

        if (!config.enabled) {
            clear()
            return
        }

        val metrics = DanmakuKinematics.computeLaneMetrics(
            viewportHeightPx = viewportHeightPx,
            fontSizePx = safeFontPx,
            areaFraction = config.areaFraction
        )
        currentLaneMetrics = metrics
        ensureLaneCapacity(metrics.laneCount)

        // Indexed O(N) in-place compaction & live remeasurement (0 Iterator allocations)
        var writeIdx = 0
        val activeSize = _activeBullets.size
        for (readIdx in 0 until activeSize) {
            val bullet = _activeBullets[readIdx]
            if (!DanmakuKinematics.isModeVisible(bullet.mode, config) ||
                bullet.lane >= metrics.laneCount
            ) {
                recycleBullet(bullet)
                continue
            }

            if (glyphStyleChanged) {
                val measured = when {
                    remeasureWithColor != null -> remeasureWithColor(bullet.text, bullet.fillColorRgb)
                    remeasureTextOnly != null -> remeasureTextOnly(bullet.text)
                    else -> null
                }
                if (measured != null) {
                    bullet.widthPx = measured.widthPx
                    bullet.heightPx = measured.heightPx
                    bullet.payload = measured.payload
                }
            }

            bullet.y = bullet.lane * metrics.laneHeightPx +
                max(0f, (metrics.laneHeightPx - bullet.heightPx) * 0.5f)

            if (bullet.mode == DanmakuType.SCROLL) {
                if (widthChanged && prevWidth > 0f) {
                    val oldTotal = prevWidth + bullet.widthPx
                    val progress = ((prevWidth - bullet.x) / oldTotal).coerceIn(0f, 1f)
                    val newTotal = viewportWidthPx + bullet.widthPx
                    bullet.x = viewportWidthPx - progress * newTotal
                }
                bullet.speedPxPerSec = DanmakuKinematics.computeScrollSpeedPxPerSec(
                    viewportWidthPx = viewportWidthPx,
                    bulletWidthPx = bullet.widthPx,
                    widthDp = this.widthDp,
                    speedFactor = config.speedFactor
                )
            } else {
                bullet.x = (viewportWidthPx - bullet.widthPx) * 0.5f
            }

            if (writeIdx != readIdx) {
                _activeBullets[writeIdx] = bullet
            }
            writeIdx++
        }
        for (i in activeSize - 1 downTo writeIdx) {
            _activeBullets.removeAt(i)
        }

        // Trim oldest bullets in a single O(N) pass if maxOnScreen decreased
        val cap = config.maxOnScreen.coerceAtLeast(1)
        if (_activeBullets.size > cap) {
            val dropCount = _activeBullets.size - cap
            for (i in 0 until dropCount) {
                recycleBullet(_activeBullets[i])
            }
            for (i in 0 until cap) {
                _activeBullets[i] = _activeBullets[i + dropCount]
            }
            for (i in _activeBullets.size - 1 downTo cap) {
                _activeBullets.removeAt(i)
            }
        }

        var scrolling = 0
        for (i in 0 until _activeBullets.size) {
            if (_activeBullets[i].mode == DanmakuType.SCROLL) {
                scrolling++
            }
        }
        activeScrollingCount = scrolling
    }

    /**
     * Backwards-compatible `(String) -> MeasuredGlyph<TPayload>` overload of [stepFrame].
     *
     * @return `true` if visual positions, expirations, or newly spawned bullets changed on this step.
     */
    fun stepFrame(
        dtSec: Float,
        nowMs: Long,
        maxSpawnsPerFrame: Int = Int.MAX_VALUE,
        measurer: (String) -> MeasuredGlyph<TPayload>
    ): Boolean {
        return stepFrameInternal(
            dtSec = dtSec,
            nowMs = nowMs,
            maxSpawnsPerFrame = maxSpawnsPerFrame,
            measurerWithColor = null,
            measurerTextOnly = measurer
        )
    }

    /**
     * Color-aware `(text: String, fillColorRgb: Int) -> MeasuredGlyph<TPayload>` overload of [stepFrame].
     *
     * @return `true` if visual positions, expirations, or newly spawned bullets changed on this step.
     */
    fun stepFrame(
        dtSec: Float,
        nowMs: Long,
        maxSpawnsPerFrame: Int = Int.MAX_VALUE,
        measurer: (text: String, fillColorRgb: Int) -> MeasuredGlyph<TPayload>
    ): Boolean {
        return stepFrameInternal(
            dtSec = dtSec,
            nowMs = nowMs,
            maxSpawnsPerFrame = maxSpawnsPerFrame,
            measurerWithColor = measurer,
            measurerTextOnly = null
        )
    }

    internal fun finishStationaryWait(dtSec: Float, nowMs: Long): Boolean =
        !hasScrollingBullets && hasWork && stepFrameInternal(dtSec, nowMs, 0, null, null)

    private fun stepFrameInternal(
        dtSec: Float,
        nowMs: Long,
        maxSpawnsPerFrame: Int,
        measurerWithColor: ((String, Int) -> MeasuredGlyph<TPayload>)?,
        measurerTextOnly: ((String) -> MeasuredGlyph<TPayload>)?
    ): Boolean {
        if (!currentConfig.enabled || viewportWidthPx <= 0f || viewportHeightPx <= 0f) {
            return false
        }

        var visualChanged = false
        val clampedDt = dtSec.coerceIn(0f, 0.1f)
        if (clampedDt > 0f && _activeBullets.isNotEmpty()) {
            var writeIdx = 0
            var scrollingCount = 0
            val activeSize = _activeBullets.size
            for (readIdx in 0 until activeSize) {
                val b = _activeBullets[readIdx]
                var keep = true
                if (b.mode == DanmakuType.SCROLL) {
                    b.x -= b.speedPxPerSec * clampedDt
                    if (b.x + b.widthPx < -4f) {
                        keep = false
                    } else {
                        visualChanged = true
                    }
                    if (keep) scrollingCount++
                } else {
                    // Fixed comments can sleep for seconds. Clamp only moving
                    // pictures, which would otherwise jump after a missed frame.
                    b.elapsedSec += dtSec.coerceAtLeast(0f)
                    if (b.elapsedSec >= DanmakuKinematics.FIXED_BULLET_DURATION_SEC) {
                        keep = false
                    }
                }
                if (keep) {
                    if (writeIdx != readIdx) {
                        _activeBullets[writeIdx] = b
                    }
                    writeIdx++
                } else {
                    visualChanged = true
                    recycleBullet(b)
                }
            }
            for (i in activeSize - 1 downTo writeIdx) {
                _activeBullets.removeAt(i)
            }
            activeScrollingCount = scrollingCount
        }

        val spawnedCount = spawnWaitingBullets(
            nowMs = nowMs,
            maxSpawnsPerFrame = maxSpawnsPerFrame,
            measurerWithColor = measurerWithColor,
            measurerTextOnly = measurerTextOnly
        )
        if (spawnedCount > 0) {
            visualChanged = true
        }
        return visualChanged
    }

    private fun spawnWaitingBullets(
        nowMs: Long,
        maxSpawnsPerFrame: Int,
        measurerWithColor: ((String, Int) -> MeasuredGlyph<TPayload>)?,
        measurerTextOnly: ((String) -> MeasuredGlyph<TPayload>)?
    ): Int {
        if (waitingQueue.isEmpty()) return 0
        // Surviving entries stay in arrival order. Discard the stale prefix
        // once, without rotating a full queue on every display frame.
        while (waitingQueue.isNotEmpty() &&
            nowMs - waitingQueue.first().enqueuedAtMs > DanmakuKinematics.QUEUE_STALE_TIMEOUT_MS
        ) {
            recycleQueuedBullet(waitingQueue.removeFirst())
        }
        val safeMaxSpawns = maxSpawnsPerFrame.coerceAtLeast(0)
        val maxOnScreen = currentConfig.maxOnScreen.coerceAtLeast(1)
        if (waitingQueue.isEmpty() || safeMaxSpawns == 0 || _activeBullets.size >= maxOnScreen) return 0

        val metrics = currentLaneMetrics
        val laneCount = metrics.laneCount.coerceAtLeast(1)
        ensureLaneCapacity(laneCount)

        for (lane in 0 until laneCount) {
            laneHasScroll[lane] = false
            laneHasFixed[lane] = false
        }

        for (i in 0 until _activeBullets.size) {
            val b = _activeBullets[i]
            val lane = b.lane
            if (lane !in 0 until laneCount) continue
            when (b.mode) {
                DanmakuType.SCROLL -> {
                    val rightEdge = b.x + b.widthPx
                    if (!laneHasScroll[lane] ||
                        rightEdge > laneRightmostX[lane] + laneRightmostWidth[lane]
                    ) {
                        laneHasScroll[lane] = true
                        laneRightmostX[lane] = b.x
                        laneRightmostWidth[lane] = b.widthPx
                        laneRightmostSpeed[lane] = b.speedPxPerSec
                    }
                }

                DanmakuType.TOP, DanmakuType.BOTTOM -> laneHasFixed[lane] = true
                else -> Unit
            }
        }

        var openScrollEdgeLanes = 0
        var emptyLanes = 0
        for (lane in 0 until laneCount) {
            if (laneHasFixed[lane]) continue
            if (!laneHasScroll[lane]) emptyLanes++
            if (!laneHasScroll[lane] ||
                laneRightmostX[lane] + laneRightmostWidth[lane] +
                DanmakuKinematics.DEFAULT_SPAWN_GAP_PX <= viewportWidthPx
            ) {
                openScrollEdgeLanes++
            }
        }

        // Any empty fixed lane would also have counted as an open scroll entrance.
        if (openScrollEdgeLanes == 0) return 0

        val maxTopLane = min(max(0, laneCount / 2), laneCount - 1)
        var openTopLanes = 0
        for (lane in 0..maxTopLane) {
            if (!laneHasFixed[lane] && !laneHasScroll[lane]) {
                openTopLanes++
            }
        }

        val minBottomLane = if (laneCount > 2) (laneCount / 2) + 1 else 0
        var openBottomLanes = 0
        for (lane in (laneCount - 1) downTo minBottomLane) {
            if (!laneHasFixed[lane] && !laneHasScroll[lane]) {
                openBottomLanes++
            }
        }

        val duration = DanmakuKinematics.computeScrollDurationSec(widthDp, currentConfig.speedFactor)
        var remainingProbes = MAX_NEW_WIDTH_PROBES_PER_FRAME
        var spawnedThisFrame = 0
        val initialQueueSize = waitingQueue.size
        for (qIdx in 0 until initialQueueSize) {
            val item = waitingQueue.removeFirst()
            if (nowMs - item.enqueuedAtMs > DanmakuKinematics.QUEUE_STALE_TIMEOUT_MS) {
                recycleQueuedBullet(item)
                continue
            }
            val mode = item.mode
            if (!DanmakuKinematics.isModeVisible(mode, currentConfig)) {
                recycleQueuedBullet(item)
                continue
            }

            // Fast O(1) skip without calling measurer or findLane when frame spawn budget,
            // screen bullet cap, or mode-specific entrance lanes are completely full!
            if (spawnedThisFrame >= safeMaxSpawns ||
                _activeBullets.size >= maxOnScreen ||
                (mode == DanmakuType.SCROLL && openScrollEdgeLanes <= 0) ||
                (mode == DanmakuType.TOP && openTopLanes <= 0) ||
                (mode == DanmakuType.BOTTOM && openBottomLanes <= 0)
            ) {
                waitingQueue.addLast(item)
                continue
            }

            val displayText = item.displayText
            if (displayText.isEmpty()) {
                recycleQueuedBullet(item)
                continue
            }

            // An open entrance can still lead to a collision before the previous
            // comment leaves. Test widths before allocating and drawing sprites.
            if (mode == DanmakuType.SCROLL && emptyLanes == 0 && measureWidth != null) {
                if (item.measuredWidth <= 0f) {
                    if (remainingProbes == 0) {
                        waitingQueue.addLast(item)
                        continue
                    }
                    remainingProbes--
                    item.measuredWidth = measureWidth(displayText).coerceAtLeast(1f)
                }
                val projectedSpeed = (viewportWidthPx.coerceAtLeast(1f) + item.measuredWidth) / duration
                if (findLane(mode, laneCount, maxTopLane, minBottomLane, projectedSpeed) < 0) {
                    waitingQueue.addLast(item)
                    continue
                }
            }
            val fillRgb = item.fillColorRgb
            val measured = if (measurerWithColor != null) {
                measurerWithColor(displayText, fillRgb)
            } else {
                measurerTextOnly!!(displayText)
            }

            val speed = if (mode == DanmakuType.SCROLL) {
                (viewportWidthPx.coerceAtLeast(1f) + measured.widthPx.coerceAtLeast(1f)) / duration
            } else {
                0f
            }

            val lane = findLane(
                mode = mode,
                laneCount = laneCount,
                maxTopLane = maxTopLane,
                minBottomLane = minBottomLane,
                newSpeed = speed
            )
            if (lane < 0) {
                waitingQueue.addLast(item)
                continue
            }

            val startX = if (mode == DanmakuType.SCROLL) {
                viewportWidthPx
            } else {
                (viewportWidthPx - measured.widthPx) * 0.5f
            }
            val y = lane * metrics.laneHeightPx +
                max(0f, (metrics.laneHeightPx - measured.heightPx) * 0.5f)

            val active = obtainBullet(
                id = item.id,
                text = displayText,
                mode = mode,
                fillColorRgb = fillRgb,
                lane = lane,
                x = startX,
                y = y,
                widthPx = measured.widthPx,
                heightPx = measured.heightPx,
                speedPxPerSec = speed,
                elapsedSec = 0f,
                payload = measured.payload
            )
            _activeBullets.add(active)
            recycleQueuedBullet(item)
            spawnedThisFrame++

            // Fixed comments occupy the whole lane for their lifetime. The first scrolling
            // comment also closes that lane to fixed comments, including in single-lane layouts.
            if (!laneHasScroll[lane]) {
                emptyLanes--
                if (lane <= maxTopLane) openTopLanes--
                if (lane >= minBottomLane) openBottomLanes--
            }
            openScrollEdgeLanes--
            if (mode == DanmakuType.SCROLL) {
                activeScrollingCount++
                laneHasScroll[lane] = true
                laneRightmostX[lane] = startX
                laneRightmostWidth[lane] = measured.widthPx
                laneRightmostSpeed[lane] = speed
            } else {
                laneHasFixed[lane] = true
            }
        }

        return spawnedThisFrame
    }

    private fun findLane(
        mode: DanmakuType,
        laneCount: Int,
        maxTopLane: Int,
        minBottomLane: Int,
        newSpeed: Float
    ): Int {
        return when (mode) {
            DanmakuType.SCROLL -> {
                for (lane in 0 until laneCount) {
                    if (laneHasFixed[lane]) continue
                    if (DanmakuKinematics.canFitScrollLane(
                            hasLastBullet = laneHasScroll[lane],
                            lastX = laneRightmostX[lane],
                            lastWidth = laneRightmostWidth[lane],
                            lastSpeedPxPerSec = laneRightmostSpeed[lane],
                            viewportWidthPx = viewportWidthPx,
                            newSpeedPxPerSec = newSpeed
                        )
                    ) {
                        return lane
                    }
                }
                -1
            }

            DanmakuType.TOP -> {
                for (lane in 0..maxTopLane) {
                    if (!laneHasFixed[lane] && !laneHasScroll[lane]) return lane
                }
                -1
            }

            DanmakuType.BOTTOM -> {
                for (lane in (laneCount - 1) downTo minBottomLane) {
                    if (!laneHasFixed[lane] && !laneHasScroll[lane]) return lane
                }
                -1
            }

            else -> -1
        }
    }

    private fun ensureLaneCapacity(laneCount: Int) {
        if (laneCount <= laneArrayCapacity) return
        var newCap = laneArrayCapacity
        while (newCap < laneCount) {
            newCap *= 2
        }
        laneArrayCapacity = newCap
        laneHasScroll = BooleanArray(newCap)
        laneRightmostX = FloatArray(newCap)
        laneRightmostWidth = FloatArray(newCap)
        laneRightmostSpeed = FloatArray(newCap)
        laneHasFixed = BooleanArray(newCap)
    }

    private fun recordRecentEnqueue(displayText: String, nowMs: Long) {
        recentEnqueueTexts[recentEnqueueHead] = displayText
        recentEnqueueTimesMs[recentEnqueueHead] = nowMs
        recentEnqueueHead = (recentEnqueueHead + 1) % RECENT_ENQUEUE_HISTORY_SIZE
        if (recentEnqueueCount < RECENT_ENQUEUE_HISTORY_SIZE) {
            recentEnqueueCount++
        }
    }

    private fun obtainBullet(
        id: Long,
        text: String,
        mode: DanmakuType,
        fillColorRgb: Int,
        lane: Int,
        x: Float,
        y: Float,
        widthPx: Float,
        heightPx: Float,
        speedPxPerSec: Float,
        elapsedSec: Float,
        payload: TPayload
    ): ActiveBullet<TPayload> {
        val poolSize = bulletPool.size
        if (poolSize > 0) {
            val recycled = bulletPool.removeAt(poolSize - 1)
            recycled.populate(
                id = id,
                text = text,
                mode = mode,
                fillColorRgb = fillColorRgb,
                lane = lane,
                x = x,
                y = y,
                widthPx = widthPx,
                heightPx = heightPx,
                speedPxPerSec = speedPxPerSec,
                elapsedSec = elapsedSec,
                payload = payload
            )
            return recycled
        }
        return ActiveBullet(
            id = id,
            text = text,
            mode = mode,
            fillColorRgb = fillColorRgb,
            lane = lane,
            x = x,
            y = y,
            widthPx = widthPx,
            heightPx = heightPx,
            speedPxPerSec = speedPxPerSec,
            elapsedSec = elapsedSec,
            payload = payload
        )
    }

    private fun recycleBullet(bullet: ActiveBullet<TPayload>) {
        bullet.resetForPool()
        if (bulletPool.size < MAX_BULLET_POOL_SIZE) {
            bulletPool.add(bullet)
        }
    }

    private fun obtainQueuedBullet(
        id: Long,
        mode: DanmakuType,
        fillColorRgb: Int,
        displayText: String,
        enqueuedAtMs: Long
    ): QueuedBullet {
        val poolSize = queuedBulletPool.size
        if (poolSize > 0) {
            val recycled = queuedBulletPool.removeAt(poolSize - 1)
            recycled.populate(
                id = id,
                mode = mode,
                fillColorRgb = fillColorRgb,
                displayText = displayText,
                enqueuedAtMs = enqueuedAtMs
            )
            return recycled
        }
        return QueuedBullet(
            id = id,
            mode = mode,
            fillColorRgb = fillColorRgb,
            displayText = displayText,
            enqueuedAtMs = enqueuedAtMs
        )
    }

    private fun recycleQueuedBullet(item: QueuedBullet) {
        item.resetForPool()
        if (queuedBulletPool.size < DanmakuKinematics.MAX_PENDING_QUEUE) {
            queuedBulletPool.add(item)
        }
    }

    companion object {
        const val MAX_BULLET_POOL_SIZE: Int = 192
        const val BURST_COALESCE_QUEUE_THRESHOLD: Int = 16
        const val BURST_COALESCE_WINDOW_MS: Long = 450L
        const val BURST_COALESCE_MAX_DUPLICATES: Int = 2

        internal const val MAX_NEW_WIDTH_PROBES_PER_FRAME = 16
        private const val RECENT_ENQUEUE_HISTORY_SIZE: Int = 256
        private const val INITIAL_LANE_ARRAY_CAPACITY: Int = 32
        private const val FONT_CHANGE_EPSILON: Float = 0.05f
        private const val STROKE_CHANGE_EPSILON: Float = 0.01f

        private fun resolveFillColorRgb(type: DanmakuType, colorRgb: Int): Int {
            return if (type == DanmakuType.SUPER_CHAT && colorRgb == 0xFFFFFF) {
                0xFFD54F
            } else {
                colorRgb and 0xFFFFFF
            }
        }

        fun formatDisplayContent(message: DanmakuMessage): String {
            val clean = message.content.replace('\n', ' ').replace('\r', ' ').trim()
            if (clean.isEmpty()) return ""
            return if (message.type == DanmakuType.SUPER_CHAT && !message.priceText.isNullOrBlank()) {
                "[${message.priceText}] ${message.userName}: $clean"
            } else {
                clean
            }
        }
    }
}
