package io.github.kasuganobot.stream.player

import androidx.compose.ui.unit.IntSize
import io.github.kasuganobot.stream.core.model.VideoAspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvCoverCropTest {
    private val hd = IntSize(1920, 1080)

    private fun tvTexture(crop: TvCoverCrop?, attached: Boolean) =
        needsVideoTexture(true, VideoAspectMode.COVER, false, crop, attached)

    @Test
    fun softwareRenderedTvKeepsTheEntireVideoAndOtherExplicitAspectChoices() {
        for (mode in VideoAspectMode.entries) {
            assertEquals(mode, mode.forVideoOutput(textureAvailable = true))
            val withoutTextures = mode.forVideoOutput(textureAvailable = false)
            assertEquals(if (mode == VideoAspectMode.COVER) VideoAspectMode.CONTAIN else mode, withoutTextures)
            assertFalse(needsVideoTexture(true, withoutTextures, false, null, true))
        }
    }

    @Test
    fun compatibilityDisplayIsOptInAndIndependentOfCroppingAndZoom() {
        for (aspect in VideoAspectMode.entries) {
            assertTrue(needsVideoTexture(true, aspect, false, null, false, compatibilityOutput = true))
        }
        assertFalse(needsVideoTexture(true, VideoAspectMode.CONTAIN, false, null, true))
        assertFalse(needsVideoTexture(false, VideoAspectMode.CONTAIN, false, null, false, compatibilityOutput = true))
    }

    @Test
    fun portraitOn4kKeepsAViewportSizedViewAndCropsAboutItsCenter() {
        val screen = IntSize(3840, 2160)
        val crop = checkNotNull(tvCoverCrop(screen, 720, 1280))
        assertTrue(tvTexture(crop, false))
        assertEquals(screen, crop.viewport)
        assertEquals(IntSize(3840, 6827), crop.picture)
        assertEquals(1f, crop.scaleX, 0f)
        assertEquals(6827f / 2160f, crop.scaleY, 0.0001f)
        assertEquals(1920f, crop.pivotX, 0f)
        assertEquals(1080f, crop.pivotY, 0f)
        assertEquals(crop, tvCoverCrop(screen, 1080, 1920))
    }

    @Test
    fun aWiderStreamOnlyScalesHorizontallyAndResizingRecomputesTheCenter() {
        val crop = checkNotNull(tvCoverCrop(hd, 2560, 1080))
        assertTrue(tvTexture(crop, true))
        assertEquals(2560f / 1920f, crop.scaleX, 0.0001f)
        assertEquals(1f, crop.scaleY, 0f)
        assertEquals(960f, crop.pivotX, 0f)
        val resized = checkNotNull(tvCoverCrop(IntSize(2560, 1080), 2560, 1080))
        assertEquals(1280f, resized.pivotX, 0f)
        assertFalse(tvTexture(resized, true))
    }

    @Test
    fun unknownSizeDuringChannelChangesKeepsTheCurrentOutputUntilDimensionsArrive() {
        assertNull(tvCoverCrop(IntSize.Zero, 1280, 720))
        assertNull(tvCoverCrop(hd, 0, 1080))
        assertNull(tvCoverCrop(hd, 720, 0))
        assertFalse(tvTexture(null, false))
        assertTrue(tvTexture(null, true))
        for (attached in listOf(true, false)) {
            assertFalse(tvTexture(tvCoverCrop(hd, 1280, 720), attached))
            assertFalse(tvTexture(tvCoverCrop(hd, 1921, 1080), attached))
            assertTrue(tvTexture(tvCoverCrop(hd, 1440, 1080), attached))
        }
    }

    @Test
    fun otherAspectModesAndPhonePinchZoomKeepTheirOriginalOutput() {
        val matching = tvCoverCrop(hd, 1280, 720)
        for (mode in VideoAspectMode.entries) {
            assertEquals(mode == VideoAspectMode.COVER, needsVideoTexture(false, mode, false, matching, false))
            assertTrue(needsVideoTexture(false, mode, true, null, false))
            if (mode != VideoAspectMode.COVER) {
                assertFalse(needsVideoTexture(true, mode, false, null, true))
            }
        }
    }
}
