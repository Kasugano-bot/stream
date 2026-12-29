package io.github.kasuganobot.stream.ui

import io.github.kasuganobot.stream.ui.screens.SelectorSheetScrollLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectorSheetScrollLogicTest {

    @Test
    fun computeMaxListHeightDpCapsTallPortraitAndScalesForSmallPhones() {
        // Standard tall portrait phones (~850–915dp) and tablets clamp cleanly at 440dp
        assertEquals(440, SelectorSheetScrollLogic.computeMaxListHeightDp(915))
        assertEquals(440, SelectorSheetScrollLogic.computeMaxListHeightDp(850))
        assertEquals(440, SelectorSheetScrollLogic.computeMaxListHeightDp(1280))

        // Small phone portrait (640dp -> 358dp) leaves comfortable space for sheet chrome & header
        val smallPhoneHeight = SelectorSheetScrollLogic.computeMaxListHeightDp(640)
        assertEquals(358, smallPhoneHeight)
        assertTrue(smallPhoneHeight in 300..400)
        assertTrue(
            "Small phone sheet list must leave >= 160dp headroom for drag handle, header, and insets",
            640 - smallPhoneHeight >= 160
        )
    }

    @Test
    fun computeMaxListHeightDpLeavesHeaderAndNavBarHeadroomInLandscape() {
        // Landscape fullscreen phones (~360–430dp) produce ~201–240dp scrollable viewport
        val landscape390 = SelectorSheetScrollLogic.computeMaxListHeightDp(390)
        assertEquals(218, landscape390)
        assertTrue(landscape390 in 200..240)
        assertTrue(
            "390dp landscape list height must leave >= 150dp for drag handle, title header, and nav bar",
            390 - landscape390 >= 150
        )

        val landscape360 = SelectorSheetScrollLogic.computeMaxListHeightDp(360)
        assertEquals(201, landscape360)
        assertTrue(360 - landscape360 >= 150)

        val landscape430 = SelectorSheetScrollLogic.computeMaxListHeightDp(430)
        assertEquals(240, landscape430)

        // Split-screen / ultra-compact / defensive zero or negative inputs clamp to MIN_LIST_HEIGHT_DP (180dp)
        assertEquals(180, SelectorSheetScrollLogic.computeMaxListHeightDp(280))
        assertEquals(180, SelectorSheetScrollLogic.computeMaxListHeightDp(0))
        assertEquals(180, SelectorSheetScrollLogic.computeMaxListHeightDp(-50))
    }

    @Test
    fun computeInitialScrollIndexKeepsSelectedQualityOrLineInViewWithContext() {
        // Top item selected (e.g. 原画 1080P60 at index 0) -> start at 0
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 0, totalCount = 6))

        // Second item selected (index 1) -> start at 0 so index 0 remains visible above as context
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 1, totalCount = 6))

        // Middle item selected (index 3 of 6) -> start at 2 (one item context above, selected item + lower items in view)
        assertEquals(2, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 3, totalCount = 6))

        // Bottom / lowest-bitrate item selected (index 5 of 6, or index 11 of 12 CDN lines) -> start at index - 1
        assertEquals(4, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 5, totalCount = 6))
        assertEquals(10, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 11, totalCount = 12))

        // Unmatched (-1), out-of-bounds, single-item, or empty lists safely return 0
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = -1, totalCount = 6))
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 6, totalCount = 6))
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 99, totalCount = 6))
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 0, totalCount = 1))
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = 0, totalCount = 0))
        assertEquals(0, SelectorSheetScrollLogic.computeInitialScrollIndex(selectedIndex = -1, totalCount = 0))
    }

    @Test
    fun formatCountSubtitleRendersScrollHintWhenItemsExceedThree() {
        assertEquals("", SelectorSheetScrollLogic.formatCountSubtitle(count = 0, unit = "档"))
        assertEquals("共 2 档", SelectorSheetScrollLogic.formatCountSubtitle(count = 2, unit = "档"))
        assertEquals("共 3 条", SelectorSheetScrollLogic.formatCountSubtitle(count = 3, unit = "条"))
        assertEquals(
            "共 6 档 · 上下滑动选择",
            SelectorSheetScrollLogic.formatCountSubtitle(count = 6, unit = "档", compact = false)
        )
        assertEquals(
            "共 10 条 · 上下滑动选择",
            SelectorSheetScrollLogic.formatCountSubtitle(count = 10, unit = "条", compact = false)
        )
        assertEquals(
            "共 6 档",
            SelectorSheetScrollLogic.formatCountSubtitle(count = 6, unit = "档", compact = true)
        )
    }
}
