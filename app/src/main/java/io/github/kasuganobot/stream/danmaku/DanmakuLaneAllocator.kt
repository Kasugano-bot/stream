package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.DanmakuType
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
     * Mathematical collision-free check guaranteeing a newly spawned bullet at `x = viewportWidthPx`
     * neither overlaps the previous bullet right now nor catches up before the previous bullet exits `x = 0`.
     */
    fun canFitScrollLane(
        lastBullet: ScrollBulletSnapshot?,
        viewportWidthPx: Float,
        newSpeedPxPerSec: Float,
        gapPx: Float = DEFAULT_SPAWN_GAP_PX
    ): Boolean {
        if (lastBullet == null) return true
        val lastRight = lastBullet.x + lastBullet.width
        if (lastRight + gapPx > viewportWidthPx) return false
        if (newSpeedPxPerSec <= lastBullet.speedPxPerSec || lastBullet.speedPxPerSec <= 0f) {
            return true
        }

        val timeToExitSec = (lastRight.coerceAtLeast(0f)) / lastBullet.speedPxPerSec
        val newLeftAtExit = viewportWidthPx - newSpeedPxPerSec * timeToExitSec
        return newLeftAtExit >= gapPx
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
 * Stateful, pure-Kotlin 120Hz danmaku lane & timeline engine parameterized over [TPayload]
 * (e.g., Compose `TextLayoutResult` in production or mock dimensions in JUnit tests).
 */
class DanmakuLaneAllocator<TPayload> {

    data class MeasuredGlyph<TPayload>(
        val widthPx: Float,
        val heightPx: Float,
        val payload: TPayload
    )

    class ActiveBullet<TPayload>(
        val id: Long,
        val text: String,
        val mode: DanmakuType,
        val fillColorRgb: Int,
        val outlineColorRgb: Int,
        var lane: Int,
        var x: Float,
        var y: Float,
        var widthPx: Float,
        var heightPx: Float,
        var speedPxPerSec: Float,
        var elapsedSec: Float,
        var payload: TPayload
    )

    private data class QueuedMessage(
        val message: DanmakuMessage,
        val enqueuedAtMs: Long
    )

    private val _activeBullets = ArrayList<ActiveBullet<TPayload>>(128)
    val activeBullets: List<ActiveBullet<TPayload>>
        get() = _activeBullets

    private val waitingQueue = ArrayDeque<QueuedMessage>(DanmakuKinematics.MAX_PENDING_QUEUE)

    private var viewportWidthPx: Float = 0f
    private var viewportHeightPx: Float = 0f
    private var widthDp: Float = DanmakuKinematics.BASE_WIDTH_DP
    private var fontSizePx: Float = 32f
    private var currentConfig: DanmakuConfig = DanmakuConfig()

    var currentLaneMetrics: DanmakuKinematics.LaneMetrics =
        DanmakuKinematics.computeLaneMetrics(0f, 32f, 0.5f)
        private set

    val hasWork: Boolean
        get() = _activeBullets.isNotEmpty() || waitingQueue.isNotEmpty()

    val queuedCount: Int
        get() = waitingQueue.size

    fun clear() {
        _activeBullets.clear()
        waitingQueue.clear()
    }

    fun enqueue(message: DanmakuMessage, nowMs: Long = System.currentTimeMillis()) {
        if (!currentConfig.enabled) return
        val content = formatDisplayContent(message)
        if (content.isEmpty()) return
        val mode = DanmakuKinematics.normalizeBulletMode(message.type) ?: return
        if (!DanmakuKinematics.isModeVisible(mode, currentConfig)) return

        if (waitingQueue.size >= DanmakuKinematics.MAX_PENDING_QUEUE) {
            waitingQueue.removeFirst()
        }
        waitingQueue.addLast(QueuedMessage(message = message, enqueuedAtMs = nowMs))
    }

    /**
     * Synchronizes viewport dimensions, font size, and [DanmakuConfig] in real time, immediately
     * re-clamping lanes to `areaFraction`, filtering hidden modes, updating speeds, and trimming `maxOnScreen`.
     */
    fun updateEnvironment(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        widthDp: Float,
        fontSizePx: Float,
        config: DanmakuConfig,
        remeasureActive: ((String) -> MeasuredGlyph<TPayload>)? = null
    ) {
        val prevWidth = this.viewportWidthPx
        val prevFontPx = this.fontSizePx
        val fontChanged = kotlin.math.abs(prevFontPx - fontSizePx) > 0.5f
        val widthChanged = prevWidth > 0f && viewportWidthPx > 0f &&
            kotlin.math.abs(prevWidth - viewportWidthPx) > 1f

        this.viewportWidthPx = viewportWidthPx
        this.viewportHeightPx = viewportHeightPx
        this.widthDp = widthDp.coerceAtLeast(120f)
        this.fontSizePx = fontSizePx.coerceAtLeast(8f)
        this.currentConfig = config

        if (!config.enabled) {
            clear()
            return
        }

        val metrics = DanmakuKinematics.computeLaneMetrics(
            viewportHeightPx = viewportHeightPx,
            fontSizePx = this.fontSizePx,
            areaFraction = config.areaFraction
        )
        currentLaneMetrics = metrics

        // Update or prune active bullets dynamically
        val iterator = _activeBullets.iterator()
        while (iterator.hasNext()) {
            val bullet = iterator.next()
            if (!DanmakuKinematics.isModeVisible(bullet.mode, config)) {
                iterator.remove()
                continue
            }
            if (bullet.lane >= metrics.laneCount) {
                // Strictly respect shrunk areaFraction immediately by pruning bullets outside allowed lanes
                iterator.remove()
                continue
            }
            if (fontChanged && remeasureActive != null) {
                val measured = remeasureActive(bullet.text)
                bullet.widthPx = measured.widthPx
                bullet.heightPx = measured.heightPx
                bullet.payload = measured.payload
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
        }

        val cap = config.maxOnScreen.coerceAtLeast(1)
        while (_activeBullets.size > cap) {
            _activeBullets.removeAt(0)
        }
    }

    /**
     * Advances active bullets by [dtSec] and spawns waiting bullets into collision-free lanes.
     */
    fun stepFrame(
        dtSec: Float,
        nowMs: Long,
        measurer: (String) -> MeasuredGlyph<TPayload>
    ) {
        if (!currentConfig.enabled || viewportWidthPx <= 0f || viewportHeightPx <= 0f) return

        val clampedDt = dtSec.coerceIn(0f, 0.1f)
        if (clampedDt > 0f && _activeBullets.isNotEmpty()) {
            val it = _activeBullets.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if (b.mode == DanmakuType.SCROLL) {
                    b.x -= b.speedPxPerSec * clampedDt
                    if (b.x + b.widthPx < -4f) {
                        it.remove()
                    }
                } else {
                    b.elapsedSec += clampedDt
                    if (b.elapsedSec >= DanmakuKinematics.FIXED_BULLET_DURATION_SEC) {
                        it.remove()
                    }
                }
            }
        }

        spawnWaitingBullets(nowMs, measurer)
    }

    private fun spawnWaitingBullets(
        nowMs: Long,
        measurer: (String) -> MeasuredGlyph<TPayload>
    ) {
        if (waitingQueue.isEmpty()) return
        val maxOnScreen = currentConfig.maxOnScreen.coerceAtLeast(1)
        if (_activeBullets.size >= maxOnScreen) return

        val metrics = currentLaneMetrics
        val laneCount = metrics.laneCount

        // Snapshot rightmost scrolling bullet per lane in O(active)
        val laneRightmost = arrayOfNulls<DanmakuKinematics.ScrollBulletSnapshot>(laneCount)
        val topLaneOccupied = BooleanArray(laneCount)
        val bottomLaneOccupied = BooleanArray(laneCount)

        for (b in _activeBullets) {
            if (b.lane !in 0 until laneCount) continue
            when (b.mode) {
                DanmakuType.SCROLL -> {
                    val prev = laneRightmost[b.lane]
                    if (prev == null || b.x + b.widthPx > prev.x + prev.width) {
                        laneRightmost[b.lane] = DanmakuKinematics.ScrollBulletSnapshot(
                            x = b.x,
                            width = b.widthPx,
                            speedPxPerSec = b.speedPxPerSec
                        )
                    }
                }

                DanmakuType.TOP -> topLaneOccupied[b.lane] = true
                DanmakuType.BOTTOM -> bottomLaneOccupied[b.lane] = true
                else -> Unit
            }
        }

        val deferred = ArrayList<QueuedMessage>()
        while (waitingQueue.isNotEmpty()) {
            val item = waitingQueue.removeFirst()
            if (nowMs - item.enqueuedAtMs > DanmakuKinematics.QUEUE_STALE_TIMEOUT_MS) {
                continue
            }
            val mode = DanmakuKinematics.normalizeBulletMode(item.message.type) ?: continue
            if (!DanmakuKinematics.isModeVisible(mode, currentConfig)) {
                continue
            }
            if (_activeBullets.size >= maxOnScreen) {
                deferred.add(item)
                continue
            }

            val displayText = formatDisplayContent(item.message)
            if (displayText.isEmpty()) continue
            val measured = measurer(displayText)

            val speed = if (mode == DanmakuType.SCROLL) {
                DanmakuKinematics.computeScrollSpeedPxPerSec(
                    viewportWidthPx = viewportWidthPx,
                    bulletWidthPx = measured.widthPx,
                    widthDp = widthDp,
                    speedFactor = currentConfig.speedFactor
                )
            } else {
                0f
            }

            val lane = findLane(
                mode = mode,
                laneCount = laneCount,
                newSpeed = speed,
                laneRightmost = laneRightmost,
                topOccupied = topLaneOccupied,
                bottomOccupied = bottomLaneOccupied
            )
            if (lane < 0) {
                deferred.add(item)
                continue
            }

            val fillRgb = if (item.message.type == DanmakuType.SUPER_CHAT && item.message.colorRgb == 0xFFFFFF) {
                0xFFD54F
            } else {
                item.message.colorRgb and 0xFFFFFF
            }
            val outlineRgb = DanmakuKinematics.selectContrastOutlineRgb(fillRgb)
            val startX = if (mode == DanmakuType.SCROLL) {
                viewportWidthPx
            } else {
                (viewportWidthPx - measured.widthPx) * 0.5f
            }
            val y = lane * metrics.laneHeightPx +
                max(0f, (metrics.laneHeightPx - measured.heightPx) * 0.5f)

            val active = ActiveBullet(
                id = item.message.id,
                text = displayText,
                mode = mode,
                fillColorRgb = fillRgb,
                outlineColorRgb = outlineRgb,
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

            when (mode) {
                DanmakuType.SCROLL -> {
                    laneRightmost[lane] = DanmakuKinematics.ScrollBulletSnapshot(
                        x = startX,
                        width = measured.widthPx,
                        speedPxPerSec = speed
                    )
                }

                DanmakuType.TOP -> topLaneOccupied[lane] = true
                DanmakuType.BOTTOM -> bottomLaneOccupied[lane] = true
                else -> Unit
            }
        }

        for (rem in deferred) {
            waitingQueue.addLast(rem)
        }
    }

    private fun findLane(
        mode: DanmakuType,
        laneCount: Int,
        newSpeed: Float,
        laneRightmost: Array<DanmakuKinematics.ScrollBulletSnapshot?>,
        topOccupied: BooleanArray,
        bottomOccupied: BooleanArray
    ): Int {
        return when (mode) {
            DanmakuType.SCROLL -> {
                for (lane in 0 until laneCount) {
                    if (DanmakuKinematics.canFitScrollLane(
                            lastBullet = laneRightmost[lane],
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
                val maxTopLane = max(0, laneCount / 2)
                for (lane in 0..min(maxTopLane, laneCount - 1)) {
                    if (!topOccupied[lane]) return lane
                }
                -1
            }

            DanmakuType.BOTTOM -> {
                val minBottomLane = if (laneCount > 2) (laneCount / 2) + 1 else 0
                for (lane in (laneCount - 1) downTo minBottomLane) {
                    if (!bottomOccupied[lane]) return lane
                }
                -1
            }

            else -> -1
        }
    }

    companion object {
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
