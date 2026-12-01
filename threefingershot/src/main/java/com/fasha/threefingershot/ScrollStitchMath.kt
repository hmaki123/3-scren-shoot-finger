package com.fasha.threefingershot

import kotlin.math.abs

/**
 * Pure, deterministic pixel-strip scroll alignment & whitespace-seam math for scrolling screenshots.
 *
 * Key invariants that prevent repeating rows / overlapping seams even on OEM ROMs with
 * translucent glass cards over a FIXED non-scrolling wallpaper (e.g. Infinix XOS Settings):
 * 1. Constant-support matching: every candidate scroll offset `s in 0..maxS` compares 100% of
 *    the exact same detail-rich rows (ZERO dropped rows at large `s`), so large offsets can
 *    never cheat by scoring fewer rows.
 * 2. Wallpaper-invariant edge weighting: weights horizontal contrast gradients (`p[x] - p[x-step]`)
 *    at 3x relative to raw RGB delta so a fixed background tint shifting behind translucent cards
 *    cancels out while text glyphs and colored icons lock pixel-for-pixel.
 * 3. Per-pair whitespace seam selection: each adjacent frame transition cuts only through low-clutter
 *    background rows where both frames match cleanly.
 */
internal object ScrollStitchMath {

    data class ScrollWindow(
        val sampleL: Int,
        val sampleW: Int,
        val refTop: Int,
        val refBot: Int,
        val blockH: Int,
        val maxS: Int,
        val minY: Int,
        val maxY: Int,
        val stripH: Int
    )

    fun computeScrollWindow(
        width: Int,
        height: Int,
        maxContentBottomPx: Int = height
    ): ScrollWindow? {
        if (width < 32 || height < 240) return null
        // 4%..94% width captures left colored icons/avatars & right switches while excluding bezel + scrollbar
        val sampleL = (width * 0.04f).toInt()
        val sampleW = (width * 0.90f).toInt().coerceAtMost(width - sampleL).coerceAtLeast(16)

        // Safe top guard excludes status bar & sticky app toolbar; refBot stays strictly ABOVE
        // the measured Stop/Cancel bar + its elevation shadow so the overlay bar NEVER pollutes matching!
        val topHeaderGuard = (height * 0.16f).toInt()
        val safeBottomCap = maxContentBottomPx.coerceIn(topHeaderGuard + 120, height - 8)
        val refBot = minOf((height * 0.80f).toInt(), safeBottomCap).coerceAtMost(height - 8)
        val availableH = (refBot - topHeaderGuard).coerceAtLeast(104)
        val blockH = (height * 0.22f).toInt().coerceIn(72, (availableH - 32).coerceAtLeast(72))
        val refTop = (refBot - blockH).coerceAtLeast(topHeaderGuard + 24)
        // Strict full-support maxS: for EVERY s in 0..maxS, (refTop - s) >= topHeaderGuard so ZERO rows are ever dropped!
        val maxS = (refTop - topHeaderGuard).coerceAtLeast(24)

        val minY = (refTop - maxS - 4).coerceAtLeast(0)
        val maxY = (refBot + 4).coerceAtMost(height)
        val stripH = (maxY - minY).coerceAtLeast(1)
        return ScrollWindow(
            sampleL = sampleL,
            sampleW = sampleW,
            refTop = refTop,
            refBot = refBot,
            blockH = blockH,
            maxS = maxS,
            minY = minY,
            maxY = maxY,
            stripH = stripH
        )
    }

    /**
     * Secondary compact-block window for recovering larger scroll jumps (up to ~52% screen height,
     * e.g. WebViews / snap-scroll lists) while still preserving 100% constant-support row matching.
     */
    fun computeLargeJumpWindow(
        width: Int,
        height: Int,
        maxContentBottomPx: Int = height
    ): ScrollWindow? {
        if (width < 32 || height < 240) return null
        val sampleL = (width * 0.04f).toInt()
        val sampleW = (width * 0.90f).toInt().coerceAtMost(width - sampleL).coerceAtLeast(16)

        val topHeaderGuard = (height * 0.14f).toInt()
        val safeBottomCap = maxContentBottomPx.coerceIn(topHeaderGuard + 120, height - 8)
        val refBot = minOf((height * 0.80f).toInt(), safeBottomCap).coerceAtMost(height - 8)
        val availableH = (refBot - topHeaderGuard).coerceAtLeast(96)
        val blockH = (height * 0.14f).toInt().coerceIn(56, (availableH - 32).coerceAtLeast(56))
        val refTop = (refBot - blockH).coerceAtLeast(topHeaderGuard + 24)
        val maxS = (refTop - topHeaderGuard).coerceAtLeast(24)

        val minY = (refTop - maxS - 4).coerceAtLeast(0)
        val maxY = (refBot + 4).coerceAtMost(height)
        val stripH = (maxY - minY).coerceAtLeast(1)
        return ScrollWindow(
            sampleL = sampleL,
            sampleW = sampleW,
            refTop = refTop,
            refBot = refBot,
            blockH = blockH,
            maxS = maxS,
            minY = minY,
            maxY = maxY,
            stripH = stripH
        )
    }

    fun maxSupportedScrollPx(
        width: Int,
        height: Int,
        maxContentBottomPx: Int = height
    ): Int {
        val primaryMax = computeScrollWindow(width, height, maxContentBottomPx)?.maxS ?: 0
        val largeMax = computeLargeJumpWindow(width, height, maxContentBottomPx)?.maxS ?: 0
        return maxOf(primaryMax, largeMax, (height * 0.42f).toInt().coerceAtLeast(80))
    }

    /**
     * Computes exact vertical scroll amount in pixels between [topStrip] and [bottomStrip]
     * (both extracted over [win.minY .. win.maxY) x [win.sampleL .. win.sampleL + win.sampleW)).
     * Returns:
     * - `0` when frames are at the same scroll position (static / reached bottom)
     * - `> 16` when a reliable scroll match was found
     * - `-1` when no reliable match exists (animated / lazy-loading transition)
     */
    fun findScrollAmountFromStrips(
        topStrip: IntArray,
        bottomStrip: IntArray,
        win: ScrollWindow,
        maxAcceptScore: Long = 7200L
    ): Int {
        val sampleW = win.sampleW
        val blockH = win.blockH
        val refTop = win.refTop
        val minY = win.minY
        val maxY = win.maxY
        val maxS = win.maxS

        // 1. Rank rows inside [refTop .. refBot) by horizontal edge energy (text glyphs, icons, dividers)
        val rowEnergy = IntArray(blockH)
        for (r in 0 until blockH) {
            val off = (refTop + r - minY) * sampleW
            var e = 0
            var x = 4
            while (x < sampleW) {
                val p0 = topStrip[off + x - 4]
                val p1 = topStrip[off + x]
                e += abs(((p1 shr 16) and 0xFF) - ((p0 shr 16) and 0xFF)) +
                    abs(((p1 shr 8) and 0xFF) - ((p0 shr 8) and 0xFF)) +
                    abs((p1 and 0xFF) - (p0 and 0xFF))
                x += 4
            }
            rowEnergy[r] = e
        }

        // Select up to 60 high-contrast rows distributed evenly across top/middle/bottom thirds of blockH
        val selectedRows = ArrayList<Int>(60)
        val third = (blockH / 3).coerceAtLeast(1)
        for (part in 0 until 3) {
            val rStart = part * third
            val rEnd = if (part == 2) blockH else (rStart + third)
            val candidates = ArrayList<Int>(rEnd - rStart)
            var r = rStart
            while (r < rEnd) {
                if (rowEnergy[r] >= sampleW * 2) {
                    candidates.add(r)
                }
                r += 2
            }
            candidates.sortByDescending { rowEnergy[it] }
            val takeN = minOf(20, candidates.size)
            for (k in 0 until takeN) {
                selectedRows.add(candidates[k])
            }
        }
        if (selectedRows.size < 12) {
            selectedRows.clear()
            val step = maxOf(2, blockH / 36)
            var r = 0
            while (r < blockH) {
                selectedRows.add(r)
                r += step
            }
        }
        selectedRows.sort()
        val detailRows = selectedRows.toIntArray()

        // Every candidate offset s MUST evaluate 100% of the provided rows (identical support, impossible to cheat!)
        fun scoreOffset(rows: IntArray, s: Int, xStep: Int): Long {
            val candTop = refTop - s
            if (candTop < minY || candTop + blockH > maxY) return Long.MAX_VALUE
            var score = 0L
            var samples = 0L
            for (i in rows.indices) {
                val r = rows[i]
                val off1 = (refTop + r - minY) * sampleW
                val off2 = (candTop + r - minY) * sampleW
                var x = xStep
                while (x < sampleW) {
                    val t1 = topStrip[off1 + x]
                    val b1 = bottomStrip[off2 + x]
                    val t0 = topStrip[off1 + x - xStep]
                    val b0 = bottomStrip[off2 + x - xStep]

                    val tr = (t1 shr 16) and 0xFF; val tg = (t1 shr 8) and 0xFF; val tb = t1 and 0xFF
                    val br = (b1 shr 16) and 0xFF; val bg = (b1 shr 8) and 0xFF; val bb = b1 and 0xFF
                    val pixDiff = abs(tr - br) + abs(tg - bg) + abs(tb - bb)

                    // Horizontal gradient difference is invariant to fixed translucent wallpapers behind glass cards!
                    val gtR = tr - ((t0 shr 16) and 0xFF); val gbR = br - ((b0 shr 16) and 0xFF)
                    val gtG = tg - ((t0 shr 8) and 0xFF); val gbG = bg - ((b0 shr 8) and 0xFF)
                    val gtB = tb - (t0 and 0xFF); val gbB = bb - (b0 and 0xFF)
                    val edgeDiff = abs(gtR - gbR) + abs(gtG - gbG) + abs(gtB - gbB)

                    score += pixDiff + edgeDiff * 3L
                    samples++
                    x += xStep
                }
            }
            if (samples <= 0L) return Long.MAX_VALUE
            return (score * 100L) / samples
        }

        // 2. Check static / zero-scroll (handles ±4px micro-jitter without false-positive on scrolled pages)
        var bestStaticScore = Long.MAX_VALUE
        for (dy in -4..4 step 2) {
            val sc = scoreOffset(detailRows, -dy, 4)
            if (sc < bestStaticScore) bestStaticScore = sc
        }
        if (bestStaticScore < 2200L) {
            return 0
        }

        // 3. Stage 1: Exact 1px-step scan over EVERY integer s in 0..maxS (never skips sharp odd-pixel text edges!)
        val fastRows = if (detailRows.size > 30) {
            IntArray(30) { idx -> detailRows[(idx * detailRows.size) / 30] }
        } else {
            detailRows
        }
        val stage1Scores = LongArray(maxS + 1)
        for (s in 0..maxS) {
            stage1Scores[s] = scoreOffset(fastRows, s, 8)
        }

        // Collect top 6 distinct local-minimum peaks (at least 6px apart) for full-resolution Stage 2 verification
        val peakOffsets = IntArray(6) { -1 }
        val peakScores = LongArray(6) { Long.MAX_VALUE }
        for (s in 0..maxS) {
            val sc = stage1Scores[s]
            if (sc >= Long.MAX_VALUE) continue
            val isLocalMin = (s == 0 || sc <= stage1Scores[s - 1]) && (s == maxS || sc <= stage1Scores[s + 1])
            if (!isLocalMin) continue
            // Replace nearby peak if better, otherwise replace worst peak if better
            var mergedIdx = -1
            for (k in 0 until 6) {
                if (peakOffsets[k] >= 0 && abs(peakOffsets[k] - s) <= 6) {
                    mergedIdx = k
                    break
                }
            }
            if (mergedIdx >= 0) {
                if (sc < peakScores[mergedIdx]) {
                    peakOffsets[mergedIdx] = s
                    peakScores[mergedIdx] = sc
                }
            } else {
                var worstIdx = 0
                for (k in 1 until 6) {
                    if (peakScores[k] > peakScores[worstIdx]) worstIdx = k
                }
                if (sc < peakScores[worstIdx]) {
                    peakOffsets[worstIdx] = s
                    peakScores[worstIdx] = sc
                }
            }
        }

        // 4. Stage 2: High-precision verification across ALL 60 detail rows at xStep = 3 around each top peak
        var fineBestS = 0
        var fineBestScore = Long.MAX_VALUE
        val checked = BooleanArray(maxS + 1)
        for (k in 0 until 6) {
            val center = peakOffsets[k]
            if (center < 0) continue
            val lo = (center - 2).coerceAtLeast(0)
            val hi = (center + 2).coerceAtMost(maxS)
            for (exactS in lo..hi) {
                if (checked[exactS]) continue
                checked[exactS] = true
                val sc = scoreOffset(detailRows, exactS, 3)
                if (sc < fineBestScore) {
                    fineBestScore = sc
                    fineBestS = exactS
                }
            }
        }

        if (fineBestS <= 16 && fineBestScore < 4200L) return 0
        // Combined metric is (pixDiff + 3*edgeDiff)*100; real matches score ~150..1800, bad shifts score ~12000+
        return if (fineBestS > 16 && fineBestScore < maxAcceptScore) fineBestS else -1
    }

    /**
     * Picks the best seam row Y in [safeMin .. safeMax] minimizing cross-frame seam mismatch + row clutter.
     */
    fun findBestPairSeamFromBands(
        topBand: IntArray,
        botBand: IntArray,
        sampleW: Int,
        safeMin: Int,
        safeMax: Int
    ): Int {
        var bestY = (safeMin + safeMax) / 2
        var bestCost = Long.MAX_VALUE
        for (y in safeMin..safeMax) {
            val off = (y - safeMin) * sampleW
            var clutter = 0L
            var seamDiff = 0L
            var x = 4
            while (x < sampleW) {
                val t0 = topBand[off + x - 4]
                val t1 = topBand[off + x]
                val b0 = botBand[off + x - 4]
                val b1 = botBand[off + x]

                clutter += abs(((t1 shr 16) and 0xFF) - ((t0 shr 16) and 0xFF)) +
                    abs(((t1 shr 8) and 0xFF) - ((t0 shr 8) and 0xFF)) +
                    abs((t1 and 0xFF) - (t0 and 0xFF)) +
                    abs(((b1 shr 16) and 0xFF) - ((b0 shr 16) and 0xFF)) +
                    abs(((b1 shr 8) and 0xFF) - ((b0 shr 8) and 0xFF)) +
                    abs((b1 and 0xFF) - (b0 and 0xFF))

                seamDiff += abs(((t1 shr 16) and 0xFF) - ((b1 shr 16) and 0xFF)) +
                    abs(((t1 shr 8) and 0xFF) - ((b1 shr 8) and 0xFF)) +
                    abs((t1 and 0xFF) - (b1 and 0xFF))
                x += 4
            }
            val cost = seamDiff * 4L + clutter
            if (cost < bestCost) {
                bestCost = cost
                bestY = y
            }
        }
        return bestY
    }
}
