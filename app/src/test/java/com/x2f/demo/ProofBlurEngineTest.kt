package com.x2f.demo

import com.x2f.demo.core.media.ProofBlurEngine
import com.x2f.demo.core.media.RedactionBox
import com.x2f.demo.core.media.RedactionSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProofBlurEngineTest {

    @Test
    fun redactionBoxNormalizedPreservesValidOrderedBox() {
        val box = RedactionBox(0.1f, 0.2f, 0.7f, 0.8f)
        val norm = box.normalized()
        assertEquals(0.1f, norm.left, 1e-6f)
        assertEquals(0.2f, norm.top, 1e-6f)
        assertEquals(0.7f, norm.right, 1e-6f)
        assertEquals(0.8f, norm.bottom, 1e-6f)
    }

    @Test
    fun redactionBoxNormalizedOrdersInvertedDrag() {
        val inverted = RedactionBox(left = 0.85f, top = 0.75f, right = 0.15f, bottom = 0.25f)
        val norm = inverted.normalized()
        assertEquals(0.15f, norm.left, 1e-6f)
        assertEquals(0.25f, norm.top, 1e-6f)
        assertEquals(0.85f, norm.right, 1e-6f)
        assertEquals(0.75f, norm.bottom, 1e-6f)
    }

    @Test
    fun redactionBoxNormalizedClampsOutOfBoundsAndInverted() {
        val outOfBounds = RedactionBox(left = 1.4f, top = -0.3f, right = -0.2f, bottom = 1.8f)
        val norm = outOfBounds.normalized()
        assertEquals(0f, norm.left, 1e-6f)
        assertEquals(0f, norm.top, 1e-6f)
        assertEquals(1f, norm.right, 1e-6f)
        assertEquals(1f, norm.bottom, 1e-6f)
    }

    @Test
    fun redactionBoxNormalizedHandlesNaNSafely() {
        val box = RedactionBox(Float.NaN, 0.5f, 0.4f, Float.NaN)
        val norm = box.normalized()
        assertEquals(0f, norm.left, 1e-6f)
        assertEquals(0f, norm.top, 1e-6f)
        assertEquals(0.4f, norm.right, 1e-6f)
        assertEquals(0.5f, norm.bottom, 1e-6f)
    }

    @Test
    fun computeScaledDimensionsLandscape() {
        assertEquals(1600 to 1200, ProofBlurEngine.computeScaledDimensions(4000, 3000, 1600))
        assertEquals(1600 to 800, ProofBlurEngine.computeScaledDimensions(3200, 1600, 1600))
        assertEquals(1600 to 1600, ProofBlurEngine.computeScaledDimensions(2400, 2400, 1600))
    }

    @Test
    fun computeScaledDimensionsPortrait() {
        assertEquals(800 to 1600, ProofBlurEngine.computeScaledDimensions(1500, 3000, 1600))
        assertEquals(1200 to 1600, ProofBlurEngine.computeScaledDimensions(3000, 4000, 1600))
    }

    @Test
    fun computeScaledDimensionsAlreadySmallDoesNotUpscale() {
        assertEquals(800 to 600, ProofBlurEngine.computeScaledDimensions(800, 600, 1600))
        assertEquals(1600 to 1200, ProofBlurEngine.computeScaledDimensions(1600, 1200, 1600))
        assertEquals(1200 to 1600, ProofBlurEngine.computeScaledDimensions(1200, 1600, 1600))
    }

    @Test
    fun computeScaledDimensionsZeroAndNegativeGuards() {
        assertEquals(0 to 0, ProofBlurEngine.computeScaledDimensions(0, 1000, 1600))
        assertEquals(0 to 0, ProofBlurEngine.computeScaledDimensions(1000, 0, 1600))
        assertEquals(0 to 0, ProofBlurEngine.computeScaledDimensions(0, 0, 1600))
        assertEquals(0 to 0, ProofBlurEngine.computeScaledDimensions(-400, 800, 1600))
        assertEquals(800 to 600, ProofBlurEngine.computeScaledDimensions(800, 600, 0))
    }

    @Test
    fun computeScaledDimensionsExtremeAspectRatioKeepsAtLeastOnePixel() {
        assertEquals(1600 to 1, ProofBlurEngine.computeScaledDimensions(10000, 1, 1600))
        assertEquals(1 to 1600, ProofBlurEngine.computeScaledDimensions(1, 10000, 1600))
    }

    @Test
    fun toPixelRectStandardBox() {
        val box = RedactionBox(0.25f, 0.5f, 0.75f, 1.0f)
        assertArrayEquals(
            intArrayOf(250, 400, 750, 800),
            ProofBlurEngine.toPixelRect(box, width = 1000, height = 800),
        )
    }

    @Test
    fun toPixelRectInvertedCoordinates() {
        val inverted = RedactionBox(left = 0.8f, top = 0.9f, right = 0.2f, bottom = 0.1f)
        assertArrayEquals(
            intArrayOf(200, 100, 800, 900),
            ProofBlurEngine.toPixelRect(inverted, width = 1000, height = 1000),
        )
    }

    @Test
    fun toPixelRectClampsOutOfBounds() {
        val oversized = RedactionBox(left = -0.5f, top = -1.0f, right = 1.5f, bottom = 2.0f)
        assertArrayEquals(
            intArrayOf(0, 0, 640, 480),
            ProofBlurEngine.toPixelRect(oversized, width = 640, height = 480),
        )
    }

    @Test
    fun toPixelRectZeroDimensionsGuard() {
        val box = RedactionBox(0.1f, 0.1f, 0.9f, 0.9f)
        assertArrayEquals(intArrayOf(0, 0, 0, 0), ProofBlurEngine.toPixelRect(box, 0, 480))
        assertArrayEquals(intArrayOf(0, 0, 0, 0), ProofBlurEngine.toPixelRect(box, 640, 0))
        assertArrayEquals(intArrayOf(0, 0, 0, 0), ProofBlurEngine.toPixelRect(box, -10, 480))
    }

    @Test
    fun redactionSpecDefaults() {
        val spec = RedactionSpec(boxes = emptyList())
        assertEquals(1600, spec.maxDimensionPx)
        assertEquals(85, spec.jpegQuality)
    }

    @Test
    fun defaultPiiRedactionBoxesProvideTwoNormalizedPresets() {
        val boxes = com.x2f.demo.ui.screens.DefaultPiiRedactionBoxes
        assertEquals(2, boxes.size)
        boxes.forEach { box ->
            assertEquals(box.normalized(), box)
            val rect = ProofBlurEngine.toPixelRect(box, 1000, 1000)
            assert(rect[2] > rect[0])
            assert(rect[3] > rect[1])
        }
    }

    @Test
    fun togglePiiPresetBoxesRemovesAndRestoresPresetsPreservingCustomBoxes() {
        val custom = RedactionBox(0.1f, 0.7f, 0.4f, 0.8f).normalized()
        val withCustom = com.x2f.demo.ui.screens.DefaultPiiRedactionBoxes + custom

        val piiOff = com.x2f.demo.ui.screens.togglePiiPresetBoxes(withCustom, enablePii = false)
        assertEquals(listOf(custom), piiOff)

        val piiOn = com.x2f.demo.ui.screens.togglePiiPresetBoxes(piiOff, enablePii = true)
        assertEquals(3, piiOn.size)
        assert(piiOn.containsAll(com.x2f.demo.ui.screens.DefaultPiiRedactionBoxes))
        assert(piiOn.contains(custom))
    }

    @Test
    fun redactionBoxFromTapNormalizesEdgeTapsAndZeroCanvas() {
        val cornerBox = com.x2f.demo.ui.screens.redactionBoxFromTap(0f, 0f, 500f, 400f)
        assertEquals(0f, cornerBox.left, 1e-6f)
        assertEquals(0f, cornerBox.top, 1e-6f)
        assert(cornerBox.right > 0f && cornerBox.bottom > 0f)

        val fallback = com.x2f.demo.ui.screens.redactionBoxFromTap(50f, 50f, 0f, 0f)
        assertEquals(fallback.normalized(), fallback)
    }

    @Test
    fun nextQuickRedactionBoxProducesNormalizedNonEmptyBoxes() {
        val boxes = com.x2f.demo.ui.screens.DefaultPiiRedactionBoxes.toMutableList()
        repeat(5) {
            val next = com.x2f.demo.ui.screens.nextQuickRedactionBox(boxes)
            assertEquals(next.normalized(), next)
            assert(next.right > next.left && next.bottom > next.top)
            boxes.add(next)
        }
        assertEquals(7, RedactionSpec(boxes = boxes).boxes.size)
    }
}
