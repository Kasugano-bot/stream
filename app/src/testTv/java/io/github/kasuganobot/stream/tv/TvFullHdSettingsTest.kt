package io.github.kasuganobot.stream.tv

import io.github.kasuganobot.stream.core.media.TV_FULL_HD_RANK
import org.junit.Assert.assertEquals
import org.junit.Test

class TvFullHdSettingsTest {
    @Test
    fun twoClicksFromBalancedReachFullHdWithoutRenumberingExistingOptions() {
        assertEquals(listOf("最高画质", "高清晰度", "均衡", "流畅"), tvQualityLabels.take(4))
        assertEquals(TV_FULL_HD_RANK, nextTvQualityRank(nextTvQualityRank(2)))
        assertEquals("性能 · 1080p", tvQualityLabels[TV_FULL_HD_RANK])
        assertEquals(0, nextTvQualityRank(TV_FULL_HD_RANK))
        assertEquals(2, nextTvQualityRank(Int.MAX_VALUE))
    }
}
