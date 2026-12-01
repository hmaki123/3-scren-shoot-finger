package com.fasha.threefingershot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ScrollStitchMathTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    /**
     * Synthesizes a 720x1576 Infinix XOS Settings-style screen with:
     * - A FIXED non-scrolling pink/beige wallpaper behind translucent glass cards
     * - A sticky top toolbar (y = 0..220) and sticky bottom search bar (y = 1400..1520)
     * - 24 repeating Settings rows (98px each) with unique colored left icons & unique text strokes
     */
    private fun renderSyntheticSettingsFrame(
        width: Int,
        height: Int,
        scrollY: Int,
        win: ScrollStitchMath.ScrollWindow
    ): IntArray {
        val out = IntArray(win.stripH * win.sampleW)
        val rowH = 98
        for (y in win.minY until win.maxY) {
            val rowOff = (y - win.minY) * win.sampleW
            // Fixed wallpaper tint that does NOT scroll with content (exact Infinix XOS glass effect!)
            val wpR = 235 + ((y * 17) / height)
            val wpG = 220 + (((height - y) * 20) / height)
            val wpB = 224 + (((y / 30) % 7) * 3)

            for (dx in 0 until win.sampleW) {
                val x = win.sampleL + dx
                // Sticky top toolbar
                if (y < 220) {
                    out[rowOff + dx] = rgb(245, 240, 242)
                    continue
                }
                // Sticky bottom search bar
                if (y in 1400..1510) {
                    out[rowOff + dx] = rgb(250, 248, 249)
                    continue
                }

                val docY = y + scrollY
                val itemIdx = docY / rowH
                val localY = docY % rowH
                val isCardGap = (itemIdx % 4 == 0 && localY < 16) || x < 36 || x > width - 36

                if (isCardGap) {
                    // Fixed wallpaper showing directly through card gap!
                    out[rowOff + dx] = rgb(wpR, wpG, wpB)
                } else {
                    // Translucent white glass card (85% white + 15% fixed wallpaper)
                    var r = (255 * 85 + wpR * 15) / 100
                    var g = (255 * 85 + wpG * 15) / 100
                    var b = (255 * 85 + wpB * 15) / 100

                    // Unique colored left icon per Settings row at x = 56..96, localY = 28..68
                    if (x in 56..96 && localY in 28..68) {
                        r = (40 + (itemIdx * 73) % 190)
                        g = (50 + (itemIdx * 131) % 180)
                        b = (60 + (itemIdx * 197) % 175)
                    }
                    // Unique black text glyph pattern per row at x = 128..380, localY = 38..58
                    val textLen = 80 + ((itemIdx * 53) % 210)
                    if (x in 128 until (128 + textLen) && localY in 38..58) {
                        val glyphHash = ((x - 128) / 6 + itemIdx * 11 + (localY - 38) / 5) % 5
                        if (glyphHash == 0 || glyphHash == 2) {
                            r = 25; g = 25; b = 28
                        }
                    }
                    // Right chevron '>' identical on every row
                    if (x in (width - 80)..(width - 68) && localY in 42..54) {
                        r = 160; g = 160; b = 165
                    }
                    out[rowOff + dx] = rgb(r, g, b)
                }
            }
        }
        return out
    }

    @Test
    fun findsExactScrollOnTranslucentFixedWallpaperSettings() {
        val w = 720
        val h = 1576
        val win = ScrollStitchMath.computeScrollWindow(w, h)
        assertNotNull(win)
        win!!

        val testDeltas = listOf(180, 321, 376, 406, 410, 485, 580)
        for (trueDelta in testDeltas) {
            val top = renderSyntheticSettingsFrame(w, h, scrollY = 300, win = win)
            val bot = renderSyntheticSettingsFrame(w, h, scrollY = 300 + trueDelta, win = win)
            val measured = ScrollStitchMath.findScrollAmountFromStrips(top, bot, win)
            assertTrue(
                "Expected scroll=$trueDelta (±2px) on translucent glass settings, got $measured",
                abs(measured - trueDelta) <= 2
            )
        }
    }

    @Test
    fun detectsStaticBottomFrameAccurately() {
        val w = 720
        val h = 1576
        val win = ScrollStitchMath.computeScrollWindow(w, h)!!
        val frameA = renderSyntheticSettingsFrame(w, h, scrollY = 1200, win = win)
        val frameB = renderSyntheticSettingsFrame(w, h, scrollY = 1200, win = win)
        assertEquals(0, ScrollStitchMath.findScrollAmountFromStrips(frameA, frameB, win))
    }

    @Test
    fun neverCheatsWithOversizedScrollOffset() {
        val w = 720
        val h = 1576
        val win = ScrollStitchMath.computeScrollWindow(w, h)!!
        assertTrue("maxS (${win.maxS}) must preserve 100% template support", win.refTop - win.maxS >= (h * 0.16f).toInt())
        val top = renderSyntheticSettingsFrame(w, h, scrollY = 1192, win = win)
        val bot = renderSyntheticSettingsFrame(w, h, scrollY = 1192 + 321, win = win)
        val measured = ScrollStitchMath.findScrollAmountFromStrips(top, bot, win)
        assertTrue("Expected ~321px (never 825px!), got $measured", abs(measured - 321) <= 2)
    }

    @Test
    fun seamFinderPicksBlankGapBetweenRows() {
        val w = 200
        val safeMin = 100
        val safeMax = 140
        val bandH = safeMax - safeMin + 1
        val topBand = IntArray(bandH * w)
        val botBand = IntArray(bandH * w)

        for (y in safeMin..safeMax) {
            val off = (y - safeMin) * w
            val isBlankGap = y in 118..122
            for (x in 0 until w) {
                val c = if (isBlankGap) {
                    rgb(255, 255, 255)
                } else if ((x / 4) % 2 == 0) {
                    rgb(20, 20, 20)
                } else {
                    rgb(255, 255, 255)
                }
                topBand[off + x] = c
                botBand[off + x] = c
            }
        }
        val chosenY = ScrollStitchMath.findBestPairSeamFromBands(topBand, botBand, w, safeMin, safeMax)
        assertTrue("Expected seam inside blank gap 118..122, got $chosenY", chosenY in 118..122)
    }

    @Test
    fun respectsCustomBarSafeBottomCapForOverlayExclusion() {
        val w = 720
        val h = 1576
        val barSafeTopPx = 1120
        val win = ScrollStitchMath.computeScrollWindow(w, h, maxContentBottomPx = barSafeTopPx)
        assertNotNull(win)
        win!!
        assertTrue("refBot (${win.refBot}) must stay <= barSafeTopPx ($barSafeTopPx)", win.refBot <= barSafeTopPx)
        assertTrue("Template support must stay above topHeaderGuard", win.refTop - win.maxS >= (h * 0.16f).toInt())

        val top = renderSyntheticSettingsFrame(w, h, scrollY = 200, win = win)
        val bot = renderSyntheticSettingsFrame(w, h, scrollY = 200 + 340, win = win)
        val measured = ScrollStitchMath.findScrollAmountFromStrips(top, bot, win)
        assertTrue("Expected ~340px with bar-capped window, got $measured", abs(measured - 340) <= 2)
    }

    @Test
    fun largeJumpFallbackRecoversTallScrollStepsWithoutFalseBottom() {
        val w = 720
        val h = 1576
        val barSafeTopPx = 1323
        val primaryWin = ScrollStitchMath.computeScrollWindow(w, h, maxContentBottomPx = barSafeTopPx)!!
        val largeWin = ScrollStitchMath.computeLargeJumpWindow(w, h, maxContentBottomPx = barSafeTopPx)
        assertNotNull(largeWin)
        largeWin!!

        // A 720px (~46% screen height) jump exceeds primaryWin.maxS (~662px) but must align cleanly via largeWin!
        assertTrue("largeWin.maxS (${largeWin.maxS}) must exceed primaryWin.maxS (${primaryWin.maxS})", largeWin.maxS > primaryWin.maxS)
        assertTrue("largeWin must keep 100% template support", largeWin.refTop - largeWin.maxS >= (h * 0.14f).toInt())

        val trueDelta = 720
        val top = renderSyntheticSettingsFrame(w, h, scrollY = 180, win = largeWin)
        val bot = renderSyntheticSettingsFrame(w, h, scrollY = 180 + trueDelta, win = largeWin)
        val measured = ScrollStitchMath.findScrollAmountFromStrips(top, bot, largeWin, maxAcceptScore = 6200L)
        assertTrue(
            "Expected large-jump fallback to recover ~$trueDelta px (±2px), got $measured",
            abs(measured - trueDelta) <= 2
        )
        assertTrue(
            "maxSupportedScrollPx must cover large-jump delta",
            ScrollStitchMath.maxSupportedScrollPx(w, h, barSafeTopPx) >= trueDelta
        )
    }
}
