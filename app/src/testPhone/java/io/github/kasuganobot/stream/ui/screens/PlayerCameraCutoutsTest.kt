package io.github.kasuganobot.stream.ui.screens

import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerCameraCutoutsTest {
    private val screen = IntRect(0, 0, 1280, 582)
    private val header = IntRect(13, 13, 1267, 91)
    private val footer = IntRect(10, 510, 1270, 572)
    private val lock = IntRect(1186, 252, 1264, 330)
    private val none = CameraClearance()

    private fun camera(vararg holes: IntRect) = PlayerCameraCutouts(screen, holes.toList())

    @Test fun centerRightCameraOnlyMovesTheLockAndAccountsForExistingMargin() {
        val layout = camera(IntRect(1232, 263, 1276, 319))
        assertEquals(none, layout.clearance(header, 3))
        assertEquals(none, layout.clearance(footer, 3))
        assertEquals(CameraClearance(right = 35), layout.clearance(lock, 3))
    }

    @Test fun leftCenterCameraAndEmptyBoundsDoNotMoveAnyControls() {
        val layout = camera(IntRect(0, 240, 58, 342), IntRect.Zero)
        for (row in listOf(header, footer, lock)) assertEquals(none, layout.clearance(row, 3))
    }

    @Test fun rotationSwapsJustTheAffectedCorner() {
        val left = camera(IntRect(0, 515, 68, 582))
        val right = camera(IntRect(1212, 0, 1280, 67))
        assertEquals(none, left.clearance(header, 3))
        assertEquals(CameraClearance(left = 61), left.clearance(footer, 3))
        assertEquals(CameraClearance(right = 58), right.clearance(header, 3))
        assertEquals(none, right.clearance(footer, 3))
        for (case in listOf(left, right)) assertEquals(none, case.clearance(lock, 3))
    }

    @Test fun preInsetWindowsAndAdjacentControlsNeverGetSecondPadding() {
        val camera = IntRect(0, 0, 68, 67)
        val layout = PlayerCameraCutouts(IntRect(68, 0, 1280, 582), listOf(camera))
        assertEquals(none, layout.clearance(IntRect(81, 13, 1267, 91), 3))
        assertEquals(none, layout.clearance(IntRect(68, 0, 1267, 91), 3))
        assertEquals(none, camera().clearance(header, 3))
        val portrait = PlayerCameraCutouts(IntRect(0, 136, 1080, 744), listOf(IntRect(0, 0, 136, 136)))
        assertEquals(none, portrait.clearance(IntRect(21, 152, 1059, 278), 5))
    }

    @Test fun multipleHolesUseOnlyTheLargestOverlapOnEachSide() {
        val layout = camera(IntRect(0, 0, 64, 82), IntRect(0, 0, 41, 36), IntRect(1196, 5, 1280, 60))
        assertEquals(CameraClearance(left = 54, right = 74), layout.clearance(header, 3))
        assertEquals(none, layout.clearance(footer, 3))
    }

    @Test fun offCenterTopCameraStaysOnTheLongEdge() {
        val layout = camera(IntRect(270, 0, 314, 39))
        assertEquals(CameraClearance(top = 29), layout.clearance(header, 3))
        assertEquals(none, layout.clearance(footer, 3))
        assertEquals(none, layout.clearance(lock, 3))
    }

    @Test fun aLongEdgeCameraNeverConsumesHalfTheAvailableWidth() {
        val layout = camera(IntRect(620, 0, 660, 39))
        assertEquals(CameraClearance(top = 29), layout.clearance(header, 3))
        assertEquals(none, layout.clearance(lock, 3))
        assertEquals(none, layout.clearance(footer, 3))
    }
}
