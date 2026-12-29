package io.github.kasuganobot.stream.danmaku

import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.DanmakuMessage
import io.github.kasuganobot.stream.core.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DanmakuBudgetTest {
    @Test
    fun onlyMemoryConstrainedTvUsesTheSmallerBudget() {
        assertEquals(DanmakuBudget.LOW_MEMORY_TV, danmakuBudget(true, true, 256))
        assertEquals(DanmakuBudget.LOW_MEMORY_TV, danmakuBudget(true, false, 128))
        assertEquals(DanmakuBudget.STANDARD, danmakuBudget(true, false, 129))
        assertEquals(DanmakuBudget.STANDARD, danmakuBudget(true, false, 0))
        val phone = danmakuBudget(false, true, 64)
        assertEquals(DanmakuBudget.STANDARD, phone)
        assertEquals(4 * 1024 * 1024, phone.cacheBytes)
        assertEquals(6, phone.maxSpawnsPerFrame)
        val normal = DanmakuConfig()
        assertSame(normal, phone.limit(normal))
    }

    @Test
    fun displayLimitLeavesSmallerUserValuesAndStoredSettingsAlone() {
        val budget = danmakuBudget(true, false, 96)
        val config = DanmakuConfig(maxOnScreen = 24, opacity = 0.6f)
        assertEquals(config.copy(maxOnScreen = 12), budget.limit(config))
        assertEquals(24, config.maxOnScreen)
        val smaller = config.copy(maxOnScreen = 6)
        assertSame(smaller, budget.limit(smaller))
    }

    @Test
    fun aBurstOfUniqueCommentsAdmitsAtMostTwoPerFrameAndTwelveOnScreen() {
        val budget = danmakuBudget(true, true, 128)
        assertEquals(2 * 1024 * 1024, budget.cacheBytes)
        val allocator = DanmakuLaneAllocator<String>()
        allocator.updateEnvironment(1920f, 1080f, 960f, 18f, budget.limit(DanmakuConfig(areaFraction = 1f)))
        repeat(40) { i ->
            allocator.enqueue(DanmakuMessage(i + 1L, Platform.BILIBILI, "viewer", "comment $i", timestampMs = 0L), 0L)
        }
        repeat(8) { frame ->
            var baked = 0
            allocator.stepFrame(0.016f, frame * 16L, budget.maxSpawnsPerFrame) { text: String, _: Int ->
                baked++
                DanmakuLaneAllocator.MeasuredGlyph(140f, 24f, text)
            }
            assertEquals(if (frame < 6) 2 else 0, baked)
            assertEquals(minOf(12, (frame + 1) * 2), allocator.activeBullets.size)
        }
    }
}
