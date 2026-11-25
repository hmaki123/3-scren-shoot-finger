package com.fasha.threefingershot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OppoScreenshotEffectMathTest {

    @Test
    fun evaluateFrame_startsFullscreenAndLandsPixelExactOnThumbnail_ltr() {
        val screenW = 720
        val screenH = 1576
        val density = 1.75f
        val metrics = OppoScreenshotAnimationMath.computePreviewMetrics(
            screenW = screenW,
            screenH = screenH,
            density = density,
            isRtl = false
        )

        // Frame 0: exact full-screen coverage with zero border & zero corner radius
        val start = OppoScreenshotAnimationMath.evaluateFrame(0f, screenW.toFloat(), screenH.toFloat(), density, metrics)
        assertEquals(0f, start.cardLeft, 0.5f)
        assertEquals(0f, start.cardTop, 0.5f)
        assertEquals(screenW.toFloat(), start.cardRight, 0.5f)
        assertEquals(screenH.toFloat(), start.cardBottom, 0.5f)
        assertEquals(0f, start.borderThicknessPx, 0.1f)
        assertEquals(0f, start.outerRadiusPx, 0.1f)

        // Early capture instant: sleek thin black edge frame + subtle shutter glint + thin black border
        val flash = OppoScreenshotAnimationMath.evaluateFrame(0.035f, screenW.toFloat(), screenH.toFloat(), density, metrics)
        assertTrue("Expected crisp edge border peak", flash.edgeFlashAlpha >= 180)
        assertTrue("Expected thinner edge border stroke", flash.edgeFlashStrokePx <= 3.1f * density)
        assertTrue("Expected subtle shutter glint", flash.shutterFlashAlpha in 20..60)
        assertEquals(1f, flash.frameWhiteMix, 0.001f)

        // Mid-flight: shrinks & glides toward left preview slot with thin black frame & sheen
        val mid = OppoScreenshotAnimationMath.evaluateFrame(0.35f, screenW.toFloat(), screenH.toFloat(), density, metrics)
        assertTrue("Mid-flight width should be smaller than screen", (mid.cardRight - mid.cardLeft) < screenW * 0.75f)
        assertTrue("Mid-flight should move left toward LTR thumbnail", (mid.cardLeft + mid.cardRight) * 0.5f < screenW * 0.45f)
        assertTrue("Card border should stay thin during flight", mid.borderThicknessPx <= 2.3f * density)
        assertEquals("Card frame mix stays 1f during flight", 1f, mid.frameWhiteMix, 0.001f)
        assertTrue("Expected glossy sheen active mid-flight", mid.sheenAlpha > 0)

        // Handoff & End: lands pixel-exact on thumbnailFrame and holds steady during crossfade
        val handoff = OppoScreenshotAnimationMath.evaluateFrame(
            OppoScreenshotAnimationMath.HANDOFF_PROGRESS,
            screenW.toFloat(),
            screenH.toFloat(),
            density,
            metrics
        )
        val end = OppoScreenshotAnimationMath.evaluateFrame(1f, screenW.toFloat(), screenH.toFloat(), density, metrics)

        for (state in listOf(handoff, end)) {
            assertEquals(metrics.thumbnailLeft, state.cardLeft, 0.5f)
            assertEquals(metrics.thumbnailTop, state.cardTop, 0.5f)
            assertEquals(metrics.thumbnailRight, state.cardRight, 0.5f)
            assertEquals(metrics.thumbnailBottom, state.cardBottom, 0.5f)
            assertEquals(metrics.framePaddingPx, state.borderThicknessPx, 0.25f)
            assertEquals(metrics.outerCornerRadiusPx, state.outerRadiusPx, 0.25f)
            assertEquals(metrics.innerCornerRadiusPx, state.innerRadiusPx, 0.25f)
            assertEquals(0, state.shutterFlashAlpha)
            assertEquals(0, state.edgeFlashAlpha)
            assertEquals(0, state.scrimAlpha)
            assertEquals(0f, state.frameWhiteMix, 0.01f)
            assertEquals(1f, state.srcCropProgress, 0.001f)
        }
    }

    @Test
    fun evaluateFrame_rtlAndLandscapeStayWithinScreenBounds() {
        val rtlMetrics = OppoScreenshotAnimationMath.computePreviewMetrics(
            screenW = 1080,
            screenH = 2400,
            density = 2.75f,
            isRtl = true
        )
        assertTrue("RTL thumbnail should sit on the right half", rtlMetrics.thumbnailLeft > 540f)
        assertTrue("RTL thumbnail right edge should stay inside screen", rtlMetrics.thumbnailRight < 1080f)
        assertTrue(
            "Portrait thumbnail should be taller than wide",
            (rtlMetrics.thumbnailBottom - rtlMetrics.thumbnailTop) > (rtlMetrics.thumbnailRight - rtlMetrics.thumbnailLeft)
        )

        val landscapeMetrics = OppoScreenshotAnimationMath.computePreviewMetrics(
            screenW = 1576,
            screenH = 720,
            density = 1.75f,
            isRtl = false
        )
        assertTrue("Landscape thumbnail top must stay on-screen", landscapeMetrics.thumbnailTop >= 0f)
        assertTrue("Landscape thumbnail bottom must stay on-screen", landscapeMetrics.thumbnailBottom <= 720f)
        assertTrue(
            "Landscape thumbnail should be wider than tall",
            (landscapeMetrics.thumbnailRight - landscapeMetrics.thumbnailLeft) > (landscapeMetrics.thumbnailBottom - landscapeMetrics.thumbnailTop)
        )

        for (step in 0..20) {
            val p = step / 20f
            val state = OppoScreenshotAnimationMath.evaluateFrame(p, 1576f, 720f, 1.75f, landscapeMetrics)
            assertTrue("cardRight > cardLeft at p=$p", state.cardRight > state.cardLeft)
            assertTrue("cardBottom > cardTop at p=$p", state.cardBottom > state.cardTop)
            assertTrue("scrimAlpha in 0..255", state.scrimAlpha in 0..255)
            assertTrue("shadowAlpha in 0..255", state.shadowAlpha in 0..255)
            assertTrue("shutterFlashAlpha in 0..255", state.shutterFlashAlpha in 0..255)
            assertTrue("edgeFlashAlpha in 0..255", state.edgeFlashAlpha in 0..255)
            assertTrue("sheenAlpha in 0..255", state.sheenAlpha in 0..255)
        }
    }

    @Test
    fun centerCropSrcBounds_preservesAspectRatioAndInterpolatesMonotonically() {
        val crop = OppoScreenshotAnimationMath.computeCenterCropSrcBounds(
            bitmapWidth = 720,
            bitmapHeight = 1576,
            targetInnerWidth = 95f * 1.75f,
            targetInnerHeight = 203f * 1.75f
        )
        assertEquals(0, crop.left)
        assertEquals(720, crop.right)
        assertTrue(crop.top > 0)
        assertTrue(crop.bottom < 1576)

        val start = OppoScreenshotAnimationMath.interpolateSrcBounds(720, 1576, crop, 0f)
        assertEquals(IntRectBounds(0, 0, 720, 1576), start)

        val end = OppoScreenshotAnimationMath.interpolateSrcBounds(720, 1576, crop, 1f)
        assertEquals(crop, end)
    }
}
