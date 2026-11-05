package org.open2352.player.ui

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.ui.layout.AdaptiveLayoutPolicy
import org.open2352.player.ui.layout.AdaptiveLayoutPolicy.CoverSide
import org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode
import org.open2352.player.ui.layout.AdaptiveLayoutPolicy.PaneBounds

/** Plain JUnit: no Android runtime, device identity, pixels, or orientation flags. */
class AdaptiveLayoutPolicyTest {
    @Test fun phoneRetainsSinglePane() {
        val layout = AdaptiveLayoutPolicy.calculate(412f, 855f, 1f)
        assertEquals(Mode.COMPACT, layout.mode)
        assertEquals(PaneBounds(0f, 0f, 412f, 855f), layout.player)
        assertNull(layout.tracks)
        assertNull(layout.residentEditor)
    }

    @Test fun bookDesignHasPreferredColumnsAndVisibleResidentEditor() {
        // HTML includes a 32dp status bar and 28dp gesture area; caller removes them.
        val layout = AdaptiveLayoutPolicy.calculate(873f, 903f, 1f)
        assertEquals(Mode.BOOK, layout.mode)
        assertEquals(392.85f, layout.tracks!!.right, 0.001f)
        assertEquals(layout.tracks.right, layout.player.left, 0f)
        assertEquals(873f, layout.player.right, 0f)
        val editor = layout.residentEditor!!
        assertEquals(layout.player.left + 28f, editor.left, 0.001f)
        assertEquals(layout.player.right - 28f, editor.right, 0.001f)
        assertEquals(903f, editor.bottom, 0f)
        assertTrue(editor.height >= 208f)
    }

    @Test fun wideDesignKeepsDualPaneWithoutResidentEditor() {
        val layout = AdaptiveLayoutPolicy.calculate(990f, 640f, 1f)
        assertEquals(Mode.WIDE, layout.mode)
        assertEquals(PaneBounds(0f, 0f, 445.5f, 640f), layout.tracks)
        assertEquals(PaneBounds(445.5f, 0f, 990f, 640f), layout.player)
        assertNull(layout.residentEditor)
    }

    @Test fun rotatingSameWindowCanChangePolicy() {
        assertEquals(Mode.BOOK, AdaptiveLayoutPolicy.calculate(873f, 903f, 1f).mode)
        // Rotate the 873x963 full window; remove the same 60dp vertical system insets.
        assertEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(963f, 813f, 1f).mode)
    }

    @Test fun aspectRatioAloneCannotEnableTwoPanes() {
        assertEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(990f, 640f, 1f).mode)
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(495f, 320f, 1f).mode)
        assertNotEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(990f, 320f, 1f).mode)
    }

    @Test fun paneWidthBoundaryClampsPreferredSplitToContentMinimums() {
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(679.99f, 900f, 1f).mode)
        val layout = AdaptiveLayoutPolicy.calculate(680f, 900f, 1f)
        assertEquals(Mode.BOOK, layout.mode)
        assertEquals(320f, layout.tracks!!.width, 0f)
        assertEquals(360f, layout.player.width, 0f)
        // At 700dp the TOC still needs its 320dp floor; the player receives the remainder.
        assertEquals(380f, AdaptiveLayoutPolicy.calculate(700f, 900f, 1f).player.width, 0f)
    }

    @Test fun wideHeightBoundaryReservesControlsAndUsefulCover() {
        assertEquals(Mode.LANDSCAPE, AdaptiveLayoutPolicy.calculate(990f, 439.99f, 1f).mode)
        assertEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(990f, 440f, 1f).mode)
    }

    @Test fun phoneLandscapeSplitsHalvesWithCoverOnDeviceTopSide() {
        // RMX3888 landscape: 2780x1264 px @3.5, minus 40dp cutout, 44dp nav, 40dp status.
        val left = AdaptiveLayoutPolicy.calculate(710f, 321f, 1f, CoverSide.LEFT)
        assertEquals(Mode.LANDSCAPE, left.mode)
        assertEquals(PaneBounds(0f, 0f, 355f, 321f), left.cover)
        assertEquals(PaneBounds(355f, 0f, 710f, 321f), left.player)
        assertNull(left.tracks)
        assertNull(left.residentEditor)
        val right = AdaptiveLayoutPolicy.calculate(710f, 321f, 1f, CoverSide.RIGHT)
        assertEquals(PaneBounds(355f, 0f, 710f, 321f), right.cover)
        assertEquals(PaneBounds(0f, 0f, 355f, 321f), right.player)
    }

    @Test fun landscapeNeedsUsableHalvesOtherwiseCompact() {
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(639f, 321f, 1f).mode)
        assertEquals(Mode.LANDSCAPE, AdaptiveLayoutPolicy.calculate(640f, 321f, 1f).mode)
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(710f, 255f, 1f).mode)
        assertEquals(Mode.LANDSCAPE, AdaptiveLayoutPolicy.calculate(710f, 256f, 1f).mode)
        // Portrait never becomes LANDSCAPE, and side has no effect outside LANDSCAPE.
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(412f, 855f, 1f, CoverSide.RIGHT).mode)
        assertNull(AdaptiveLayoutPolicy.calculate(990f, 640f, 1f, CoverSide.RIGHT).cover)
    }

    @Test fun bookHeightBoundaryIncludesEditorNotJustPlayer() {
        // At player width 480: cover=(480-32)*2/3; stack=cover+267;
        // editor minimum=208, separation=16 -> total=789 2/3 dp.
        val threshold = 448f * 2f / 3f + 267f + 208f + 16f
        assertEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(872.7273f, threshold - 0.01f, 1f).mode)
        val layout = AdaptiveLayoutPolicy.calculate(872.7273f, threshold + 0.01f, 1f)
        assertEquals(Mode.BOOK, layout.mode)
        assertTrue(layout.residentEditor!!.height >= 208f)
    }

    @Test fun largeFontsCanSelectWideOrCompactInsteadOfClipping() {
        assertEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(873f, 903f, 1.5f).mode)
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(873f, 903f, 2f).mode)
        assertEquals(Mode.LANDSCAPE, AdaptiveLayoutPolicy.calculate(990f, 500f, 2f).mode)
        assertEquals(Mode.BOOK, AdaptiveLayoutPolicy.calculate(1400f, 1800f, 2f).mode)
    }

    @Test fun fontScaledWidthAndHeightBoundariesAreInclusive() {
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(849.99f, 1100f, 1.5f).mode)
        val layout = AdaptiveLayoutPolicy.calculate(850f, 1100f, 1.5f)
        assertEquals(410f, layout.tracks!!.width, 0f)
        assertEquals(440f, layout.player.width, 0f)
        assertEquals(Mode.LANDSCAPE, AdaptiveLayoutPolicy.calculate(990f, 487.99f, 1.5f).mode)
        assertEquals(Mode.WIDE, AdaptiveLayoutPolicy.calculate(990f, 488f, 1.5f).mode)
    }

    @Test fun smallerFontsDoNotShrinkTouchOrContentMinimums() {
        assertEquals(AdaptiveLayoutPolicy.calculate(680f, 900f, 1f),
            AdaptiveLayoutPolicy.calculate(680f, 900f, 0.85f))
        assertEquals(Mode.COMPACT, AdaptiveLayoutPolicy.calculate(679f, 900f, 0.85f).mode)
    }

    @Test fun densityConversionProducesIdenticalDpGeometry() {
        val expected = AdaptiveLayoutPolicy.calculate(873f, 903f, 1.25f)
        for (density in listOf(1f, 2f, 3f)) {
            assertEquals(expected, AdaptiveLayoutPolicy.calculate(873f * density / density,
                903f * density / density, 1.25f))
        }
    }

    @Test fun emptyContentWindowIsCompactWithNonNegativeBounds() {
        val layout = AdaptiveLayoutPolicy.calculate(0f, 0f, 1f)
        assertEquals(Mode.COMPACT, layout.mode)
        assertEquals(PaneBounds(0f, 0f, 0f, 0f), layout.player)
    }

    @Test fun allReturnedPanesStayWithinContentAndColumnsNeverOverlap() {
        for (width in listOf(320f, 680f, 873f, 990f, 1400f)) {
            for (height in listOf(0f, 440f, 640f, 903f, 1800f)) {
                for (font in listOf(0.85f, 1f, 1.5f, 2f)) {
                    val layout = AdaptiveLayoutPolicy.calculate(width, height, font)
                    for (pane in listOfNotNull(layout.player, layout.tracks, layout.residentEditor, layout.cover)) {
                        assertTrue(pane.left >= 0f && pane.top >= 0f)
                        assertTrue(pane.right <= width && pane.bottom <= height)
                        assertTrue(pane.width >= 0f && pane.height >= 0f)
                    }
                    layout.tracks?.let { assertEquals(it.right, layout.player.left, 0f) }
                }
            }
        }
    }

    @Test fun invalidInputsAreRejectedRatherThanReturningInvalidGeometry() {
        for ((width, height, font) in listOf(
            Triple(-1f, 900f, 1f), Triple(900f, -1f, 1f), Triple(900f, 900f, 0f),
            Triple(900f, 900f, -1f), Triple(Float.NaN, 900f, 1f),
            Triple(900f, Float.POSITIVE_INFINITY, 1f), Triple(900f, 900f, Float.NaN),
            Triple(900f, 900f, Float.POSITIVE_INFINITY)
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                AdaptiveLayoutPolicy.calculate(width, height, font)
            }
        }
    }
}
