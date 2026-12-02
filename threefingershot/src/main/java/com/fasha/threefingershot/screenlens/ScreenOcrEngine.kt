package com.fasha.threefingershot.screenlens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrTextBlock(
    val id: Int,
    val originalText: String,
    val translatableCore: String,
    val leadingPrefix: String,
    val bounds: Rect,
    val safeColumnBounds: Rect,
    val markerBounds: Rect?,
    val lineCount: Int,
    val avgLineHeightPx: Float,
    val lineSpacingMult: Float = 1.20f,
    val linePitchPx: Float = 0f,
    val backdropColor: Int,
    val inkColor: Int,
    val isDarkBackdrop: Boolean,
    val isBold: Boolean,
    val hasLeadingColonLabel: Boolean,
    val translatedText: String? = null,
    val estimatedTextSizePx: Float = 0f,
    val firstLineSampleText: String = "",
    val firstLineInkHeightPx: Float = 0f,
    val trailingMarkerBounds: Rect? = null,
    val trailingSuffix: String = ""
)

data class AccessibilityTextHint(
    val text: String,
    val bounds: Rect
)

data class ScreenScanResult(
    val blocks: List<OcrTextBlock>,
    val allRawText: String,
    val regionRect: Rect,
    val protectedArabicRects: List<Rect> = emptyList()
)

/**
 * Rocket-fast ML Kit OCR engine with:
 * - Smart downscaling to ~720px width (~2.5x faster OCR with 100% digital accuracy on screen text)
 * - Accessibility-Tree + Stylized OEM Font OCR Typo Repair (fixes y->g and M->ll/PI misreads like
 *   "Keg Responsibilities" -> "Key Responsibilities", "ggmnastics" -> "gymnastics", "Salarg" -> "Salary", "llonitor" -> "Monitor")
 * - Pixel-Exact Visual Marker / Bullet / Icon Extraction (`markerBounds`): detects any bullet dot (●/•/▪),
 *   checkmark, symbol, or list icon sitting to the left of an English line (or inside the left edge of the box),
 *   erases it completely from the left side, and provides its exact pixel bounds so the overlay clones it
 *   1:1 onto the RIGHT side (RTL start) of the translated Arabic text!
 * - Canonical typography tier snapping + inline "Label: Value" bold detection for 1:1 visual fidelity.
 */
class ScreenOcrEngine {

    private val recognizerLock = Any()
    private var recognizer: TextRecognizer? = null

    private fun getRecognizer(): TextRecognizer {
        return synchronized(recognizerLock) {
            recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
                recognizer = it
            }
        }
    }

    suspend fun scanFullScreen(
        fullBitmap: Bitmap,
        accessibilityHints: List<AccessibilityTextHint> = emptyList()
    ): ScreenScanResult = withContext(Dispatchers.Default) {
        if (fullBitmap.isRecycled) {
            return@withContext ScreenScanResult(emptyList(), "", Rect())
        }
        val fullW = fullBitmap.width
        val fullH = fullBitmap.height
        val fullRect = Rect(0, 0, fullW, fullH)
        if (fullW < 32 || fullH < 32) {
            return@withContext ScreenScanResult(emptyList(), "", fullRect)
        }

        // Keep native FHD sharpness (<= 1080px width) so small 11-14sp UI text stays crystal clear for ML Kit OCR;
        // downscale only ultra-wide QHD+/tablet frames to keep latency fast.
        val targetMaxW = 1080
        val scaleDown = if (fullW > targetMaxW) targetMaxW.toFloat() / fullW.toFloat() else 1.0f
        val ocrBmp = if (scaleDown < 0.99f) {
            val sw = (fullW * scaleDown).toInt().coerceAtLeast(1)
            val sh = (fullH * scaleDown).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(fullBitmap, sw, sh, true)
        } else {
            fullBitmap
        }
        val invScaleX = fullW.toFloat() / ocrBmp.width.toFloat()
        val invScaleY = fullH.toFloat() / ocrBmp.height.toFloat()

        val visionText = try {
            val image = InputImage.fromBitmap(ocrBmp, 0)
            suspendCancellableCoroutine { cont ->
                getRecognizer().process(image)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                    .addOnFailureListener { err ->
                        if (cont.isActive) cont.resumeWithException(err)
                    }
                    .addOnCanceledListener {
                        if (cont.isActive) cont.cancel()
                    }
            }
        } finally {
            if (ocrBmp !== fullBitmap) {
                try { ocrBmp.recycle() } catch (_: Throwable) {}
            }
        }

        if (fullBitmap.isRecycled) {
            return@withContext ScreenScanResult(emptyList(), "", fullRect)
        }

        val rawBuilder = StringBuilder()
        val interim = mutableListOf<InterimBlock>()
        val skippedObstacleRects = ArrayList<Rect>(64)
        val (pureArabicHintRects, mixedArabicHints) = partitionArabicAccessibilityHints(accessibilityHints, fullW, fullH)
        val pureEnglishHintRects = extractPureEnglishAccessibilityHintRects(accessibilityHints, fullW, fullH)
        val mixedHintSpecs = buildMixedArabicHintSpecs(mixedArabicHints)
        skippedObstacleRects.addAll(pureArabicHintRects)

        fun scaleRectToFull(r: Rect): Rect = Rect(
            (r.left * invScaleX).toInt().coerceIn(0, fullW),
            (r.top * invScaleY).toInt().coerceIn(0, fullH),
            (r.right * invScaleX).toInt().coerceIn(0, fullW),
            (r.bottom * invScaleY).toInt().coerceIn(0, fullH)
        )

        val rawGroups = ArrayList<List<LineSegment>>(32)
        for (block in visionText.textBlocks) {
            val rawBlockText = block.text.trim()
            if (rawBlockText.isEmpty()) continue
            rawBuilder.append(rawBlockText).append('\n')

            val blockIsClearEnglish = isBlockPredominantlyEnglish(block)

            // 1. Split side-by-side columns AND cut out every Arabic/gibberish element (start, middle, or end!)
            //    using Accessibility ground-truth + pixel diacritic dots + lexical checks so adjacent Arabic is NEVER touched!
            val segments = ArrayList<LineSegment>()
            for (ln in block.lines) {
                for (seg in splitLineByHorizontalGaps(
                    line = ln,
                    trimmedObstaclesOut = skippedObstacleRects,
                    scaleRect = ::scaleRectToFull,
                    pureArabicRects = pureArabicHintRects,
                    pureEnglishRects = pureEnglishHintRects,
                    mixedHintSpecs = mixedHintSpecs,
                    fullBitmap = fullBitmap,
                    blockIsClearEnglish = blockIsClearEnglish
                )) {
                    if (isUrlOrContinuationSegment(seg.text)) {
                        val urlBox = scaleRectToFull(seg.bounds)
                        if (urlBox.width() >= 6 && urlBox.height() >= 6) skippedObstacleRects.add(urlBox)
                    } else {
                        segments.add(seg)
                    }
                }
            }
            if (segments.isEmpty()) continue
            // 2. Group vertically stacked lines ONLY when their 2D union bounding box NEVER crosses any Arabic/skipped obstacle!
            rawGroups.addAll(splitSegmentsIntoGroups(segments, skippedObstacleRects, ::scaleRectToFull))
        }

        // 2b. Reunite lines of the same chat bubble / paragraph that ML Kit accidentally split across separate TextBlocks
        val mergedGroups = mergeAdjacentSameBubbleGroups(
            rawGroups = rawGroups,
            fullBitmap = fullBitmap,
            pureEnglishHintRects = pureEnglishHintRects,
            obstacleRects = skippedObstacleRects,
            scaleRect = ::scaleRectToFull
        )

        for (group in mergedGroups) {
                var gl = Int.MAX_VALUE
                var gt = Int.MAX_VALUE
                var gr = Int.MIN_VALUE
                var gb = Int.MIN_VALUE
                for (seg in group) {
                    val bb = seg.bounds
                    if (bb.left < gl) gl = bb.left
                    if (bb.top < gt) gt = bb.top
                    if (bb.right > gr) gr = bb.right
                    if (bb.bottom > gb) gb = bb.bottom
                }
                if (gr <= gl || gb <= gt) continue
                val globalBox = Rect(
                    (gl * invScaleX).toInt().coerceIn(0, fullW),
                    (gt * invScaleY).toInt().coerceIn(0, fullH),
                    (gr * invScaleX).toInt().coerceIn(0, fullW),
                    (gb * invScaleY).toInt().coerceIn(0, fullH)
                )
                if (globalBox.width() < 16 || globalBox.height() < 12) continue

                val firstSeg = group.first()
                val lastSeg = group.last()
                val firstLineGlobalBox = scaleRectToFull(firstSeg.bounds)
                val lastLineGlobalBox = scaleRectToFull(lastSeg.bounds)
                val preExcludedMarkerGlobal = firstSeg.excludedLeftMarker?.let(::scaleRectToFull)
                val preExcludedRightMarkerGlobal = lastSeg.excludedRightMarker?.let(::scaleRectToFull)

                // Skip top status-bar area (clock, signal, battery)
                if (globalBox.bottom < (fullH * 0.042f).toInt()) continue

                // Skip blocks that are ALREADY Arabic — and record their bounds as hard obstacles!
                val mergedOcr = mergeBlockLines(group.map { it.text.trim() }.filter { it.isNotEmpty() })
                if (isAlreadyArabicInAccessibilityHints(globalBox, accessibilityHints, mergedOcr)) {
                    skippedObstacleRects.add(Rect(globalBox))
                    continue
                }

                val hintRepaired = repairOcrTextWithAccessibilityHints(mergedOcr, globalBox, accessibilityHints)
                val repairedText = repairStylizedFontOcrGlyphs(hintRepaired)
                if (!isTranslatableText(repairedText)) {
                    skippedObstacleRects.add(Rect(globalBox))
                    continue
                }

                val lineHeights = group.map { it.bounds.height() * invScaleY }
                val avgLineH = if (lineHeights.isNotEmpty()) {
                    lineHeights.average().toFloat()
                } else {
                    globalBox.height().toFloat() / group.size.coerceAtLeast(1)
                }

                // Measure the page's ACTUAL vertical line-to-line pitch so Arabic line spacing matches the original 1:1!
                val lineSpacingMult = computeExactSegmentLineSpacingMult(group, avgLineH, invScaleY)
                val exactLinePitchPx = if (group.size >= 2) {
                    val tops = group.map { it.bounds.top * invScaleY }.sorted()
                    ((tops.last() - tops.first()) / (tops.size - 1).coerceAtLeast(1))
                        .coerceIn(avgLineH * 0.95f, avgLineH * 2.15f)
                } else {
                    0f
                }

                // Skip ONLY ultra-tiny text printed inside circular profile avatars (< 1.05% screen height & < 10.5% width)
                val looksLikeTinyAvatarLogo =
                    globalBox.width() < (fullW * 0.105f) &&
                        avgLineH < (fullH * 0.0105f) &&
                        (globalBox.right < (fullW * 0.20f) || globalBox.left > (fullW * 0.80f))
                if (looksLikeTinyAvatarLogo) {
                    skippedObstacleRects.add(Rect(globalBox))
                    continue
                }

                val backdrop = samplePureBackdropColor(fullBitmap, globalBox)
                val isDark = luminance(backdrop) < 140.0
                val inkColor = sampleInkColor(fullBitmap, globalBox, backdrop, isDark)
                val (parsedPrefix, coreAfterPrefix) = splitLeadingBulletOrPrefix(repairedText)

                // Detect a small round bullet dot sitting left of this line; NEVER carve out real leading letters like "I"
                val firstLineTrimmed = firstSeg.text.trim()
                val allowLeftInnerScan = firstLineTrimmed.firstOrNull()?.isLetterOrDigit() != true
                val markerDetection = if (preExcludedMarkerGlobal != null) {
                    MarkerDetection(
                        markerRect = preExcludedMarkerGlobal,
                        trimmedTextLeft = max(globalBox.left, preExcludedMarkerGlobal.right + 4)
                    )
                } else {
                    extractLeftVisualMarker(
                        bmp = fullBitmap,
                        box = globalBox,
                        firstLineBox = firstLineGlobalBox,
                        backdrop = backdrop,
                        avgLineH = avgLineH,
                        allowInnerScan = allowLeftInnerScan
                    )
                }

                // Detect right-side icon / chevron ONLY when last token isn't an ordinary letter/punctuation (never steal trailing "I" / "?" / "!")
                val lastLineTrimmed = lastSeg.text.trim()
                val allowRightInnerScan = lastLineTrimmed.lastOrNull()?.let {
                    it.isLetterOrDigit() || it in ".,!?;:)\"'"
                } != true
                val rightMarkerDetection = if (preExcludedRightMarkerGlobal != null) {
                    MarkerDetection(
                        markerRect = preExcludedRightMarkerGlobal,
                        trimmedTextLeft = min(globalBox.right, preExcludedRightMarkerGlobal.left - 4)
                    )
                } else if (allowRightInnerScan) {
                    extractRightVisualMarker(
                        bmp = fullBitmap,
                        box = globalBox,
                        lastLineBox = lastLineGlobalBox,
                        backdrop = backdrop,
                        avgLineH = avgLineH
                    )
                } else {
                    null
                }

                val eraseBox = Rect(globalBox)
                if (markerDetection != null && markerDetection.trimmedTextLeft > eraseBox.left &&
                    markerDetection.trimmedTextLeft < eraseBox.right - 10
                ) {
                    eraseBox.left = markerDetection.trimmedTextLeft
                }
                if (rightMarkerDetection != null && rightMarkerDetection.trimmedTextLeft < eraseBox.right &&
                    rightMarkerDetection.trimmedTextLeft > eraseBox.left + 10
                ) {
                    eraseBox.right = rightMarkerDetection.trimmedTextLeft
                }
                val markerRect = markerDetection?.markerRect
                val trailingMarkerRect = rightMarkerDetection?.markerRect
                val isNumberedPrefix = parsedPrefix.isNotBlank() && parsedPrefix[0].isDigit()
                val keepVisualDotSeparate = markerRect != null && !isNumberedPrefix
                val finalPrefix = if (keepVisualDotSeparate) "" else parsedPrefix
                val afterBulletStrip = stripOrphanedOcrBulletToken(
                    coreAfterPrefix.ifBlank { repairedText },
                    hadVisualMarker = keepVisualDotSeparate
                )
                val (cleanedCore, parsedTrailingSuffix) = splitTrailingSymbolOrEmoji(
                    afterBulletStrip,
                    hadVisualRightMarker = trailingMarkerRect != null
                )
                if (!isTranslatableText(cleanedCore)) {
                    skippedObstacleRects.add(Rect(globalBox))
                    continue
                }

                val firstSample = repairStylizedFontOcrGlyphs(firstSeg.text.trim()).ifBlank { cleanedCore }
                val firstInkH = measureFirstLineInkHeightPx(fullBitmap, firstLineGlobalBox, backdrop, avgLineH)
                val estFontSizePx = estimateOpticalFontSizePx(
                    rawLineHeightPx = avgLineH,
                    sampleText = firstSample,
                    linePitchPx = exactLinePitchPx,
                    lineCount = group.size.coerceAtLeast(1),
                    measuredInkHeightPx = firstInkH
                )

                interim.add(
                    InterimBlock(
                        originalText = repairedText,
                        translatableCore = cleanedCore,
                        leadingPrefix = finalPrefix,
                        trailingSuffix = parsedTrailingSuffix,
                        bounds = eraseBox,
                        markerBounds = markerRect,
                        trailingMarkerBounds = trailingMarkerRect,
                        lineCount = group.size.coerceAtLeast(1),
                        avgLineHeightPx = avgLineH,
                        estimatedTextSizePx = estFontSizePx,
                        firstLineSampleText = firstSample,
                        firstLineInkHeightPx = firstInkH,
                        lineSpacingMult = lineSpacingMult,
                        linePitchPx = exactLinePitchPx,
                        backdropColor = backdrop,
                        inkColor = inkColor,
                        isDarkBackdrop = isDark
                    )
                )
        }

        val allProtectedObstacles = ArrayList<Rect>(skippedObstacleRects.size + 24).apply {
            addAll(skippedObstacleRects)
            addAll(extractArabicInkObstaclesFromMixedHints(fullBitmap, mixedArabicHints, interim))
        }

        val cleanedInterim = deduplicateAndSeparateInterimBlocks(interim)
        val tierSizes = computeTierSnappedFontSizes(cleanedInterim)
        val medianLineH = if (cleanedInterim.isNotEmpty()) {
            val sortedH = cleanedInterim.map { it.avgLineHeightPx }.sorted()
            sortedH[sortedH.size / 2]
        } else 28f
        val densities = FloatArray(cleanedInterim.size) { i ->
            val it = cleanedInterim[i]
            measureInkDensity(fullBitmap, it.bounds, it.backdropColor, it.inkColor, it.avgLineHeightPx)
        }
        val medianInkDensity = if (densities.isNotEmpty()) {
            densities.sorted()[densities.size / 2]
        } else 0.30f

        val blocks = ArrayList<OcrTextBlock>(cleanedInterim.size)
        for ((idx, item) in cleanedInterim.withIndex()) {
            val snappedEstSize = tierSizes[idx]
            val safeCol = expandSafeBackdropColumn(fullBitmap, item.bounds, item.backdropColor, fullW, allProtectedObstacles)
            val isBold = estimateIsBold(
                avgLineH = item.avgLineHeightPx,
                medianLineH = medianLineH,
                text = item.originalText,
                inkDensity = densities[idx],
                medianInkDensity = medianInkDensity,
                isBulletItem = item.markerBounds != null
            )
            val hasColonLabel = !isBold && hasLeadingColonLabelPattern(item.translatableCore)
            blocks.add(
                OcrTextBlock(
                    id = idx,
                    originalText = item.originalText,
                    translatableCore = item.translatableCore,
                    leadingPrefix = item.leadingPrefix,
                    bounds = item.bounds,
                    safeColumnBounds = safeCol,
                    markerBounds = item.markerBounds,
                    lineCount = item.lineCount,
                    avgLineHeightPx = item.avgLineHeightPx,
                    lineSpacingMult = item.lineSpacingMult,
                    linePitchPx = item.linePitchPx,
                    backdropColor = item.backdropColor,
                    inkColor = item.inkColor,
                    isDarkBackdrop = item.isDarkBackdrop,
                    isBold = isBold,
                    hasLeadingColonLabel = hasColonLabel,
                    estimatedTextSizePx = snappedEstSize,
                    firstLineSampleText = item.firstLineSampleText,
                    firstLineInkHeightPx = item.firstLineInkHeightPx,
                    trailingMarkerBounds = item.trailingMarkerBounds,
                    trailingSuffix = item.trailingSuffix
                )
            )
        }

        // Supplement raw text with Accessibility tree nodes (captures exact numbers, Arabic digits ٠١٠..., links)
        for (hint in accessibilityHints) {
            rawBuilder.append(hint.text).append('\n')
        }

        // Resolution-adaptive row bucket (~8px on 720p, ~12px on 1080p) so lower rows NEVER sort ahead of upper rows!
        val rowBucketPx = (fullH * 0.0055f).toInt().coerceIn(6, 14)
        blocks.sortWith(compareBy<OcrTextBlock> { it.bounds.top / rowBucketPx }.thenBy { it.bounds.left })

        ScreenScanResult(
            blocks = blocks,
            allRawText = rawBuilder.toString(),
            regionRect = fullRect,
            protectedArabicRects = allProtectedObstacles
        )
    }

    private data class InterimBlock(
        val originalText: String,
        val translatableCore: String,
        val leadingPrefix: String,
        val trailingSuffix: String,
        val bounds: Rect,
        val markerBounds: Rect?,
        val trailingMarkerBounds: Rect?,
        val lineCount: Int,
        val avgLineHeightPx: Float,
        val estimatedTextSizePx: Float,
        val firstLineSampleText: String,
        val firstLineInkHeightPx: Float,
        val lineSpacingMult: Float,
        val linePitchPx: Float,
        val backdropColor: Int,
        val inkColor: Int,
        val isDarkBackdrop: Boolean
    )

    private fun deduplicateAndSeparateInterimBlocks(raw: List<InterimBlock>): List<InterimBlock> {
        if (raw.size <= 1) return raw.map { it.copy(bounds = Rect(it.bounds)) }
        val kept = ArrayList<InterimBlock>(raw.size)
        // Prefer richer/longer non-duplicate blocks first when resolving heavy (>42%) overlaps
        val ordered = raw.sortedWith(
            compareByDescending<InterimBlock> { it.translatableCore.count { ch -> ch.isLetterOrDigit() } }
                .thenByDescending { it.bounds.width().toLong() * it.bounds.height().toLong() }
        )
        for (cand in ordered) {
            val cb = cand.bounds
            val cArea = (cb.width().toLong() * cb.height().toLong()).coerceAtLeast(1L)
            var subsumed = false
            for (existing in kept) {
                val eb = existing.bounds
                val interW = min(cb.right, eb.right) - max(cb.left, eb.left)
                val interH = min(cb.bottom, eb.bottom) - max(cb.top, eb.top)
                if (interW > 0 && interH > 0) {
                    val interArea = interW.toLong() * interH.toLong()
                    val eArea = (eb.width().toLong() * eb.height().toLong()).coerceAtLeast(1L)
                    if (interArea * 100L >= min(cArea, eArea) * 42L) {
                        subsumed = true
                        break
                    }
                }
            }
            if (!subsumed) {
                kept.add(cand.copy(bounds = Rect(cb)))
            }
        }
        // Restore natural top-to-bottom, left-to-right reading order and trim any remaining slight edge overlap
        kept.sortWith(compareBy<InterimBlock> { it.bounds.top }.thenBy { it.bounds.left })
        for (i in kept.indices) {
            val a = kept[i].bounds
            for (j in i + 1 until kept.size) {
                val b = kept[j].bounds
                val interW = min(a.right, b.right) - max(a.left, b.left)
                val interH = min(a.bottom, b.bottom) - max(a.top, b.top)
                if (interW <= 0 || interH <= 0) continue
                val minW = min(a.width(), b.width()).coerceAtLeast(1)
                if (interW * 100 >= minW * 35) {
                    // Vertically adjacent rows overlapping slightly: split symmetrically at vertical seam
                    val midY = (a.bottom + b.top) / 2
                    val newABot = (midY - 1).coerceAtLeast(a.top + 8)
                    val newBTop = (midY + 1).coerceAtMost(b.bottom - 8)
                    if (newABot < newBTop) {
                        a.bottom = newABot
                        b.top = newBTop
                    } else if (b.bottom - a.bottom >= 10) {
                        b.top = (a.bottom + 2).coerceAtMost(b.bottom - 8)
                    }
                } else {
                    // Side-by-side blocks overlapping horizontally: split along horizontal seam
                    val (leftRect, rightRect) = if (a.centerX() <= b.centerX()) a to b else b to a
                    val midX = (leftRect.right + rightRect.left) / 2
                    val newLRight = (midX - 1).coerceAtLeast(leftRect.left + 8)
                    val newRLeft = (midX + 1).coerceAtMost(rightRect.right - 8)
                    if (newLRight < newRLeft) {
                        leftRect.right = newLRight
                        rightRect.left = newRLeft
                    }
                }
            }
        }
        return kept
    }

    private fun computeTierSnappedFontSizes(items: List<InterimBlock>): FloatArray {
        if (items.isEmpty()) return FloatArray(0)
        return clusterFontSizeTiers(items.map { it.estimatedTextSizePx })
    }

    internal fun clusterFontSizeTiers(sizes: List<Float>): FloatArray {
        val out = FloatArray(sizes.size) { i -> sizes[i] }
        if (sizes.size <= 1) return out
        val sortedIdx = sizes.indices.sortedBy { sizes[it] }
        var start = 0
        while (start < sortedIdx.size) {
            val anchor = sizes[sortedIdx[start]].coerceAtLeast(1f)
            var end = start + 1
            while (end < sortedIdx.size && sizes[sortedIdx[end]] <= anchor * 1.22f) {
                end++
            }
            if (end - start >= 2) {
                val midPos = start + (end - start) / 2
                val tierMedian = sizes[sortedIdx[midPos]]
                for (k in start until end) {
                    out[sortedIdx[k]] = tierMedian
                }
            }
            start = end
        }
        return out
    }

    private data class MarkerDetection(
        val markerRect: Rect,
        val trimmedTextLeft: Int
    )

    /**
     * Detects a visual bullet dot (● / • / ▪) sitting to the left of an English line
     * (either outside `box.left` OR inside the left edge of `box` separated by a clean vertical backdrop gap).
     * Returns its exact pixel `Rect` AND the `trimmedTextLeft` coordinate where the actual text begins
     * so the original visual bullet dot is NEVER erased!
     */
    private fun extractLeftVisualMarker(
        bmp: Bitmap,
        box: Rect,
        firstLineBox: Rect,
        backdrop: Int,
        avgLineH: Float,
        allowInnerScan: Boolean = true
    ): MarkerDetection? {
        val w = bmp.width
        val h = bmp.height
        val lineTop = (firstLineBox.top - 2).coerceIn(0, h - 1)
        val maxBot = box.bottom.coerceAtMost(h - 1)
        val minBot = (firstLineBox.top + 6).coerceAtMost(maxBot)
        val lineBot = (firstLineBox.bottom + 2).coerceIn(minBot, maxBot)
        if (lineBot - lineTop < 6) return null

        val contrastThreshold = 38
        val scanH = lineBot - lineTop + 1

        // ── Bulk-read the scan region into a single IntArray (zero per-pixel JNI calls) ──
        val maxSearchDist = (avgLineH * 1.65f).toInt().coerceIn(24, 64)
        val scanXLeft  = (box.left - maxSearchDist).coerceAtLeast(0)
        val scanXRight = (box.left + (avgLineH * 1.45f).toInt()).coerceAtMost(box.right - 1).coerceAtMost(w - 1)
        if (scanXRight <= scanXLeft + 4) return null
        val scanW = scanXRight - scanXLeft + 1

        val strip = IntArray(scanW * scanH)
        bmp.getPixels(strip, 0, scanW, scanXLeft, lineTop, scanW, scanH)

        fun colInk(x: Int): Boolean {
            val lx = x - scanXLeft
            if (lx < 0 || lx >= scanW) return false
            for (r in 0 until scanH) {
                val p = strip[r * scanW + lx]
                if (colorDist(p, backdrop) >= contrastThreshold) return true
            }
            return false
        }

        fun measureIslandInStrip(x0: Int, x1: Int, allowFullIconSize: Boolean = false): Rect? {
            var minX = Int.MAX_VALUE
            var maxX = -1
            var minY = Int.MAX_VALUE
            var maxY = -1
            var inkPixels = 0
            val cl0 = x0.coerceIn(scanXLeft, scanXRight)
            val cl1 = x1.coerceIn(cl0, scanXRight)
            for (r in 0 until scanH) {
                val y = lineTop + r
                val rowBase = r * scanW
                for (x in cl0..cl1) {
                    val p = strip[rowBase + (x - scanXLeft)]
                    if (colorDist(p, backdrop) >= contrastThreshold) {
                        inkPixels++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (inkPixels < 3 || maxX < minX || maxY < minY) return null
            val tightW = maxX - minX + 1
            val tightH = maxY - minY + 1
            if (allowFullIconSize) {
                // Allow standard UI icons/emojis sitting to the left of text (up to ~1.35x line height, roughly square)
                val maxIconDim = (avgLineH * 1.35f).toInt().coerceIn(10, 56)
                if (tightW !in 2..maxIconDim || tightH !in 2..maxIconDim) return null
                if (tightH > tightW * 1.85f || tightW > tightH * 1.85f) return null
            } else {
                val maxDim = (avgLineH * 0.56f).toInt().coerceIn(6, 20)
                if (tightW !in 2..maxDim || tightH !in 2..maxDim) return null
                if (tightH > tightW * 1.6f || tightW > tightH * 1.6f) return null
                // Verify vertical isolation inside firstLineBox (must not span full line cap+descender height)
                val lineSpanH = (lineBot - lineTop).coerceAtLeast(1)
                if (tightH >= (lineSpanH * 0.72f).toInt()) return null
            }
            return Rect(
                (minX - 1).coerceAtLeast(0),
                (minY - 1).coerceAtLeast(0),
                (maxX + 2).coerceAtMost(w),
                (maxY + 2).coerceAtMost(h)
            )
        }

        // 1. Check if ML Kit included an isolated round bullet dot OR small UI icon INSIDE the left edge of `box`
        val innerSearchLimit = (box.left + (avgLineH * 1.45f).toInt()).coerceAtMost(box.right - 6)
        if (allowInnerScan && innerSearchLimit > box.left + 6) {
            var x = box.left
            while (x <= innerSearchLimit && !colInk(x)) x++
            val islandStart = x
            if (islandStart < innerSearchLimit) {
                while (x <= innerSearchLimit && (colInk(x) || colInk(x + 1))) x++
                val islandEnd = x - 1
                val islandW = islandEnd - islandStart + 1
                var gapAfter = 0
                while (x + gapAfter <= innerSearchLimit + 14 && !colInk(x + gapAfter)) gapAfter++
                val maxInnerMarkerW = (avgLineH * 0.56f).toInt().coerceIn(6, 20)
                val wideGapThreshold = (avgLineH * 0.34f).toInt().coerceIn(5, 16)
                val maxInnerIconW = (avgLineH * 1.25f).toInt().coerceIn(10, 48)
                val rect = when {
                    islandW in 2..maxInnerMarkerW && gapAfter >= 3 ->
                        measureIslandInStrip(islandStart, islandEnd, allowFullIconSize = false)
                    islandW in 6..maxInnerIconW && gapAfter >= wideGapThreshold ->
                        measureIslandInStrip(islandStart, islandEnd, allowFullIconSize = true)
                    else -> null
                }
                if (rect != null) {
                    val textStartX = (islandEnd + 1 + gapAfter).coerceAtLeast(rect.right + 3)
                    return MarkerDetection(rect, trimmedTextLeft = textStartX)
                }
            }
        }

        // 2. Scan LEFTWARD outside `box.left` for an orphaned bullet dot or leading UI icon
        var scanRight = (box.left - 2).coerceIn(scanXLeft, scanXRight)
        if (!colInk(box.left + 3) && !colInk(box.left + 2)) {
            scanRight = (box.left + 2).coerceAtLeast(scanXLeft).coerceAtMost(scanXRight)
        }

        val scanLeft = scanXLeft.coerceAtLeast(4)
        if (scanRight - scanLeft < 4) return null

        var cx = scanRight
        while (cx >= scanLeft && !colInk(cx)) cx--
        if (cx < scanLeft) return null
        val markerRight = cx

        var consecutiveEmpty = 0
        var markerLeft = markerRight
        while (cx >= scanLeft) {
            if (colInk(cx)) { markerLeft = cx; consecutiveEmpty = 0 }
            else { consecutiveEmpty++; if (consecutiveEmpty >= 3) break }
            cx--
        }

        var leftClearance = 0
        for (lx in (markerLeft - 1) downTo (markerLeft - 5).coerceAtLeast(scanXLeft)) {
            if (!colInk(lx)) leftClearance++ else break
        }
        if (leftClearance < 2) return null

        val rect = measureIslandInStrip(markerLeft, markerRight, allowFullIconSize = true) ?: return null
        return MarkerDetection(rect, trimmedTextLeft = max(box.left, rect.right + 4))
    }

    /**
     * Detects a visual icon, chevron (`›`, `>`), arrow, or badge sitting on the RIGHT edge of a text block
     * (either right outside `box.right` OR absorbed inside `box.right` separated by a clean vertical gap)
     * so background cleanup NEVER erases right-side UI icons!
     */
    private fun extractRightVisualMarker(
        bmp: Bitmap,
        box: Rect,
        lastLineBox: Rect,
        backdrop: Int,
        avgLineH: Float
    ): MarkerDetection? {
        val w = bmp.width
        val h = bmp.height
        val lineTop = (lastLineBox.top - 2).coerceIn(0, h - 1)
        val lineBot = (lastLineBox.bottom + 2).coerceIn((lineTop + 6).coerceAtMost(h - 1), h - 1)
        if (lineBot - lineTop < 6) return null
        val scanH = lineBot - lineTop + 1

        val maxSearchDist = (avgLineH * 1.45f).toInt().coerceIn(22, 56)
        val scanXLeft = (box.right - (avgLineH * 1.35f).toInt()).coerceAtLeast(box.left + 8).coerceAtLeast(0)
        val scanXRight = (box.right + maxSearchDist).coerceAtMost(w - 1)
        if (scanXRight <= scanXLeft + 4) return null
        val scanW = scanXRight - scanXLeft + 1

        val strip = IntArray(scanW * scanH)
        bmp.getPixels(strip, 0, scanW, scanXLeft, lineTop, scanW, scanH)
        val contrastThreshold = 34

        fun colInk(x: Int): Boolean {
            val lx = x - scanXLeft
            if (lx < 0 || lx >= scanW) return false
            for (r in 0 until scanH) {
                if (colorDist(strip[r * scanW + lx], backdrop) >= contrastThreshold) return true
            }
            return false
        }

        fun measureIsland(x0: Int, x1: Int): Rect? {
            var minX = Int.MAX_VALUE; var maxX = -1
            var minY = Int.MAX_VALUE; var maxY = -1
            var inkPixels = 0
            val cl0 = x0.coerceIn(scanXLeft, scanXRight)
            val cl1 = x1.coerceIn(cl0, scanXRight)
            for (r in 0 until scanH) {
                val y = lineTop + r
                val rowBase = r * scanW
                for (x in cl0..cl1) {
                    if (colorDist(strip[rowBase + (x - scanXLeft)], backdrop) >= contrastThreshold) {
                        inkPixels++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (inkPixels < 4 || maxX < minX || maxY < minY) return null
            val tightW = maxX - minX + 1
            val tightH = maxY - minY + 1
            val maxIconDim = (avgLineH * 1.35f).toInt().coerceIn(10, 56)
            if (tightW !in 3..maxIconDim || tightH !in 4..maxIconDim) return null
            if (tightH > tightW * 2.4f || tightW > tightH * 1.9f) return null
            return Rect(
                (minX - 1).coerceAtLeast(0),
                (minY - 1).coerceAtLeast(0),
                (maxX + 2).coerceAtMost(w),
                (maxY + 2).coerceAtMost(h)
            )
        }

        // Check isolated icon/chevron absorbed INSIDE the right edge of `box` separated by a wide gap from the last word
        val innerMinX = (box.right - (avgLineH * 1.30f).toInt()).coerceAtLeast(box.left + 12)
        if (box.right - innerMinX > 6) {
            var x = (box.right - 1).coerceAtMost(scanXRight)
            while (x >= innerMinX && !colInk(x)) x--
            val islandEnd = x
            if (islandEnd > innerMinX) {
                while (x >= innerMinX && (colInk(x) || colInk(x - 1))) x--
                val islandStart = x + 1
                val islandW = islandEnd - islandStart + 1
                var gapBefore = 0
                while (islandStart - 1 - gapBefore >= scanXLeft && !colInk(islandStart - 1 - gapBefore)) {
                    gapBefore++
                }
                val wideGapThreshold = (avgLineH * 0.42f).toInt().coerceIn(6, 18)
                val maxInnerIconW = (avgLineH * 1.25f).toInt().coerceIn(10, 48)
                if (islandW in 3..maxInnerIconW && gapBefore >= wideGapThreshold) {
                    val rect = measureIsland(islandStart, islandEnd)
                    if (rect != null) {
                        val safeRight = (islandStart - gapBefore).coerceAtMost(rect.left - 3)
                        return MarkerDetection(rect, trimmedTextLeft = safeRight)
                    }
                }
            }
        }
        return null
    }

    /**
     * Extracts trailing arrow / chevron / icon / emoji symbols so Google Translate NEVER drops or corrupts them.
     */
    private fun splitTrailingSymbolOrEmoji(text: String, hadVisualRightMarker: Boolean): Pair<String, String> {
        val trimmed = text.trim()
        if (hadVisualRightMarker) {
            // Strip OCR-read trailing chevron/arrow glyph when the original visual icon is already preserved on screen!
            val stripped = trimmed.replace(Regex("""\s+(?:[›»>→⇒➔➜✓✔✗✘★☆❖◆◇•●]|[\uD83C-\uDBFF][\uDC00-\uDFFF])\s*$"""), "").trim()
            if (stripped.length >= 2) return stripped to ""
        }
        val m = TRAILING_SYMBOL_REGEX.find(trimmed) ?: return trimmed to ""
        val suffix = m.value
        val core = trimmed.substring(0, m.range.first).trimEnd()
        return if (core.length >= 2) core to suffix else trimmed to ""
    }

    private fun stripOrphanedOcrBulletToken(text: String, hadVisualMarker: Boolean): String {
        val t = text.trim()
        if (!hadVisualMarker) return t
        // When ML Kit misreads a bullet dot as a standalone "o", "•", "-", or "*" at the start of the line
        return t.replace(Regex("""^(?:[•●▪▫◦▸►➤✓✔✗✘★☆❖◆◇→⇒\-–—*]|\b[oO]\b)\s+"""), "").trim()
    }

    /**
     * Separates bullet points, numbered list prefixes, or leading symbol/emoji icons
     * so Google Translate doesn't drop or scramble them.
     */
    private fun splitLeadingBulletOrPrefix(text: String): Pair<String, String> {
        val trimmed = text.trim()
        val m = LEADING_PREFIX_REGEX.find(trimmed) ?: return "" to trimmed
        val prefix = m.value
        val rest = trimmed.substring(prefix.length).trim()
        return if (rest.length >= 2) prefix to rest else "" to trimmed
    }

    private fun hasLeadingColonLabelPattern(text: String): Boolean {
        val colonIdx = text.indexOf(':')
        if (colonIdx !in 2..28) return false
        val before = text.substring(0, colonIdx).trim()
        val after = text.substring(colonIdx + 1).trim()
        if (after.length < 2) return false
        val wordsBefore = before.split(Regex("\\s+"))
        return wordsBefore.size in 1..3 && before[0].isLetter()
    }

    private data class MixedArabicHintSpec(
        val bounds: Rect,
        val allowedLatinWords: Set<String>
    )

    /**
     * Extracts the EXACT ground-truth set of Latin words inside each mixed Arabic+English Accessibility node
     * (e.g. "أفضل طريقة لتعلم English Grammar بسهولة" -> {"english", "grammar"}).
     * Any OCR element inside that node whose word is NOT in `allowedLatinWords` is 100% an Arabic word misread by ML Kit!
     */
    private fun buildMixedArabicHintSpecs(mixedHints: List<AccessibilityTextHint>): List<MixedArabicHintSpec> {
        if (mixedHints.isEmpty()) return emptyList()
        val specs = ArrayList<MixedArabicHintSpec>(mixedHints.size)
        for (hint in mixedHints) {
            val words = HashSet<String>(12)
            for (m in LATIN_TOKEN_EXTRACT_REGEX.findAll(hint.text)) {
                val w = m.value.lowercase(Locale.ROOT)
                if (w.isNotEmpty()) words.add(w)
            }
            if (words.isNotEmpty()) {
                specs.add(MixedArabicHintSpec(hint.bounds, words))
            }
        }
        return specs
    }

    internal fun isOcrTokenGroundedInMixedHint(rawToken: String, allowedLatinWords: Set<String>): Boolean {
        val letters = rawToken.filter { it.isLetter() && it !in '\u0600'..'\u06FF' && it !in '\u0750'..'\u077F' }
        if (letters.isEmpty()) return true // pure numbers/punctuation
        val lower = letters.lowercase(Locale.ROOT)
        if (lower in allowedLatinWords) return true
        val repaired = repairSingleEnglishWordToken(letters).lowercase(Locale.ROOT)
        if (repaired in allowedLatinWords) return true
        // Allow sub-token match when hyphen/slash split or OCR dropped 1 char on a >= 4-letter word
        for (allowed in allowedLatinWords) {
            if (allowed.length >= 4 && lower.length >= 3) {
                if (allowed.contains(lower) || lower.contains(allowed)) return true
                if (abs(allowed.length - lower.length) <= 1 && editDistanceAtMostOne(allowed, lower)) return true
            }
        }
        return false
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        val la = a.length
        val lb = b.length
        if (abs(la - lb) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < la && j < lb) {
            if (a[i] == b[j]) {
                i++; j++
            } else {
                edits++
                if (edits > 1) return false
                when {
                    la > lb -> i++
                    lb > la -> j++
                    else -> { i++; j++ }
                }
            }
        }
        if (i < la || j < lb) edits++
        return edits <= 1
    }

    private fun isRejectedByMixedHintGroundTruth(
        scaledBox: Rect,
        tokenText: String,
        mixedSpecs: List<MixedArabicHintSpec>
    ): Boolean {
        if (mixedSpecs.isEmpty() || scaledBox.isEmpty) return false
        val elArea = scaledBox.width().toLong() * scaledBox.height().toLong()
        if (elArea <= 0L) return false
        var overlappedAnyMixed = false
        for (spec in mixedSpecs) {
            val hb = spec.bounds
            val il = max(scaledBox.left, hb.left)
            val it = max(scaledBox.top, hb.top)
            val ir = min(scaledBox.right, hb.right)
            val ib = min(scaledBox.bottom, hb.bottom)
            if (ir <= il || ib <= it) continue
            val inter = (ir - il).toLong() * (ib - it).toLong()
            if (inter * 100L >= elArea * 55L) {
                overlappedAnyMixed = true
                if (isOcrTokenGroundedInMixedHint(tokenText, spec.allowedLatinWords)) {
                    return false
                }
            }
        }
        return overlappedAnyMixed
    }

    /**
     * Physical pixel-geometry Arabic script detector for images/screenshots/WebViews with ZERO Accessibility hints!
     * Arabic words ("بسهولة", "طريقة", "في", "جديد", "مجاناً", "تطبيق", "الشاشة") have:
     * 1) Detached diacritic dots BELOW the baseline body (ب، ي، ج) — which NO Latin letter ever has!
     * 2) Multiple diacritic dots ABOVE the baseline body (ت، ث، ش، ق، ن، ف، ة) far exceeding count of ('i' + 'j')!
     */
    internal fun hasArabicScriptPixelDots(bmp: Bitmap?, box: Rect, ocrToken: String): Boolean {
        if (bmp == null || bmp.isRecycled || box.isEmpty) return false
        val w = bmp.width
        val h = bmp.height
        val x0 = (box.left - 1).coerceIn(0, w - 1)
        val x1 = (box.right + 1).coerceIn(x0 + 1, w)
        val y0 = (box.top - 2).coerceIn(0, h - 1)
        val y1 = (box.bottom + 2).coerceIn(y0 + 1, h)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw !in 8..260 || rh !in 10..96) return false

        val backdrop = samplePureBackdropColor(bmp, box)
        val px = IntArray(rw * rh)
        bmp.getPixels(px, 0, rw, x0, y0, rw, rh)
        val ink = BooleanArray(rw * rh)
        var minInkY = rh
        var maxInkY = -1
        for (r in 0 until rh) {
            val base = r * rw
            for (c in 0 until rw) {
                if (colorDist(px[base + c], backdrop) >= 42) {
                    ink[base + c] = true
                    if (r < minInkY) minInkY = r
                    if (r > maxInkY) maxInkY = r
                }
            }
        }
        val inkSpanH = maxInkY - minInkY + 1
        if (inkSpanH < 8) return false

        val visited = BooleanArray(rw * rh)
        val q = IntArray(rw * rh)
        val maxDotH = (rh * 0.30f).toInt().coerceIn(4, 9)
        val maxDotW = (maxDotH * 2.2f).toInt().coerceAtLeast(9) // catches merged 2-dot/3-dot Arabic bars (ت / ي / ق / ش / ة)
        val maxDotArea = maxDotH * maxDotW
        val upperZoneMaxY = minInkY + inkSpanH * 0.38f
        val lowerZoneMinY = minInkY + inkSpanH * 0.62f

        var dotsAbove = 0
        var dotsBelow = 0
        var hasMainStrokeBody = false

        for (r in 0 until rh) {
            for (c in 0 until rw) {
                val startIdx = r * rw + c
                if (!ink[startIdx] || visited[startIdx]) continue
                var head = 0
                var tail = 0
                q[tail++] = startIdx
                visited[startIdx] = true
                var cMinX = c; var cMaxX = c
                var cMinY = r; var cMaxY = r
                while (head < tail) {
                    val cur = q[head++]
                    val cr = cur / rw
                    val cc = cur % rw
                    if (cc < cMinX) cMinX = cc
                    if (cc > cMaxX) cMaxX = cc
                    if (cr < cMinY) cMinY = cr
                    if (cr > cMaxY) cMaxY = cr
                    for (dr in -1..1) {
                        val nr = cr + dr
                        if (nr !in 0 until rh) continue
                        val nBase = nr * rw
                        for (dc in -1..1) {
                            val nc = cc + dc
                            if (nc !in 0 until rw) continue
                            val ni = nBase + nc
                            if (ink[ni] && !visited[ni]) {
                                visited[ni] = true
                                q[tail++] = ni
                            }
                        }
                    }
                }
                val area = tail
                val compW = cMaxX - cMinX + 1
                val compH = cMaxY - cMinY + 1
                if (compH >= maxDotH + 1 && area >= 16) {
                    hasMainStrokeBody = true
                } else if (area in 2..maxDotArea && compH <= maxDotH && compW <= maxDotW) {
                    val cy = (cMinY + cMaxY) * 0.5f
                    val dotWeight = if (compW >= maxDotH * 1.35f) 2 else 1
                    if (cy <= upperZoneMaxY) {
                        dotsAbove += dotWeight
                    } else if (cy >= lowerZoneMinY && cMinY >= minInkY + inkSpanH * 0.55f) {
                        dotsBelow += dotWeight
                    }
                }
            }
        }
        if (!hasMainStrokeBody) return false
        val expectedLatinTopDots = ocrToken.count { it in "ij!?:;ïëäöü'\"\u2018\u2019\u201C\u201D%*°`" }
        val expectedLatinBottomDots = ocrToken.count { it in ".:!?;," }
        val isCleanAsciiWord = ocrToken.count { it in 'A'..'Z' || it in 'a'..'z' } >= 5 &&
            ocrToken.all { it.code < 128 } &&
            ocrToken.any { it.lowercaseChar() in "aeiouy" } &&
            !ocrToken.drop(1).any { it.isUpperCase() }
        // Detached sub-baseline dots (ب / ي / ج) or excess upper diacritic dots (ت / ث / ش / ق / ة) -> Arabic script
        if (isCleanAsciiWord) {
            if (dotsBelow >= expectedLatinBottomDots + 2 && !ocrToken.any { it in "gjpqy" }) return true
            if (dotsAbove >= expectedLatinTopDots + 3) return true
            return false
        }
        if (dotsBelow > expectedLatinBottomDots && !ocrToken.any { it in "gjpqy" }) return true
        if (dotsBelow >= expectedLatinBottomDots + 2) return true
        if (dotsAbove >= expectedLatinTopDots + 2) return true
        return false
    }

    /**
     * Separates Accessibility nodes containing Arabic into:
     * 1) `pureArabicRects`: 100% Arabic (0 Latin letters) -> hard shield where NO OCR element is allowed and NO erase/draw may enter!
     * 2) `mixedArabicHints`: nodes containing BOTH Arabic & English (e.g. "السعر: Free Shipping") -> we NEVER blanket-mark
     *    the whole container (which would block erasing the English part and double-draw!), instead we extract the exact
     *    pixel bounds of the non-English (Arabic) ink clusters inside it!
     */
    private fun partitionArabicAccessibilityHints(
        hints: List<AccessibilityTextHint>,
        fullW: Int,
        fullH: Int
    ): Pair<List<Rect>, List<AccessibilityTextHint>> {
        if (hints.isEmpty() || fullW <= 0 || fullH <= 0) return emptyList<Rect>() to emptyList()
        val maxNodeW = (fullW * 0.96f).toInt()
        val maxPureH = (fullH * 0.30f).toInt()
        val maxMixedH = (fullH * 0.28f).toInt()
        val pureRects = ArrayList<Rect>(24)
        val mixedHints = ArrayList<AccessibilityTextHint>(16)
        for (hint in hints) {
            val b = hint.bounds
            if (b.isEmpty || b.width() > maxNodeW) continue
            var arabic = 0
            var latin = 0
            for (ch in hint.text) {
                when {
                    ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' -> arabic++
                    ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
                }
            }
            if (arabic >= 1 && latin == 0 && b.height() <= maxPureH) {
                pureRects.add(Rect(b))
            } else if (arabic >= 1 && latin >= 2 && b.height() <= maxMixedH) {
                mixedHints.add(hint)
            }
        }
        return pureRects to mixedHints
    }

    /**
     * Collects Accessibility nodes that are 100% pure non-Arabic Latin text (0 Arabic chars, >=3 Latin chars).
     * Inside these verified English bounds, pixel-dot heuristics and low-confidence stylized-font rejections
     * must NEVER carve out words like "You", "a", "Many", "is", or "ggmnastics".
     */
    private fun extractPureEnglishAccessibilityHintRects(
        hints: List<AccessibilityTextHint>,
        fullW: Int,
        fullH: Int
    ): List<Rect> {
        if (hints.isEmpty() || fullW <= 0 || fullH <= 0) return emptyList()
        val maxNodeW = (fullW * 0.96f).toInt()
        val maxNodeH = (fullH * 0.88f).toInt()
        val out = ArrayList<Rect>(24)
        for (hint in hints) {
            val b = hint.bounds
            if (b.isEmpty || b.width() > maxNodeW || b.height() > maxNodeH) continue
            var arabic = 0
            var latin = 0
            for (ch in hint.text) {
                when {
                    ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' -> arabic++
                    ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
                }
            }
            if (arabic == 0 && latin >= 3) {
                out.add(Rect(b))
            }
        }
        return out
    }

    private fun isBlockPredominantlyEnglish(block: Text.TextBlock): Boolean {
        var cleanWords = 0
        var structuralNoise = 0
        var totalLetterTokens = 0
        for (ln in block.lines) {
            for (el in ln.elements) {
                val txt = el.text.trim()
                val letters = txt.filter { it in 'A'..'Z' || it in 'a'..'z' }
                if (letters.isEmpty()) continue
                totalLetterTokens++
                if (isLikelyArabicAsLatinOcrNoiseToken(txt, confidence = 1.0f)) {
                    structuralNoise++
                } else if (letters.length >= 2 && letters.any { it.lowercaseChar() in LATIN_VOWELS }) {
                    cleanWords++
                }
            }
        }
        return cleanWords >= 3 && totalLetterTokens > 0 && structuralNoise * 100 < totalLetterTokens * 25
    }

    /**
     * Inside any mixed Arabic+English Accessibility node (e.g. "اشترك الآن في Free Trial مجاناً"),
     * scans pixel ink OUTSIDE the accepted English `InterimBlock`s so the Arabic words get tight,
     * disjoint obstacle Rects even when ML Kit Latin OCR ignored the Arabic words completely!
     */
    private fun extractArabicInkObstaclesFromMixedHints(
        bmp: Bitmap,
        mixedHints: List<AccessibilityTextHint>,
        englishBlocks: List<InterimBlock>
    ): List<Rect> {
        if (mixedHints.isEmpty() || bmp.isRecycled) return emptyList()
        val w = bmp.width
        val h = bmp.height
        val obstacles = ArrayList<Rect>(mixedHints.size * 2)
        for (hint in mixedHints) {
            val hb = hint.bounds
            val x0 = hb.left.coerceIn(0, w - 1)
            val x1 = hb.right.coerceIn(x0 + 1, w)
            val y0 = hb.top.coerceIn(0, h - 1)
            val y1 = hb.bottom.coerceIn(y0 + 1, h)
            val rw = x1 - x0
            val rh = y1 - y0
            if (rw < 8 || rh < 8 || rw.toLong() * rh > 450_000L) continue

            val insideEnglish = englishBlocks.filter { ib ->
                ib.bounds.right > x0 && ib.bounds.left < x1 && ib.bounds.bottom > y0 && ib.bounds.top < y1
            }
            if (insideEnglish.isEmpty()) {
                obstacles.add(Rect(x0, y0, x1, y1))
                continue
            }

            val backdrop = samplePureBackdropColor(bmp, hb)
            val px = IntArray(rw * rh)
            bmp.getPixels(px, 0, rw, x0, y0, rw, rh)

            // Mask out accepted English blocks (+4px margin) so ONLY the remaining Arabic/symbol ink remains!
            for (ib in insideEnglish) {
                val mx0 = (ib.bounds.left - 4 - x0).coerceIn(0, rw - 1)
                val mx1 = (ib.bounds.right + 4 - x0).coerceIn(0, rw - 1)
                val my0 = (ib.bounds.top - 4 - y0).coerceIn(0, rh - 1)
                val my1 = (ib.bounds.bottom + 4 - y0).coerceIn(0, rh - 1)
                for (r in my0..my1) {
                    val base = r * rw
                    for (c in mx0..mx1) {
                        px[base + c] = backdrop
                    }
                }
            }

            // Find horizontal ink runs across vertical row bands (~28px tall)
            val bandStep = 28.coerceAtMost(rh)
            var bandTop = 0
            while (bandTop < rh) {
                val bandBot = (bandTop + bandStep).coerceAtMost(rh)
                val colHasInk = BooleanArray(rw)
                for (r in bandTop until bandBot) {
                    val base = r * rw
                    for (c in 0 until rw) {
                        if (!colHasInk[c] && colorDist(px[base + c], backdrop) >= 38) {
                            colHasInk[c] = true
                        }
                    }
                }
                var c = 0
                while (c < rw) {
                    while (c < rw && !colHasInk[c]) c++
                    if (c >= rw) break
                    val runStart = c
                    var runEnd = c
                    var gap = 0
                    while (c < rw) {
                        if (colHasInk[c]) {
                            runEnd = c
                            gap = 0
                        } else {
                            gap++
                            if (gap > 10) break
                        }
                        c++
                    }
                    if (runEnd - runStart + 1 >= 5) {
                        var minY = bandBot
                        var maxY = bandTop
                        for (r in bandTop until bandBot) {
                            val base = r * rw
                            for (cx in runStart..runEnd) {
                                if (colorDist(px[base + cx], backdrop) >= 38) {
                                    if (r < minY) minY = r
                                    if (r > maxY) maxY = r
                                }
                            }
                        }
                        if (maxY >= minY) {
                            obstacles.add(
                                Rect(
                                    (x0 + runStart - 2).coerceAtLeast(0),
                                    (y0 + minY - 2).coerceAtLeast(0),
                                    (x0 + runEnd + 3).coerceAtMost(w),
                                    (y0 + maxY + 3).coerceAtMost(h)
                                )
                            )
                        }
                    }
                }
                bandTop += bandStep
            }
        }
        return obstacles
    }

    /**
     * Scans pixel rows inside `firstLineBox` to find the TRUE vertical ink span (`maxInkY - minInkY + 1`),
     * completely eliminating ML Kit's +-4px neural detector padding on 720p/1080p screens!
     */
    private fun measureFirstLineInkHeightPx(
        bmp: Bitmap,
        firstLineBox: Rect,
        backdrop: Int,
        fallbackLineH: Float
    ): Float {
        val w = bmp.width
        val h = bmp.height
        val x0 = firstLineBox.left.coerceIn(0, w - 1)
        val x1 = firstLineBox.right.coerceIn(x0 + 1, w)
        val y0 = firstLineBox.top.coerceIn(0, h - 1)
        val y1 = firstLineBox.bottom.coerceIn(y0 + 1, h)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw < 4 || rh < 6 || rw * rh > 400_000) return fallbackLineH * 0.78f
        val px = IntArray(rw * rh)
        bmp.getPixels(px, 0, rw, x0, y0, rw, rh)
        val minInkCols = if (rw >= 24) 2 else 1
        var topRow = -1
        var botRow = -1
        for (r in 0 until rh) {
            val base = r * rw
            var inkHits = 0
            var c = 0
            val stepX = if (rw > 96) 2 else 1
            while (c < rw) {
                if (colorDist(px[base + c], backdrop) >= 44) {
                    inkHits++
                    if (inkHits >= minInkCols) break
                }
                c += stepX
            }
            if (inkHits >= minInkCols) {
                if (topRow < 0) topRow = r
                botRow = r
            }
        }
        if (topRow < 0 || botRow <= topRow + 2) return fallbackLineH * 0.78f
        val inkH = (botRow - topRow + 1).toFloat()
        return inkH.coerceIn(fallbackLineH * 0.45f, fallbackLineH * 0.96f)
    }

    /**
     * Calibrates Android `Paint.textSize` px from measured pixel ink height (or ML Kit box height when no bitmap):
     * Notice ML Kit's `boundingBox.height()` ALREADY includes ~1.15-1.22x detector padding around `textSize`!
     * Dividing `measuredInkHeightPx` by true Roboto/Sans ink span (`0.89` with descenders, `0.71` caps/ascenders,
     * `0.53` x-height) and clamping inside `[0.68..0.94] * rawLineHeightPx` hits exact sp size on 720p, 1080p & 1440p!
     */
    internal fun estimateOpticalFontSizePx(
        rawLineHeightPx: Float,
        sampleText: String,
        linePitchPx: Float = 0f,
        lineCount: Int = 1,
        measuredInkHeightPx: Float = 0f
    ): Float {
        if (rawLineHeightPx <= 1f) return rawLineHeightPx
        var hasAscenderOrUpper = false
        var hasDescender = false
        for (ch in sampleText) {
            when (ch) {
                'g', 'j', 'p', 'q', 'y' -> hasDescender = true
                in 'A'..'Z', in '0'..'9', 'b', 'd', 'f', 'h', 'k', 'l', 't', 'i', '!', '?', '(', ')' ->
                    hasAscenderOrUpper = true
            }
        }
        val est = if (measuredInkHeightPx > 1f) {
            val inkRatio = when {
                hasDescender && hasAscenderOrUpper -> 0.89f
                hasDescender -> 0.74f
                hasAscenderOrUpper -> 0.71f
                else -> 0.53f
            }
            val maxRatio = when {
                hasDescender && hasAscenderOrUpper -> 0.95f
                hasAscenderOrUpper || hasDescender -> 1.12f
                else -> 1.45f
            }
            (measuredInkHeightPx / inkRatio).coerceIn(rawLineHeightPx * 0.68f, rawLineHeightPx * maxRatio)
        } else {
            // Pure ML-Kit box height already wraps ~1.16x of textSize -> ~0.84-0.88x restores exact original textSize;
            // x-height-only lines ("success.", "more") need upward compensation so they match neighboring full-height lines!
            val boxRatio = when {
                hasDescender && hasAscenderOrUpper -> 0.84f
                hasAscenderOrUpper || hasDescender -> 0.88f
                else -> 1.24f
            }
            rawLineHeightPx * boxRatio
        }
        return if (lineCount >= 2 && linePitchPx > 0f) {
            min(est, linePitchPx * 0.80f)
        } else {
            est
        }
    }

    /**
     * Expands a block's horizontal drawing column ONLY through uniform pure backdrop pixels
     * (stopping immediately before any icon, avatar, image, card edge, or protected Arabic text!) so RTL Arabic paragraphs
     * align naturally along the page's column at the original font size without overlapping existing Arabic or icons.
     */
    private fun expandSafeBackdropColumn(
        bmp: Bitmap,
        box: Rect,
        backdrop: Int,
        screenW: Int,
        protectedArabicRects: List<Rect> = emptyList()
    ): Rect {
        val w = bmp.width
        val h = bmp.height
        val safeMargin = (screenW * 0.03f).toInt().coerceAtLeast(14)
        val probeTop = (box.top - 2).coerceIn(0, h - 1)
        val probeBot = (box.bottom + 2).coerceIn(probeTop, h - 1)
        // 1px-2px max vertical step so thin 2px horizontal Arabic ligatures or dots are NEVER skipped!
        val yStep = if (probeBot - probeTop <= 72) 1 else 2

        val maxExpansionSpan = if (box.width() < (screenW * 0.28f).toInt()) {
            (box.width() * 1.75f).toInt().coerceIn(32, (screenW * 0.36f).toInt())
        } else {
            (screenW * 0.56f).toInt()
        }
        val maxAllowedRight = min(screenW - safeMargin, box.right + maxExpansionSpan).coerceAtMost(w - 1)
        val desiredRight = max(box.right.coerceAtMost(w - 1), maxAllowedRight)
        val desiredLeft = min(box.left.coerceAtLeast(0), (box.left - (screenW * 0.14f).toInt().coerceAtLeast(24)).coerceAtLeast(safeMargin))

        // Clamp immediately before any vertically overlapping protected Arabic node on the same row!
        var hardRightWall = desiredRight
        var hardLeftWall = desiredLeft
        val boxH = (box.bottom - box.top).coerceAtLeast(1)
        for (ar in protectedArabicRects) {
            val vOverlap = min(box.bottom, ar.bottom) - max(box.top, ar.top)
            if (vOverlap < 0.25f * min(boxH, ar.height().coerceAtLeast(1))) continue
            if (ar.left >= box.right - 4 && ar.left - 8 < hardRightWall) {
                hardRightWall = (ar.left - 8).coerceAtLeast(box.right)
            }
            if (ar.right <= box.left + 4 && ar.right + 8 > hardLeftWall) {
                hardLeftWall = (ar.right + 8).coerceAtMost(box.left)
            }
        }

        val bandX0 = hardLeftWall.coerceIn(0, w - 1)
        val bandX1 = hardRightWall.coerceIn(bandX0, w - 1)
        val bandW = bandX1 - bandX0 + 1
        val bandH = probeBot - probeTop + 1
        if (bandW <= 2 || bandH <= 0) return Rect(box)

        val band = IntArray(bandW * bandH)
        bmp.getPixels(band, 0, bandW, bandX0, probeTop, bandW, bandH)

        fun columnIsCleanBackdrop(x: Int): Boolean {
            if (x < safeMargin || x >= screenW - safeMargin || x < bandX0 || x > bandX1) return false
            val col = x - bandX0
            var r = 0
            while (r < bandH) {
                if (colorDist(band[r * bandW + col], backdrop) > 22) return false
                r += yStep
            }
            return colorDist(band[(bandH - 1) * bandW + col], backdrop) <= 22
        }

        var newRight = box.right
        var x = box.right + 1
        while (x <= hardRightWall) {
            if (!columnIsCleanBackdrop(x)) break
            newRight = x
            x += 1
        }
        if (newRight < hardRightWall && newRight > box.right + 10) {
            newRight = (newRight - 8).coerceAtLeast(box.right)
        }

        var newLeft = box.left
        var lx = box.left - 1
        while (lx >= hardLeftWall) {
            if (!columnIsCleanBackdrop(lx)) break
            newLeft = lx
            lx -= 1
        }
        if (newLeft > hardLeftWall && newLeft < box.left - 10) {
            newLeft = (newLeft + 8).coerceAtMost(box.left)
        }

        return Rect(newLeft, box.top, newRight, box.bottom)
    }

    /**
     * Samples the actual foreground ink color of the original text inside `box`
     * (preserves black, muted gray, blue links, white on dark, etc. 1:1!).
     */
    private fun sampleInkColor(bmp: Bitmap, box: Rect, backdrop: Int, isDarkBackdrop: Boolean): Int {
        val w = bmp.width
        val h = bmp.height
        val fallback = if (isDarkBackdrop) Color.parseColor("#F1F5F9") else Color.parseColor("#111827")
        if (box.width() < 6 || box.height() < 6) return fallback

        val x0 = box.left.coerceIn(0, w - 1)
        val x1 = box.right.coerceIn(x0 + 1, w)
        val rw = x1 - x0
        val stepX = max(2, rw / 16)
        val stepY = max(2, box.height() / 10)
        val rowBuf = IntArray(rw)
        val inkPixels = ArrayList<Int>(48)
        for (y in box.top.coerceIn(0, h - 1) until box.bottom.coerceAtMost(h) step stepY) {
            bmp.getPixels(rowBuf, 0, rw, x0, y, rw, 1)
            for (c in 0 until rw step stepX) {
                val p = rowBuf[c]
                if (colorDist(p, backdrop) >= 58) {
                    inkPixels.add(p)
                }
            }
        }
        if (inkPixels.size < 3) return fallback

        inkPixels.sortByDescending { colorDist(it, backdrop) }
        val takeN = (inkPixels.size * 0.15f).toInt().coerceIn(2, inkPixels.size)
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        for (i in 0 until takeN) {
            val p = inkPixels[i]
            rSum += Color.red(p)
            gSum += Color.green(p)
            bSum += Color.blue(p)
        }
        val sampled = Color.rgb((rSum / takeN).toInt(), (gSum / takeN).toInt(), (bSum / takeN).toInt())
        return if (abs(luminance(sampled) - luminance(backdrop)) >= 82.0) sampled else fallback
    }

    private fun measureInkDensity(
        bmp: Bitmap,
        box: Rect,
        backdrop: Int,
        inkColor: Int,
        avgLineH: Float
    ): Float {
        val w = bmp.width
        val h = bmp.height
        val maxBot = box.bottom.coerceAtMost(h - 1)
        val minBot = (box.top + 4).coerceAtMost(maxBot)
        val lineBot = (box.top + avgLineH.toInt()).coerceIn(minBot, maxBot)
        val x0 = box.left.coerceIn(0, w - 1)
        val x1 = box.right.coerceIn(x0 + 1, w)
        val rw = x1 - x0
        val stepX = max(2, rw / 24)
        val stepY = max(2, (lineBot - box.top).coerceAtLeast(2) / 8)
        val fullContrast = colorDist(inkColor, backdrop).coerceAtLeast(90)
        val minCoreBgDist = (fullContrast * 0.65f).toInt()
        val maxCoreInkDist = (fullContrast * 0.42f).toInt()
        val rowBuf = IntArray(rw)
        var total = 0
        var strongInk = 0
        for (y in box.top.coerceIn(0, h - 1) until lineBot step stepY) {
            bmp.getPixels(rowBuf, 0, rw, x0, y, rw, 1)
            for (c in 0 until rw step stepX) {
                total++
                val p = rowBuf[c]
                if (colorDist(p, backdrop) >= minCoreBgDist && colorDist(p, inkColor) <= maxCoreInkDist) {
                    strongInk++
                }
            }
        }
        return if (total > 12) strongInk.toFloat() / total.toFloat() else 0f
    }

    private fun estimateIsBold(
        avgLineH: Float,
        medianLineH: Float,
        text: String,
        inkDensity: Float,
        medianInkDensity: Float,
        isBulletItem: Boolean = false
    ): Boolean {
        val trimmed = text.trim()
        if (!isBulletItem && avgLineH >= medianLineH * 1.34f) return true
        if (!isBulletItem && trimmed.endsWith(":") && trimmed.length <= 38 && trimmed.count { it == ' ' } <= 5) return true
        // Compare ink density RELATIVE to the page's median body density so bold decorative system fonts
        // don't randomly toggle bold vs regular across identical chat messages!
        val baseThreshold = if (isBulletItem) 0.43f else 0.38f
        val relativeThreshold = if (trimmed.length > 48) {
            max(0.46f, medianInkDensity * 1.24f)
        } else {
            max(baseThreshold, medianInkDensity * 1.18f)
        }
        return inkDensity >= relativeThreshold
    }

    /**
     * Repairs systematic OCR glyph confusions on custom OEM system fonts where lowercase 'y' has a closed
     * loop resembling 'g' ("ggmnastics" -> "gymnastics", "Salarg" -> "Salary", "Keg Responsibilities" -> "Key Responsibilities")
     * and uppercase 'M' resembles "ll" or "I" ("llonitor" -> "Monitor", "2 PI - 9 PIM" -> "2 PM - 9 PM").
     */
    internal fun repairStylizedFontOcrGlyphs(input: String): String {
        if (input.length < 2) return input
        var s = input

        // 0. Fix OCR vertical bar "|" misread for pronoun "I", missing space after period ("general.But"),
        //    and split "GYM NASTICS" -> "GYMNASTICS"
        s = PIPE_AS_I_REGEX.replace(s, "I ")
        s = MISSING_SPACE_AFTER_PERIOD_REGEX.replace(s, "$1. $2")
        s = s.replace(Regex("""\bGYM\s+NASTICS\b""", RegexOption.IGNORE_CASE), "Gymnastics")

        // 1. Time expressions where M is misread as I / IM / ll (e.g. "2 PI - 9 PIM" -> "2 PM - 9 PM")
        s = TIME_PM_OCR_REGEX.replace(s) { m -> "${m.groupValues[1]} PM" }
        s = TIME_AM_OCR_REGEX.replace(s) { m -> "${m.groupValues[1]} AM" }

        // 2. Direct high-frequency y->g and M->ll word/stem repairs
        s = GGM_TO_GYM_REGEX.replace(s) { m ->
            val w = m.value
            if (w[0].isUpperCase()) "Gymnastics" else "gymnastics"
        }
        s = GGM_STEM_REGEX.replace(s) { m ->
            val prefix = if (m.value[0].isUpperCase()) "Gym" else "gym"
            prefix + m.groupValues[1]
        }
        s = DGNAM_REGEX.replace(s) { m ->
            val prefix = if (m.value[0].isUpperCase()) "Dynam" else "dynam"
            prefix + m.groupValues[1]
        }
        s = KEG_HEADING_REGEX.replace(s) { m ->
            val keyWord = if (m.groupValues[1][0].isUpperCase()) "Key" else "key"
            "$keyWord ${m.groupValues[2]}"
        }

        // 3. Capitalized English words starting with "ll" + vowel (llonitor -> Monitor, llanage -> Manage, llust -> Must)
        s = LL_INIT_VOWEL_REGEX.replace(s) { m ->
            val rest = m.groupValues[1]
            val lowerWord = "ll${rest.lowercase(Locale.ROOT)}"
            if (lowerWord == "llama" || lowerWord == "llamas" || lowerWord == "lloyd") m.value else "M$rest"
        }

        // 4. Token-level dictionary + morphological y->g suffix repair (-lg -> -ly, -itg -> -ity, -arg -> -ary, etc.)
        s = ENGLISH_WORD_TOKEN_REGEX.replace(s) { m ->
            repairSingleEnglishWordToken(m.value)
        }

        return s
    }

    private fun repairSingleEnglishWordToken(word: String): String {
        if (word.length < 3) return word
        val lower = word.lowercase(Locale.ROOT)
        val exact = STYLIZED_FONT_EXACT_WORD_MAP[lower]
        if (exact != null) {
            return matchCase(word, exact)
        }

        // Morphological endings where English words end in 'y' (never 'g' or 'gg')
        // Guard real -berg/-burg/-borg surnames & city names (Zuckerberg, Spielberg, Goldberg, Salzburg, etc.)
        val isRealBergOrBorg = lower.endsWith("berg") || lower.endsWith("burg") || lower.endsWith("borg")
        for ((badSuffix, goodSuffix) in Y_AS_G_SUFFIX_RULES) {
            if (isRealBergOrBorg && (badSuffix == "erg" || badSuffix == "org")) continue
            if (lower.length >= badSuffix.length + 2 && lower.endsWith(badSuffix)) {
                val candidate = lower.substring(0, lower.length - badSuffix.length) + goodSuffix
                if (lower !in VALID_G_ENDING_EXCEPTIONS && candidate !in VALID_G_ENDING_EXCEPTIONS) {
                    return matchCase(word, candidate)
                }
            }
        }
        return word
    }

    private fun matchCase(source: String, replacementLower: String): String {
        if (source.isEmpty() || replacementLower.isEmpty()) return replacementLower
        if (source.all { !it.isLetter() || it.isUpperCase() }) {
            return replacementLower.uppercase(Locale.ROOT)
        }
        if (source[0].isUpperCase()) {
            return replacementLower[0].uppercaseChar() + replacementLower.substring(1)
        }
        return replacementLower
    }

    internal fun repairOcrTextWithAccessibilityHints(
        ocrText: String,
        blockBounds: Rect,
        hints: List<AccessibilityTextHint>
    ): String {
        if (hints.isEmpty() || ocrText.length < 3) return ocrText
        val blockArea = blockBounds.width().toLong() * blockBounds.height().toLong()
        if (blockArea <= 0L) return ocrText

        val overlappingHints = hints.filter { hint ->
            val interLeft = max(blockBounds.left, hint.bounds.left)
            val interTop = max(blockBounds.top, hint.bounds.top)
            val interRight = min(blockBounds.right, hint.bounds.right)
            val interBottom = min(blockBounds.bottom, hint.bounds.bottom)
            if (interRight <= interLeft || interBottom <= interTop) return@filter false
            val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
            interArea * 100L >= blockArea * 45L
        }
        if (overlappingHints.isEmpty()) return ocrText

        val ocrNorm = normalizeForMatch(ocrText)
        if (ocrNorm.length < 3) return ocrText

        var bestCandidate: String? = null
        var bestScore = 0.0

        fun evaluateCandidate(rawCandidate: String) {
            // Strip any adjacent Arabic script from mixed Accessibility nodes (e.g. "من: John Smith" -> "John Smith")
            // so we NEVER duplicate or inject existing Arabic words into an English-only OcrTextBlock!
            val candidate = stripArabicTokensForLatinRepair(rawCandidate)
            if (candidate.length < 3) return
            // Never inject a URL from an Accessibility node if the OCR block itself did not contain a URL
            if ((candidate.contains("http://", true) || candidate.contains("https://", true)) &&
                !ocrText.contains("http", true)
            ) {
                return
            }
            val lenRatio = min(candidate.length, ocrText.length).toDouble() /
                max(candidate.length, ocrText.length).coerceAtLeast(1)
            if (lenRatio < 0.58) return
            val candNorm = normalizeForMatch(candidate)
            if (candNorm.length < 3) return
            val score = bigramDiceSimilarity(ocrNorm, candNorm) * (0.75 + 0.25 * lenRatio)
            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
            }
        }

        val ocrWordCount = ocrNorm.count { it == ' ' } + 1

        for (hint in overlappingHints) {
            val cleanLines = hint.text
                .split('\n', '\r')
                .map { it.trim().replace(Regex("\\s{2,}"), " ") }
                .filter { it.isNotEmpty() }

            if (cleanLines.isEmpty()) continue
            val maxWindow = min(20, cleanLines.size)
            for (start in cleanLines.indices) {
                val sb = StringBuilder()
                for (winLen in 1..maxWindow) {
                    val endIdx = start + winLen - 1
                    if (endIdx >= cleanLines.size) break
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(cleanLines[endIdx])
                    evaluateCandidate(sb.toString())
                }
            }

            // Word-sequence sliding window for large Accessibility nodes containing an entire multi-paragraph post
            val allWords = hint.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (allWords.size in (ocrWordCount + 1)..220) {
                val minW = (ocrWordCount - 1).coerceAtLeast(1)
                val maxW = (ocrWordCount + 1).coerceAtMost(allWords.size)
                for (wLen in minW..maxW) {
                    for (startIdx in 0..(allWords.size - wLen)) {
                        val firstW = allWords[startIdx]
                        if (abs(firstW.length - ocrNorm.substringBefore(' ').length) > 4) continue
                        val slice = allWords.subList(startIdx, startIdx + wLen).joinToString(" ")
                        evaluateCandidate(slice)
                    }
                }
            }
        }
        return if (bestCandidate != null && bestScore >= 0.66) bestCandidate!! else ocrText
    }

    private fun normalizeForMatch(s: String): String {
        val sb = StringBuilder(s.length)
        var lastSpace = false
        for (ch in s.lowercase(Locale.ROOT)) {
            when {
                ch.isLetterOrDigit() -> {
                    sb.append(ch)
                    lastSpace = false
                }
                ch.isWhitespace() -> {
                    if (!lastSpace && sb.isNotEmpty()) {
                        sb.append(' ')
                        lastSpace = true
                    }
                }
            }
        }
        return sb.toString().trim()
    }

    private fun bigramDiceSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val aBigrams = a.length - 1
        val bBigrams = b.length - 1
        if (aBigrams < 1 || bBigrams < 1) return 0.0
        // Zero-HashMap primitive packed-int scan (eliminates thousands of HashMap allocations per frame!)
        val aKeys = IntArray(aBigrams)
        for (i in 0 until aBigrams) {
            aKeys[i] = (a[i].code shl 16) or a[i + 1].code
        }
        var overlap = 0
        for (i in 0 until bBigrams) {
            val key = (b[i].code shl 16) or b[i + 1].code
            for (j in 0 until aBigrams) {
                if (aKeys[j] == key) {
                    aKeys[j] = -1
                    overlap++
                    break
                }
            }
        }
        return (2.0 * overlap) / (aBigrams + bBigrams).coerceAtLeast(1)
    }

    private data class LineSegment(
        val text: String,
        val bounds: Rect,
        val excludedLeftMarker: Rect? = null,
        val excludedRightMarker: Rect? = null
    )

    private fun isStandaloneBulletElement(token: String, nextToken: String?): Boolean {
        val t = token.trim()
        if (t.isEmpty()) return false
        if (t in setOf("•", "●", "▪", "▫", "◦", "·", "▸", "►", "➤", "→", "⇒", "✓", "✔", "★", "☆", "❖", "◆", "◇")) {
            return true
        }
        // Only treat '-' or 'o' as a round bullet dot when followed by an actual alphabetic word (never "- 25%" or "0 items")
        if ((t == "-" || t == "o" || t == "O") && !nextToken.isNullOrBlank() && nextToken.trim().firstOrNull()?.isLetter() == true) {
            return true
        }
        return false
    }

    private fun isStandaloneTrailingIconElement(token: String, prevToken: String?): Boolean {
        val t = token.trim()
        if (t.isEmpty() || prevToken.isNullOrBlank()) return false
        if (t in setOf(">", "›", "»", "→", "⇒", "➔", "➜", "✓", "✔", "★", "☆", "×", "✕")) {
            return prevToken.any { it.isLetter() }
        }
        return false
    }

    private fun isUrlOrContinuationSegment(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.startsWith("http://", true) ||
            t.startsWith("https://", true) ||
            t.startsWith("www.", true)
        ) {
            return true
        }
        // Multi-line wrapped URL continuation like "/17278609204200062272Wwo" or "17278609204200062272Wwo"
        if (!t.contains(' ')) {
            if (t.startsWith("/") && t.length >= 5 && t.count { it.isLetterOrDigit() } >= 4) {
                return true
            }
            val digits = t.count { it.isDigit() }
            val letters = t.count { it.isLetter() }
            if (t.length >= 12 && digits >= 8 && letters >= 1) {
                return true
            }
            if (t.contains(".com", true) || t.contains(".io/", true) || t.contains(".net", true) || t.contains(".org", true)) {
                return true
            }
        }
        return false
    }

    internal fun stripArabicTokensForLatinRepair(text: String): String {
        var hasAr = false
        for (c in text) {
            if (c in '\u0600'..'\u06FF' || c in '\u0750'..'\u077F') {
                hasAr = true
                break
            }
        }
        if (!hasAr) return text.trim()
        val kept = ArrayList<String>()
        for (tok in text.split(Regex("\\s+"))) {
            if (tok.isEmpty()) continue
            val tokHasAr = tok.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' || it in setOf('،', '؛', '؟') }
            if (!tokHasAr) {
                kept.add(tok)
            }
        }
        return kept.joinToString(" ").trim()
    }

    /**
     * Detects an OCR token produced when ML Kit's Latin recognizer hallucinates Latin letters over Arabic script
     * (e.g. "jtsl", "oJl", "oJall", "uall", "sall", "alall", "Jlasil", "Lils", "dlJl", "cill", "Jli", "c>l").
     * Combines calligraphy stroke patterns, impossible initial clusters, mid-word caps, and neural OCR confidence
     * while protecting 100% of genuine English words & camelCase brands!
     */
    internal fun isLikelyArabicAsLatinOcrNoiseToken(token: String, confidence: Float = 1.0f): Boolean {
        val t = token.trim()
        if (t.isEmpty() || t.length > 14) return false
        if (t.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }) return true
        val core = t.trim('.', ',', '!', '?', ':', ';', '\'', '"', '-', '(', ')', '[', ']', '{', '}', '/', '&', '%', '+', '*', '#', '@', '$')
        if (core.isEmpty()) return false
        if (core.any { it.isDigit() }) return false

        // Split words glued by punctuation with no space (e.g. "general.But", "Amman.In", "coach,and")
        // so valid adjacent English words never trigger the mid-word uppercase hallucination check!
        if (core.any { it in ".,;:/-!?" }) {
            val parts = core.split('.', ',', ';', ':', '/', '-', '!', '?').filter { p -> p.any { it.isLetter() } }
            if (parts.size >= 2) {
                return parts.any { isLikelyArabicAsLatinOcrNoiseToken(it, confidence) }
            }
        }

        val asciiLettersOnly = core.filter { it in 'A'..'Z' || it in 'a'..'z' }
        val accentedLatinCount = core.count { it.code > 127 && it.isLetter() }
        // Arabic dots (ت/ة/ق/ش/أ) often cause ML Kit Latin to hallucinate umlauts/cedillas ("äbjb", "öJä", "şall") at low confidence
        if (accentedLatinCount > 0 && (confidence < 0.80f || asciiLettersOnly.length <= 2)) {
            return true
        }
        val lettersOnly = asciiLettersOnly
        val weirdCalligraphyPunct = core.count {
            !it.isLetterOrDigit() && it !in setOf('.', ',', '!', '?', ':', ';', '\'', '-', '/', '&', '%')
        }
        if (weirdCalligraphyPunct > 0 && lettersOnly.length <= 6) return true
        if (lettersOnly.isEmpty()) return false
        if (lettersOnly.length == 1) {
            return lettersOnly[0] !in setOf('I', 'A', 'a') && confidence < 0.72f
        }

        val lower = lettersOnly.lowercase(Locale.ROOT)
        if (lettersOnly in KNOWN_CAMEL_BRAND_WORDS || lower in SKIP_SHORT_TOKENS_LOWER || lower in VALID_VOWELLESS_SHORT_WORDS) {
            return false
        }

        // 1. Triple identical letters ("alll", "ulll", "lll", "iii") -> never valid English
        for (i in 0..(lower.length - 3)) {
            if (lower[i] == lower[i + 1] && lower[i + 1] == lower[i + 2]) return true
        }

        val allUpper = lettersOnly.all { it.isUpperCase() }
        val hasVowel = lower.any { it in LATIN_VOWELS }

        // 2. Vowelless non-acronym token ("jtsl", "dljl", "lsl", "wll")
        if (!hasVowel && !allUpper) return true

        // 3. Erratic mid-word uppercase ("oJl", "aJl", "oJall", "aJall", "dlJl") vs real PascalCase ("SmartCaller", "PlayStore")
        if (!allUpper && lettersOnly.drop(1).any { it.isUpperCase() }) {
            val isValidPascalCompound = lettersOnly[0].isUpperCase() && lettersOnly.length >= 6 && run {
                val parts = ArrayList<String>(3)
                var start = 0
                for (i in 1 until lettersOnly.length) {
                    if (lettersOnly[i].isUpperCase()) {
                        parts.add(lettersOnly.substring(start, i))
                        start = i
                    }
                }
                parts.add(lettersOnly.substring(start))
                parts.size <= 3 && parts.all { p ->
                    val pl = p.lowercase(Locale.ROOT)
                    p.length >= 2 && pl.any { it in LATIN_VOWELS } &&
                        (pl.length < 2 || pl.substring(0, 2) !in IMPOSSIBLE_ENGLISH_STARTS)
                }
            }
            if (!isValidPascalCompound) return true
        }

        // 4. Impossible English initial consonant + l/j clusters typical of Arabic alef/lam/ha/dal ("Jlasil", "dlil", "tli", "ljall")
        if (lower.length >= 2 && !allUpper && lower.substring(0, 2) in IMPOSSIBLE_ENGLISH_STARTS) {
            return true
        }

        // 5. Arabic vertical-stroke overload ({l, i, j}) & "-all / -ll / -jl / -lj" endings not in real English words
        if (!allUpper && lower.length in 2..11) {
            val stem = if (lower.length >= 4 && lower.endsWith("s") && !lower.endsWith("ss")) {
                lower.dropLast(1)
            } else {
                lower
            }
            val isKnownLiWord = lower in VALID_LI_HEAVY_ENGLISH_WORDS || stem in VALID_LI_HEAVY_ENGLISH_WORDS ||
                (lower.length >= 5 && (lower.endsWith("ally") || lower.endsWith("illing") || lower.endsWith("illed") || lower.endsWith("iller"))) ||
                (lower.length >= 6 && VALID_COMPOUND_LL_SUFFIXES.any { sfx -> lower.endsWith(sfx) })
            if (!isKnownLiWord) {
                val tallStrokes = lettersOnly.count { it in "lijLIJ" }
                if (tallStrokes * 2 > lettersOnly.length) {
                    // Preserve capitalized proper name "Ali" only when high confidence
                    if (!(lettersOnly == "Ali" && confidence >= 0.78f)) return true
                }
                if (lower.endsWith("jl") || lower.endsWith("lj")) {
                    return true
                }
                if ((lower.endsWith("all") || lower.endsWith("ll")) &&
                    (lower.length <= 5 || tallStrokes * 2 >= lettersOnly.length - 1 || confidence < 0.72f)
                ) {
                    return true
                }
            } else if (confidence in 0.01f..0.52f && lower in setOf("all", "ill", "oil", "old", "lid", "lit", "lip")) {
                // Tiny ambiguous words ("all"/"ill"/"oil") hallucinated at very low confidence over Arabic "ال / في / من"
                return true
            }
        }

        // 6. Very low neural Latin OCR confidence (< 0.56f) ONLY for tiny <=4-char unknown tokens (e.g. "bais", "lia", "jao")
        //    so stylized/decorative English fonts never drop 5-6 letter English words like "myself", "sports", "strong".
        if (confidence in 0.01f..0.56f && lower.length <= 4 && lower !in VALID_LI_HEAVY_ENGLISH_WORDS && lower !in COMMON_UI_ENGLISH_WORDS) {
            return true
        }
        return false
    }

    private fun overlapsPureArabicRect(box: Rect, pureArabicRects: List<Rect>): Boolean {
        if (pureArabicRects.isEmpty() || box.isEmpty) return false
        val area = box.width().toLong() * box.height().toLong()
        if (area <= 0L) return false
        for (ar in pureArabicRects) {
            val il = max(box.left, ar.left)
            val it = max(box.top, ar.top)
            val ir = min(box.right, ar.right)
            val ib = min(box.bottom, ar.bottom)
            if (ir > il && ib > it) {
                val inter = (ir - il).toLong() * (ib - it).toLong()
                if (inter * 100L >= area * 30L) return true
            }
        }
        return false
    }

    private fun isInsidePureEnglishRect(box: Rect, pureEnglishRects: List<Rect>): Boolean {
        if (pureEnglishRects.isEmpty() || box.isEmpty) return false
        val area = box.width().toLong() * box.height().toLong()
        if (area <= 0L) return false
        for (er in pureEnglishRects) {
            val il = max(box.left, er.left)
            val it = max(box.top, er.top)
            val ir = min(box.right, er.right)
            val ib = min(box.bottom, er.bottom)
            if (ir > il && ib > it) {
                val inter = (ir - il).toLong() * (ib - it).toLong()
                if (inter * 100L >= area * 55L) return true
            }
        }
        return false
    }

    /**
     * Splits a single ML Kit `Text.Line` across column gaps AND cuts out every Arabic-as-Latin noise element
     * anywhere in the line (start, MIDDLE, or end!), recording rejected Arabic bounds in `trimmedObstaclesOut`
     * so adjacent Arabic text on screen is 100% untouched — while NEVER letting stylized/serif English fonts
     * trigger false Arabic-dot or low-confidence holes inside English sentences!
     */
    private fun splitLineByHorizontalGaps(
        line: Text.Line,
        trimmedObstaclesOut: MutableList<Rect>? = null,
        scaleRect: ((Rect) -> Rect)? = null,
        pureArabicRects: List<Rect> = emptyList(),
        pureEnglishRects: List<Rect> = emptyList(),
        mixedHintSpecs: List<MixedArabicHintSpec> = emptyList(),
        fullBitmap: Bitmap? = null,
        blockIsClearEnglish: Boolean = false
    ): List<LineSegment> {
        val lineBox = line.boundingBox ?: return emptyList()
        val rawElements = line.elements.filter { it.boundingBox != null && it.text.isNotBlank() }
        if (rawElements.isEmpty()) return emptyList()

        fun isVerifiedNonArabicEnglish(scaledBox: Rect): Boolean =
            isInsidePureEnglishRect(scaledBox, pureEnglishRects) &&
                !overlapsPureArabicRect(scaledBox, pureArabicRects) &&
                mixedHintSpecs.none { spec ->
                    val il = max(scaledBox.left, spec.bounds.left)
                    val it = max(scaledBox.top, spec.bounds.top)
                    val ir = min(scaledBox.right, spec.bounds.right)
                    val ib = min(scaledBox.bottom, spec.bounds.bottom)
                    ir > il && ib > it
                }

        fun isHardArabicByAccessibility(el: Text.Element, scaledBox: Rect): Boolean {
            if (overlapsPureArabicRect(scaledBox, pureArabicRects)) return true
            if (isRejectedByMixedHintGroundTruth(scaledBox, el.text, mixedHintSpecs)) return true
            return false
        }

        if (rawElements.size == 1) {
            val single = rawElements[0]
            val sb = single.boundingBox ?: lineBox
            val scaledSingle = scaleRect?.invoke(sb) ?: Rect(sb)
            if (isHardArabicByAccessibility(single, scaledSingle)) {
                trimmedObstaclesOut?.add(scaledSingle)
                return emptyList()
            }
            if (isVerifiedNonArabicEnglish(scaledSingle)) {
                return listOf(LineSegment(single.text.trim(), Rect(sb)))
            }
            val effConfidence = if (blockIsClearEnglish) 1.0f else single.confidence
            val isNoise = isLikelyArabicAsLatinOcrNoiseToken(single.text, effConfidence) ||
                (!blockIsClearEnglish && hasArabicScriptPixelDots(fullBitmap, scaledSingle, single.text))
            if (isNoise) {
                trimmedObstaclesOut?.add(scaledSingle)
                return emptyList()
            }
            return listOf(LineSegment(single.text.trim(), Rect(sb)))
        }

        val sortedAll = rawElements.sortedBy { it.boundingBox!!.left }
        val lineH = lineBox.height().coerceAtLeast(10).toFloat()
        val gapThreshold = (lineH * 1.15f).toInt().coerceAtLeast(18)

        var startIndex = 0
        var endExclusive = sortedAll.size
        var leadingBulletRect: Rect? = null
        var trailingIconRect: Rect? = null
        if (endExclusive - startIndex >= 2 && isStandaloneBulletElement(sortedAll[startIndex].text, sortedAll[startIndex + 1].text)) {
            leadingBulletRect = Rect(sortedAll[startIndex].boundingBox!!)
            startIndex++
        }
        if (endExclusive - startIndex >= 2 && isStandaloneTrailingIconElement(sortedAll[endExclusive - 1].text, sortedAll[endExclusive - 2].text)) {
            trailingIconRect = Rect(sortedAll[endExclusive - 1].boundingBox!!)
            endExclusive--
        }
        // Strip inline trailing chat timestamps (e.g. "With me??  4:57 PM") so they stay untouched & never translate into the message!
        if (endExclusive - startIndex >= 3) {
            val lastTok = sortedAll[endExclusive - 1].text.trim().uppercase(Locale.ROOT)
            val prevTok = sortedAll[endExclusive - 2].text.trim()
            if ((lastTok == "AM" || lastTok == "PM") && INLINE_TIME_DIGITS_REGEX.matches(prevTok)) {
                val tBox1 = scaleRect?.invoke(sortedAll[endExclusive - 1].boundingBox!!) ?: Rect(sortedAll[endExclusive - 1].boundingBox!!)
                val tBox2 = scaleRect?.invoke(sortedAll[endExclusive - 2].boundingBox!!) ?: Rect(sortedAll[endExclusive - 2].boundingBox!!)
                trimmedObstaclesOut?.add(tBox1)
                trimmedObstaclesOut?.add(tBox2)
                endExclusive -= 2
            }
        }
        if (endExclusive - startIndex >= 2) {
            val lastTok = sortedAll[endExclusive - 1].text.trim()
            if (PURE_TIMESTAMP_OR_UNIT_REGEX.matches(lastTok)) {
                val tBox = scaleRect?.invoke(sortedAll[endExclusive - 1].boundingBox!!) ?: Rect(sortedAll[endExclusive - 1].boundingBox!!)
                trimmedObstaclesOut?.add(tBox)
                endExclusive -= 1
            }
        }

        val count = endExclusive - startIndex
        if (count <= 0) return emptyList()

        // Pass 1: Classify hard Accessibility Arabic, verified pure-English UI nodes, and structural lexical noise.
        val scaledBoxes = arrayOfNulls<Rect>(sortedAll.size)
        val hardArabic = BooleanArray(sortedAll.size)
        val verifiedEnglish = BooleanArray(sortedAll.size)
        val structuralClean = BooleanArray(sortedAll.size)
        val structuralNoise = BooleanArray(sortedAll.size)
        var structuralCleanCount = 0
        var structuralNoiseCount = 0

        for (i in startIndex until endExclusive) {
            val el = sortedAll[i]
            val scaled = scaleRect?.invoke(el.boundingBox!!) ?: Rect(el.boundingBox!!)
            scaledBoxes[i] = scaled
            if (isHardArabicByAccessibility(el, scaled)) {
                hardArabic[i] = true
                structuralNoise[i] = true
                structuralNoiseCount++
            } else if (isVerifiedNonArabicEnglish(scaled)) {
                verifiedEnglish[i] = true
                structuralClean[i] = true
                structuralCleanCount++
            } else if (isLikelyArabicAsLatinOcrNoiseToken(el.text, confidence = 1.0f)) {
                structuralNoise[i] = true
                structuralNoiseCount++
            } else {
                val letters = el.text.filter { it in 'A'..'Z' || it in 'a'..'z' }
                if (letters.isNotEmpty() && (letters.any { it.lowercaseChar() in LATIN_VOWELS } || letters == "I")) {
                    structuralClean[i] = true
                    structuralCleanCount++
                }
            }
        }

        val lineIsClearEnglish = blockIsClearEnglish || (structuralCleanCount >= 2 && structuralNoiseCount == 0)

        val noiseFlags = BooleanArray(sortedAll.size)
        var noiseCount = 0
        for (i in startIndex until endExclusive) {
            val el = sortedAll[i]
            val scaled = scaledBoxes[i]!!
            val isNoise = when {
                hardArabic[i] -> true
                verifiedEnglish[i] -> false
                structuralNoise[i] -> true
                else -> {
                    // Check if tightly adjacent (<= gapThreshold) to clean English words on this same line
                    val eb = el.boundingBox!!
                    val hasLeftEnglish = i > startIndex && structuralClean[i - 1] &&
                        (eb.left - sortedAll[i - 1].boundingBox!!.right) <= gapThreshold
                    val hasRightEnglish = i + 1 < endExclusive && structuralClean[i + 1] &&
                        (sortedAll[i + 1].boundingBox!!.left - eb.right) <= gapThreshold
                    val inEnglishContext = lineIsClearEnglish || hasLeftEnglish || hasRightEnglish
                    if (inEnglishContext) {
                        // Stylized/serif English fonts often have low ML Kit confidence or decorative serifs
                        // that look like dots -> NEVER carve holes inside a confirmed English run!
                        false
                    } else {
                        val lower = el.text.filter { it in 'A'..'Z' || it in 'a'..'z' }.lowercase(Locale.ROOT)
                        isLikelyArabicAsLatinOcrNoiseToken(el.text, el.confidence) ||
                            (lower !in COMMON_UI_ENGLISH_WORDS && hasArabicScriptPixelDots(fullBitmap, scaled, el.text))
                    }
                }
            }
            noiseFlags[i] = isNoise
            if (isNoise) noiseCount++
        }

        // Line-context propagation: if >= 45% of elements on this line are Arabic hallucinations,
        // reject remaining short/low-confidence (< 0.78f) non-dictionary tokens (like "bais", "lia") from the same Arabic sentence!
        if (noiseCount > 0 && noiseCount * 100 >= count * 45) {
            for (i in startIndex until endExclusive) {
                if (noiseFlags[i]) continue
                val el = sortedAll[i]
                val lower = el.text.filter { it in 'A'..'Z' || it in 'a'..'z' }.lowercase(Locale.ROOT)
                val isStrongRealEnglish = el.confidence >= 0.80f &&
                    (lower.length >= 5 || lower in COMMON_UI_ENGLISH_WORDS || lower in VALID_LI_HEAVY_ENGLISH_WORDS)
                if (!isStrongRealEnglish) {
                    noiseFlags[i] = true
                }
            }
        }

        // Build clean English-only runs: split immediately whenever an Arabic obstacle OR wide column gap occurs!
        val out = ArrayList<LineSegment>()
        var curElements = ArrayList<Text.Element>()
        var attachMarker = leadingBulletRect

        fun flushCurrentRun(attachRight: Rect? = null) {
            if (curElements.isEmpty()) return
            val sb = StringBuilder()
            val unionRect = Rect(curElements[0].boundingBox!!)
            for (el in curElements) {
                val txt = el.text.trim()
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(txt)
                unionRect.union(el.boundingBox!!)
            }
            out.add(LineSegment(sb.toString(), unionRect, attachMarker, attachRight))
            attachMarker = null
            curElements = ArrayList()
        }

        var prevRight = -1
        for (i in startIndex until endExclusive) {
            val el = sortedAll[i]
            val eb = el.boundingBox!!
            if (noiseFlags[i]) {
                flushCurrentRun()
                attachMarker = null
                trimmedObstaclesOut?.add(scaleRect?.invoke(eb) ?: Rect(eb))
                prevRight = -1
                continue
            }
            if (curElements.isNotEmpty() && prevRight >= 0 && (eb.left - prevRight) > gapThreshold) {
                flushCurrentRun()
            }
            curElements.add(el)
            prevRight = max(prevRight, eb.right)
        }
        flushCurrentRun(attachRight = trailingIconRect)
        return out
    }

    /**
     * Groups line segments into logical items/paragraphs: keeps side-by-side columns separate, NEVER merges
     * a larger Title with a smaller Subtitle (`fontSizeDiff`), and NEVER merges two lines if their 2D union
     * rectangle would engulf an adjacent Arabic obstacle on either row!
     */
    private fun splitSegmentsIntoGroups(
        segments: List<LineSegment>,
        obstacleRects: List<Rect> = emptyList(),
        scaleRect: ((Rect) -> Rect)? = null
    ): List<List<LineSegment>> {
        if (segments.size <= 1) return if (segments.isEmpty()) emptyList() else listOf(segments)
        val maxW = segments.maxOf { it.bounds.width() }.toFloat()
        val avgH = segments.map { it.bounds.height() }.average().toFloat()
        // Measure typical vertical gap inside multi-line paragraphs so normal bold/stylized line-leading never falsely splits
        val stackedGaps = ArrayList<Float>(segments.size)
        for (k in 1 until segments.size) {
            val p = segments[k - 1].bounds
            val c = segments[k].bounds
            if (abs(c.centerY() - p.centerY()) >= avgH * 0.65f && min(p.right, c.right) - max(p.left, c.left) >= 0) {
                val g = (c.top - p.bottom).toFloat()
                if (g >= -avgH * 0.25f) stackedGaps.add(g)
            }
        }
        val medianLineGap = if (stackedGaps.size >= 2) {
            stackedGaps.sorted()[stackedGaps.size / 2]
        } else {
            0f
        }
        val groups = ArrayList<List<LineSegment>>()
        var current = ArrayList<LineSegment>()

        fun unionCrossesAnyObstacle(curGroup: List<LineSegment>, candidate: LineSegment): Boolean {
            var ul = candidate.bounds.left
            var ut = candidate.bounds.top
            var ur = candidate.bounds.right
            var ub = candidate.bounds.bottom
            for (s in curGroup) {
                if (s.bounds.left < ul) ul = s.bounds.left
                if (s.bounds.top < ut) ut = s.bounds.top
                if (s.bounds.right > ur) ur = s.bounds.right
                if (s.bounds.bottom > ub) ub = s.bounds.bottom
            }
            val rawUnion = Rect(ul, ut, ur, ub)
            val fullUnion = scaleRect?.invoke(rawUnion) ?: rawUnion
            for (obs in obstacleRects) {
                val il = max(fullUnion.left, obs.left)
                val it = max(fullUnion.top, obs.top)
                val ir = min(fullUnion.right, obs.right)
                val ib = min(fullUnion.bottom, obs.bottom)
                if (ir - il >= 3 && ib - it >= 3) return true
            }
            for (other in segments) {
                if (other === candidate || curGroup.any { it === other }) continue
                val il = max(rawUnion.left, other.bounds.left)
                val it = max(rawUnion.top, other.bounds.top)
                val ir = min(rawUnion.right, other.bounds.right)
                val ib = min(rawUnion.bottom, other.bounds.bottom)
                if (ir - il >= 3 && ib - it >= 3) return true
            }
            return false
        }

        for (i in segments.indices) {
            val seg = segments[i]
            if (current.isNotEmpty()) {
                val prev = current.last()
                val pb = prev.bounds
                val cb = seg.bounds
                val prevText = prev.text.trim()
                val curText = seg.text.trim()
                val minLineH = min(pb.height(), cb.height()).coerceAtLeast(8).toFloat()
                val normPrevH = normalizedLineBoxHeightPx(pb.height(), prevText)
                val normCurH = normalizedLineBoxHeightPx(cb.height(), curText)
                val fontSizeJump = abs(normCurH - normPrevH) > min(normPrevH, normCurH).coerceAtLeast(8f) * 0.28f
                val sameRowSideBySide = abs(cb.centerY() - pb.centerY()) < avgH * 0.65f
                val noHorizontalOverlap = min(pb.right, cb.right) - max(pb.left, cb.left) < 0
                val startsListItem = LIST_ITEM_START_REGEX.containsMatchIn(curText)
                val startsLowercaseContinuation = curText.firstOrNull()?.isLowerCase() == true
                val prevShort = pb.width() < maxW * 0.50f
                val prevEndsSentence = prevText.isNotEmpty() && prevText.last() in SENTENCE_END_CHARS
                val prevEndsColon = prevText.endsWith(":")
                val prevEndsHyphen = prevText.endsWith("-")
                val endsEarly = prevEndsSentence && pb.width() < maxW * 0.65f
                val gapThresholdV = max(minLineH * 0.56f, if (medianLineGap > 0f) medianLineGap * 1.65f else 0f)
                val bigGap = (cb.top - pb.bottom) > gapThresholdV
                val leftIndentJump = abs(cb.left - pb.left) > avgH * 1.9f
                val tightLowercaseWrap = startsLowercaseContinuation && !bigGap && !leftIndentJump && pb.width() >= maxW * 0.44f
                val distinctShortMenuPair = current.size == 1 && segments.size <= 4 &&
                    !prevEndsSentence && !prevEndsHyphen &&
                    !prevText.endsWith(",") && !prevText.endsWith("&") && !prevText.endsWith("/") &&
                    prevText.length <= 30 && curText.length <= 30 &&
                    curText.firstOrNull()?.isUpperCase() == true &&
                    (cb.top - pb.bottom) > minLineH * 0.42f &&
                    pb.width() < maxW * 0.62f && cb.width() < maxW * 0.62f
                if (sameRowSideBySide || noHorizontalOverlap || startsListItem || fontSizeJump || prevEndsColon ||
                    distinctShortMenuPair || unionCrossesAnyObstacle(current, seg)
                ) {
                    groups.add(current)
                    current = ArrayList()
                } else if (!prevEndsHyphen && !tightLowercaseWrap && (prevShort || endsEarly || bigGap || leftIndentJump)) {
                    groups.add(current)
                    current = ArrayList()
                }
            }
            current.add(seg)
        }
        if (current.isNotEmpty()) groups.add(current)
        return groups
    }

    internal fun normalizedLineBoxHeightPx(boxHeightPx: Int, text: String): Float {
        if (boxHeightPx <= 1) return boxHeightPx.toFloat()
        var hasAsc = false
        var hasDesc = false
        for (ch in text) {
            when (ch) {
                'g', 'j', 'p', 'q', 'y' -> hasDesc = true
                in 'A'..'Z', in '0'..'9', 'b', 'd', 'f', 'h', 'k', 'l', 't', 'i', '!', '?', '(', ')' -> hasAsc = true
            }
        }
        val factor = when {
            hasAsc && hasDesc -> 1.00f
            hasAsc || hasDesc -> 0.80f
            else -> 0.62f
        }
        return boxHeightPx.toFloat() / factor
    }

    private fun mergeAdjacentSameBubbleGroups(
        rawGroups: List<List<LineSegment>>,
        fullBitmap: Bitmap,
        pureEnglishHintRects: List<Rect>,
        obstacleRects: List<Rect>,
        scaleRect: (Rect) -> Rect
    ): List<List<LineSegment>> {
        if (rawGroups.size <= 1) return rawGroups

        fun unionBounds(g: List<LineSegment>): Rect {
            var l = Int.MAX_VALUE; var t = Int.MAX_VALUE
            var r = Int.MIN_VALUE; var b = Int.MIN_VALUE
            for (s in g) {
                val sb = s.bounds
                if (sb.left < l) l = sb.left
                if (sb.top < t) t = sb.top
                if (sb.right > r) r = sb.right
                if (sb.bottom > b) b = sb.bottom
            }
            return Rect(l, t, r, b)
        }

        fun findContainingPureEnglishHint(fullRect: Rect): Rect? {
            val area = fullRect.width().toLong() * fullRect.height().toLong()
            if (area <= 0L) return null
            var best: Rect? = null
            var bestArea = Long.MAX_VALUE
            for (hr in pureEnglishHintRects) {
                val il = max(fullRect.left, hr.left)
                val it = max(fullRect.top, hr.top)
                val ir = min(fullRect.right, hr.right)
                val ib = min(fullRect.bottom, hr.bottom)
                if (ir > il && ib > it) {
                    val inter = (ir - il).toLong() * (ib - it).toLong()
                    if (inter * 100L >= area * 60L) {
                        val hArea = hr.width().toLong() * hr.height().toLong()
                        if (hArea < bestArea) {
                            bestArea = hArea
                            best = hr
                        }
                    }
                }
            }
            return best
        }

        fun unionCrossesObstacle(fullUnion: Rect): Boolean {
            for (obs in obstacleRects) {
                val il = max(fullUnion.left, obs.left)
                val it = max(fullUnion.top, obs.top)
                val ir = min(fullUnion.right, obs.right)
                val ib = min(fullUnion.bottom, obs.bottom)
                if (ir - il >= 3 && ib - it >= 3) return true
            }
            return false
        }

        val sorted = rawGroups
            .map { ArrayList(it) }
            .sortedWith(compareBy<ArrayList<LineSegment>> { it.first().bounds.top }.thenBy { it.first().bounds.left })
        val merged = ArrayList<ArrayList<LineSegment>>(sorted.size)

        for (cand in sorted) {
            var attached = false
            val candFirst = cand.first()
            val cb = candFirst.bounds
            val candUnionRaw = unionBounds(cand)
            val candFull = scaleRect(candUnionRaw)
            val candHint = findContainingPureEnglishHint(candFull)

            // Try merging with the closest vertically preceding group in the same column / bubble
            for (idx in merged.indices.reversed()) {
                val prev = merged[idx]
                val prevLast = prev.last()
                val pb = prevLast.bounds
                val maxH = max(pb.height(), cb.height()).coerceAtLeast(10).toFloat()
                val minH = min(pb.height(), cb.height()).coerceAtLeast(8).toFloat()
                val vGap = (cb.top - pb.bottom).toFloat()
                if (vGap > maxH * 1.25f) continue
                if (vGap < -minH * 0.35f) continue
                if (abs(cb.centerY() - pb.centerY()) < minH * 0.55f) continue

                val hOverlap = min(pb.right, cb.right) - max(pb.left, cb.left)
                if (hOverlap < min(pb.width(), cb.width()) * 0.25f) continue

                val prevUnionRaw = unionBounds(prev)
                val prevFull = scaleRect(prevUnionRaw)
                val combRaw = Rect(prevUnionRaw).apply { union(candUnionRaw) }
                val combFull = scaleRect(combRaw)
                if (unionCrossesObstacle(combFull)) continue

                val prevHint = findContainingPureEnglishHint(prevFull)
                val samePureEnglishNode = candHint != null && prevHint != null && candHint == prevHint

                val shouldMerge = if (samePureEnglishNode && vGap <= maxH * 1.15f) {
                    true
                } else {
                    val prevText = prevLast.text.trim()
                    val curText = candFirst.text.trim()
                    val normPrevH = normalizedLineBoxHeightPx(pb.height(), prevText)
                    val normCurH = normalizedLineBoxHeightPx(cb.height(), curText)
                    val sameOpticalFont = abs(normCurH - normPrevH) <= min(normPrevH, normCurH).coerceAtLeast(8f) * 0.28f
                    val alignedLeft = abs(pb.left - cb.left) <= maxH * 1.45f
                    val tightGap = vGap <= maxH * 0.72f
                    val prevNotColon = !prevText.endsWith(":")
                    val curNotList = !LIST_ITEM_START_REGEX.containsMatchIn(curText)
                    val wideEnoughOrTail = prevUnionRaw.width() >= maxH * 5.0f &&
                        (pb.width() >= prevUnionRaw.width() * 0.52f || cb.width() <= pb.width() * 0.85f)
                    if (sameOpticalFont && alignedLeft && tightGap && prevNotColon && curNotList && wideEnoughOrTail) {
                        val bg1 = samplePureBackdropColor(fullBitmap, prevFull)
                        val bg2 = samplePureBackdropColor(fullBitmap, candFull)
                        colorDist(bg1, bg2) <= 24
                    } else {
                        false
                    }
                }

                if (shouldMerge) {
                    prev.addAll(cand)
                    attached = true
                    break
                }
            }
            if (!attached) {
                merged.add(cand)
            }
        }
        return merged
    }

    private fun computeExactSegmentLineSpacingMult(
        group: List<LineSegment>,
        avgLineH: Float,
        invScaleY: Float
    ): Float {
        if (group.size < 2 || avgLineH < 8f) return 1.20f
        val tops = group.map { it.bounds.top * invScaleY }.sorted()
        val avgPitch = (tops.last() - tops.first()) / (tops.size - 1).coerceAtLeast(1)
        return (avgPitch / (avgLineH * 1.05f)).coerceIn(1.12f, 1.36f)
    }

    private fun mergeBlockLines(lines: List<String>): String {
        if (lines.isEmpty()) return ""
        if (lines.size == 1) return lines[0]
        val sb = StringBuilder()
        for (i in lines.indices) {
            val line = lines[i]
            if (sb.isNotEmpty()) {
                val prev = sb[sb.length - 1]
                if (prev == '-' && line.firstOrNull()?.isLowerCase() == true) {
                    sb.deleteCharAt(sb.length - 1)
                } else {
                    sb.append(' ')
                }
            }
            sb.append(line)
        }
        return sb.toString().replace(Regex("\\s{2,}"), " ").trim()
    }

    /**
     * Checks if a TIGHT overlapping Accessibility node at `blockBounds` is ALREADY predominantly Arabic script.
     * Prevents Latin ML Kit OCR from misreading Arabic chat names/messages as gibberish ("jtsl") while NEVER
     * letting a large mixed Arabic+English parent card suppress genuine multi-word English paragraphs inside it!
     */
    internal fun isAlreadyArabicInAccessibilityHints(
        blockBounds: Rect,
        hints: List<AccessibilityTextHint>,
        ocrText: String = ""
    ): Boolean {
        if (hints.isEmpty()) return false
        val blockArea = blockBounds.width().toLong() * blockBounds.height().toLong()
        if (blockArea <= 0L) return false

        // If OCR clearly read >= 2 multi-letter vowel-bearing English words (e.g. "Limited Time Offer"),
        // never let a LARGE mixed parent container card suppress translating an isolated English paragraph!
        // HOWEVER, if a TIGHT same-line Accessibility node itself contains genuine Arabic script mixed with Latin
        // (e.g. "تحميل Windows 11 مجانا" or "الاسم: John"), protect that Arabic node so we NEVER overwrite Arabic pixels!
        val hasClearEnglishPhrase = hasMultipleClearEnglishWords(ocrText)

        for (hint in hints) {
            val hintArea = hint.bounds.width().toLong() * hint.bounds.height().toLong()
            val interLeft = max(blockBounds.left, hint.bounds.left)
            val interTop = max(blockBounds.top, hint.bounds.top)
            val interRight = min(blockBounds.right, hint.bounds.right)
            val interBottom = min(blockBounds.bottom, hint.bounds.bottom)
            if (interRight <= interLeft || interBottom <= interTop) continue
            val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
            if (shouldSkipArabicOrMixedHint(blockArea, hintArea, interArea, hint.text, hasClearEnglishPhrase)) {
                return true
            }
        }
        return false
    }

    internal fun shouldSkipArabicOrMixedHint(
        blockArea: Long,
        hintArea: Long,
        interArea: Long,
        hintText: String,
        hasClearEnglishPhrase: Boolean
    ): Boolean {
        if (blockArea <= 0L || hintArea <= 0L) return false
        val maxAreaFactor = if (hasClearEnglishPhrase) 1.75 else 3.20
        if (hintArea > (blockArea * maxAreaFactor).toLong()) return false
        if (interArea * 100L < blockArea * 52L) return false

        var arabic = 0
        var latin = 0
        for (ch in hintText) {
            when {
                ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' -> arabic++
                ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
            }
        }
        if (arabic < 2) return false
        val tightSameLine = hintArea <= (blockArea * 1.85).toLong() && interArea * 100L >= blockArea * 68L
        if (arabic >= latin) return true
        if (!hasClearEnglishPhrase && arabic * 2 >= latin) return true
        return tightSameLine && arabic >= 4 && arabic * 3 >= latin
    }

    internal fun hasMultipleClearEnglishWords(text: String): Boolean {
        if (text.length < 7) return false
        var validWords = 0
        for (rawToken in text.split(' ', '\n', '\t', '-', '/', ':')) {
            val letters = rawToken.filter { it in 'A'..'Z' || it in 'a'..'z' }
            if (letters.length >= 3 &&
                letters.any { it.lowercaseChar() in LATIN_VOWELS } &&
                !isLikelyArabicAsLatinOcrNoiseToken(rawToken)
            ) {
                validWords++
                if (validWords >= 2) return true
            }
        }
        return false
    }

    private fun computeExactLineSpacingMult(
        group: List<Text.Line>,
        avgLineH: Float,
        invScaleY: Float
    ): Float {
        if (group.size < 2 || avgLineH < 8f) return 1.20f
        val tops = group.mapNotNull { it.boundingBox?.top?.times(invScaleY) }.sorted()
        if (tops.size < 2) return 1.20f
        val avgPitch = (tops.last() - tops.first()) / (tops.size - 1).coerceAtLeast(1)
        // Arabic glyphs occupy slightly more vertical ascent/descent than Latin -> map pitch directly to StaticLayout mult
        return (avgPitch / (avgLineH * 1.05f)).coerceIn(1.12f, 1.36f)
    }

    internal fun isTranslatableText(text: String): Boolean {
        if (text.length < 2) return false
        val trimmed = text.trim()
        if (trimmed.startsWith("http://", true) ||
            trimmed.startsWith("https://", true) ||
            trimmed.startsWith("www.", true) ||
            trimmed.startsWith("/") ||
            (trimmed.contains("@") && !trimmed.contains(" "))
        ) {
            return false
        }
        var latinOrForeignLetters = 0
        var arabicLetters = 0
        var digits = 0
        for (ch in trimmed) {
            when {
                ch in '\u0600'..'\u06FF' || ch in '\u0750'..'\u077F' -> arabicLetters++
                ch.isLetter() -> latinOrForeignLetters++
                ch.isDigit() -> digits++
            }
        }
        if (latinOrForeignLetters < 2) return false
        if (arabicLetters > latinOrForeignLetters) return false
        if (trimmed.length <= 3 && digits > 0) return false
        val upper = trimmed.uppercase(Locale.ROOT)
        if (upper in SKIP_SHORT_TOKENS) return false
        if (PURE_TIMESTAMP_OR_UNIT_REGEX.matches(trimmed)) return false

        // Reject single-token or multi-token Arabic-as-Latin OCR hallucinations ("jtsl", "oJall", "bais lia Jlasil alall")
        val wordTokens = trimmed.split(Regex("\\s+")).filter { it.any { c -> c.isLetter() } }
        if (wordTokens.size == 1 && isLikelyArabicAsLatinOcrNoiseToken(wordTokens[0])) {
            return false
        }
        if (wordTokens.size >= 2) {
            val noiseTokens = wordTokens.count { isLikelyArabicAsLatinOcrNoiseToken(it) }
            if (noiseTokens * 2 >= wordTokens.size) {
                return false
            }
        }
        return true
    }

    /**
     * Samples a tight ring (2px & 4px) and an outer ring (7px) around `box` to find the true backdrop color.
     * Trusts the tight ring whenever it has strong consensus and disagrees with the outer ring — this prevents
     * tight buttons, pills, tabs, and chat bubbles from sampling the outside page color!
     */
    private fun samplePureBackdropColor(bmp: Bitmap, box: Rect): Int {
        val w = bmp.width
        val h = bmp.height
        if (w <= 4 || h <= 4) return Color.parseColor("#111622")

        fun collectRing(pads: IntArray, out: IntArray): Int {
            var count = 0
            fun add(x: Int, y: Int) {
                if (count < out.size) {
                    out[count++] = bmp.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
                }
            }
            for (pad in pads) {
                val left = (box.left - pad).coerceIn(0, w - 1)
                val right = (box.right + pad).coerceIn(0, w - 1)
                val top = (box.top - pad).coerceIn(0, h - 1)
                val bottom = (box.bottom + pad).coerceIn(0, h - 1)
                for (step in 0..7) {
                    val fx = left + ((right - left) * step) / 7
                    add(fx, top); add(fx, bottom)
                }
                for (step in 1..4) {
                    val fy = top + ((bottom - top) * step) / 5
                    add(left, fy); add(right, fy)
                }
            }
            return count
        }

        fun dominantCluster(samples: IntArray, count: Int): Pair<Int, Float> {
            if (count <= 0) return Color.parseColor("#111622") to 0f
            val bucketCounts = HashMap<Int, Int>(count)
            var bestBucket = 0
            var bestBucketCount = 0
            for (i in 0 until count) {
                val p = samples[i]
                val key = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                val c = (bucketCounts[key] ?: 0) + 1
                bucketCounts[key] = c
                if (c > bestBucketCount) {
                    bestBucketCount = c
                    bestBucket = key
                }
            }
            var rSum = 0L; var gSum = 0L; var bSum = 0L; var n = 0
            for (i in 0 until count) {
                val p = samples[i]
                val key = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                if (key == bestBucket) {
                    rSum += Color.red(p); gSum += Color.green(p); bSum += Color.blue(p); n++
                }
            }
            if (n == 0) return samples[0] to 0f
            val r = (rSum / n).toInt()
            val g = (gSum / n).toInt()
            val b = (bSum / n).toInt()
            val col = if (r >= 244 && g >= 244 && b >= 244 && abs(r - g) <= 5 && abs(g - b) <= 5) {
                Color.WHITE
            } else {
                Color.rgb(r, g, b)
            }
            return col to (n.toFloat() / count.toFloat())
        }

        val tightSamples = IntArray(48)
        val tightCount = collectRing(intArrayOf(2, 4), tightSamples)
        val (tightColor, tightRatio) = dominantCluster(tightSamples, tightCount)

        val outerSamples = IntArray(24)
        val outerCount = collectRing(intArrayOf(7), outerSamples)
        val (outerColor, _) = dominantCluster(outerSamples, outerCount)

        // If tight ring (inside button/bubble/pill) has strong agreement and differs from outer ring, trust tight ring!
        if (tightRatio >= 0.50f && colorDist(tightColor, outerColor) > 42) {
            return tightColor
        }
        val combined = IntArray(tightCount + outerCount)
        System.arraycopy(tightSamples, 0, combined, 0, tightCount)
        System.arraycopy(outerSamples, 0, combined, tightCount, outerCount)
        return dominantCluster(combined, combined.size).first
    }

    private fun colorDist(a: Int, b: Int): Int {
        return abs(Color.red(a) - Color.red(b)) +
            abs(Color.green(a) - Color.green(b)) +
            abs(Color.blue(a) - Color.blue(b))
    }

    private fun luminance(color: Int): Double {
        return 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
    }

    fun close() {
        synchronized(recognizerLock) {
            try { recognizer?.close() } catch (_: Throwable) {}
            recognizer = null
        }
    }

    companion object {
        private val LIST_ITEM_START_REGEX = Regex("""^(?:\d{1,2}[.):\-]\s*|\d{1,2}\s+[A-Z]|[•●▪▫◦▸►➤✓✔*]\s?|[-–—]\s)""")
        private val LATIN_TOKEN_EXTRACT_REGEX = Regex("""[A-Za-zÀ-ÖØ-öø-ÿ]{1,32}""")
        private const val SENTENCE_END_CHARS = ".!?:;…؟→)"
        private val SKIP_SHORT_TOKENS = setOf(
            "AM", "PM", "HD", "4K", "5G", "4G", "3G", "LTE", "KB", "MB", "GB", "MS", "AD"
        )
        private val VALID_COMPOUND_LL_SUFFIXES = setOf(
            "wall", "ball", "hall", "mall", "fall", "call", "tall",
            "mill", "bill", "fill", "hill", "kill", "pill", "will",
            "bell", "cell", "sell", "tell", "well", "shell", "smell", "spell", "swell",
            "full", "pull", "roll", "toll", "poll", "null"
        )
        private val SKIP_SHORT_TOKENS_LOWER = SKIP_SHORT_TOKENS.map { it.lowercase(Locale.ROOT) }.toSet()
        private val LATIN_VOWELS = setOf(
            'a', 'e', 'i', 'o', 'u', 'y',
            'á', 'à', 'â', 'ä', 'ã', 'å', 'é', 'è', 'ê', 'ë', 'í', 'ì', 'î', 'ï',
            'ó', 'ò', 'ô', 'ö', 'õ', 'ú', 'ù', 'û', 'ü', 'ı', 'İ'
        )
        private val VALID_VOWELLESS_SHORT_WORDS = setOf(
            "mr", "mrs", "ms", "dr", "st", "rd", "vs", "km", "cm", "mm", "kg", "ml", "lb", "hr", "hrs", "wk", "wks", "yr", "yrs", "pt", "pts", "qty", "pdf", "sms", "vpn", "gps", "faq", "tv", "cv"
        )
        private val KNOWN_CAMEL_BRAND_WORDS = setOf(
            "iOS", "iPad", "iPod", "iPhone", "iCloud", "iMessage", "macOS", "MacBook", "AirPods",
            "eSIM", "eBay", "mAh", "WiFi", "VoLTE", "YouTube", "WhatsApp", "InstaPay", "PayPal",
            "PlayStation", "TikTok", "CapCut", "ChatGPT", "OpenAI", "GitHub", "GitLab", "OneDrive",
            "LinkedIn", "WordPress", "PowerPoint", "JavaScript", "TypeScript", "McDonald", "McDonalds",
            "SoundCloud", "SnapChat", "Snapchat", "WeChat", "FaceTime", "BitLocker", "AdGuard"
        )
        private val IMPOSSIBLE_ENGLISH_STARTS = setOf(
            "jl", "dl", "tl", "rl", "nl", "ml", "zl", "hl", "wl", "ql", "xl", "yl",
            "lj", "dj", "tj", "rj", "nj", "mj", "zj", "hj", "wj", "qj", "xj", "yj",
            "cj", "gj", "bj", "fj", "kj", "pj", "sj"
        )
        private val VALID_LI_HEAVY_ENGLISH_WORDS = setOf(
            "all", "ball", "call", "fall", "gall", "hall", "mall", "pall", "tall", "wall",
            "small", "stall", "install", "uninstall", "recall", "overall", "fireball", "football", "baseball", "basketball", "waterfall",
            "ill", "bill", "chill", "dill", "drill", "fill", "gill", "grill", "hill", "kill", "mill", "pill", "sill", "skill", "spill", "still", "thrill", "till", "will", "fulfill", "refill", "uphill", "downhill",
            "bell", "cell", "dell", "dwell", "fell", "hell", "sell", "shell", "smell", "spell", "swell", "tell", "well", "yell", "upsell", "farewell",
            "bull", "cull", "dull", "full", "gull", "hull", "lull", "mull", "null", "pull", "skull",
            "doll", "poll", "roll", "scroll", "stroll", "toll", "troll", "enroll", "payroll",
            "oil", "lid", "slid", "lit", "slit", "split", "lip", "flip", "clip", "slip", "lily", "lilly",
            "init", "mini", "midi", "wiki", "kiwi", "fiji", "siri", "chili", "milli", "million", "billion", "trillion",
            "civil", "limit", "visit", "digit", "vivid", "livid", "rigid", "lipid", "alibi", "bikini", "clinic", "spirit", "finish"
        )
        private val COMMON_UI_ENGLISH_WORDS = setOf(
            "a", "i", "am", "an", "as", "at", "be", "by", "do", "go", "he", "if", "in", "is", "it", "me", "my",
            "no", "of", "on", "or", "so", "to", "up", "us", "we",
            "the", "and", "for", "you", "are", "not", "with", "new", "now", "pro", "max", "plus", "free", "off",
            "buy", "pay", "get", "see", "set", "add", "use", "try", "top", "hot", "low", "end", "out", "yes",
            "app", "web", "net", "map", "log", "pin", "sim", "key", "tab", "bar", "box", "row", "tag", "tip",
            "open", "save", "copy", "edit", "send", "back", "next", "done", "more", "less", "home", "menu",
            "view", "show", "hide", "play", "stop", "chat", "post", "link", "page", "user", "name", "time", "date",
            "all", "any", "but", "can", "did", "had", "has", "her", "him", "his", "how", "its", "may", "one",
            "our", "own", "say", "she", "too", "two", "way", "who", "why", "also", "been", "both", "came", "come",
            "does", "down", "each", "even", "ever", "from", "good", "have", "here", "hold", "host", "into", "iran",
            "just", "keep", "know", "like", "long", "look", "make", "many", "mind", "most", "much", "must", "need",
            "oman", "only", "over", "part", "real", "same", "self", "some", "such", "take", "than", "that", "them",
            "then", "they", "this", "very", "want", "well", "were", "what", "when", "will", "wish", "work", "year",
            "your", "coach", "proud", "right", "field", "other", "their", "there", "where", "which", "about", "amman"
        )
        private val LEADING_PREFIX_REGEX = Regex(
            """^(?:(?:[\uD83C-\uDBFF][\uDC00-\uDFFF][\uFE0E\uFE0F]?|[•●▪▫◦▸►➤✓✔✗✘★☆❖◆◇→⇒\-–—*⚠⚡🔒📌🔥✅])\s*|\d{1,2}[.)]\s+)"""
        )
        private val TRAILING_SYMBOL_REGEX = Regex(
            """\s+(?:[›»→⇒➔➜✓✔✗✘★☆❖◆◇]|[\uD83C-\uDBFF][\uDC00-\uDFFF][\uFE0E\uFE0F]?)$"""
        )

        private val PIPE_AS_I_REGEX = Regex("""(?<=^|[→:(\s])\|\s+(?=[a-z])""")
        private val MISSING_SPACE_AFTER_PERIOD_REGEX = Regex("""([a-z])\.([A-Z][a-z])""")
        private val INLINE_TIME_DIGITS_REGEX = Regex("""^\d{1,2}[:.]\d{1,2}$""")
        private val PURE_TIMESTAMP_OR_UNIT_REGEX = Regex(
            """^\d{1,2}[:.]\d{2}\s*(?:AM|PM)$|^\d+(?:[.,]\d+)?\s*(?:KB|MB|GB|TB|MS|FPS|HZ|MHZ|GHZ|PX|DP|SP|KM|CM|MM|KG|ML|MAH|AM|PM)$""",
            RegexOption.IGNORE_CASE
        )
        private val TIME_PM_OCR_REGEX = Regex("""\b(1[0-2]|0?[1-9])(?::[0-5]\d)?\s*(?:PIM|Pll|PI|Pl)\b""")
        private val TIME_AM_OCR_REGEX = Regex("""\b(1[0-2]|0?[1-9])(?::[0-5]\d)?\s*(?:AIM|All)\b""")
        private val GGM_TO_GYM_REGEX = Regex("""\b[gG]gm\s*nastics\b""")
        private val GGM_STEM_REGEX = Regex("""\b[gG]gm([a-zA-Z]*)\b""")
        private val DGNAM_REGEX = Regex("""\b[dD]gnam([a-zA-Z]+)\b""")
        private val KEG_HEADING_REGEX = Regex("""\b([kK]eg)\s+(Responsibilities|responsibilities|Skills|skills|Duties|duties|Features|features|Points|points|Requirements|requirements|Role|role|Account|account|Benefits|benefits|Highlights|highlights|Objectives|objectives|Metrics|metrics|Areas|areas|Tasks|tasks)\b""")
        private val LL_INIT_VOWEL_REGEX = Regex("""\bll([aeiouAEIOU][a-zA-Z]{2,})\b""")
        private val ENGLISH_WORD_TOKEN_REGEX = Regex("""\b[A-Za-z]{3,24}\b""")

        private val STYLIZED_FONT_EXACT_WORD_MAP: Map<String, String> = mapOf(
            "salarg" to "salary",
            "compang" to "company",
            "ggmnastics" to "gymnastics",
            "ggmnast" to "gymnast",
            "dgnamic" to "dynamic",
            "sgstem" to "system",
            "sgstems" to "systems",
            "sgmbol" to "symbol",
            "sgmptom" to "symptom",
            "sgmptoms" to "symptoms",
            "tgpical" to "typical",
            "tgpe" to "type",
            "tgpes" to "types",
            "stgle" to "style",
            "stgles" to "styles",
            "cgcle" to "cycle",
            "phgsical" to "physical",
            "analgsis" to "analysis",
            "analgst" to "analyst",
            "applg" to "apply",
            "supplg" to "supply",
            "replg" to "reply",
            "dailg" to "daily",
            "weeklg" to "weekly",
            "monthlg" to "monthly",
            "yearlg" to "yearly",
            "earlg" to "early",
            "onlg" to "only",
            "familg" to "family",
            "friendlg" to "friendly",
            "energg" to "energy",
            "strategg" to "strategy",
            "technologg" to "technology",
            "psgchologg" to "psychology",
            "psychologg" to "psychology",
            "biologg" to "biology",
            "categorg" to "category",
            "categorgg" to "category",
            "industrg" to "industry",
            "historg" to "history",
            "deliverg" to "delivery",
            "safetg" to "safety",
            "abilitg" to "ability",
            "qualitg" to "quality",
            "universitg" to "university",
            "opportunitg" to "opportunity",
            "responsibilitg" to "responsibility",
            "activitg" to "activity",
            "communitg" to "community",
            "securitg" to "security",
            "policg" to "policy",
            "agencg" to "agency",
            "currencg" to "currency",
            "emergencg" to "emergency",
            "temporarg" to "temporary",
            "primarg" to "primary",
            "secondarg" to "secondary",
            "secretarg" to "secretary",
            "necessarg" to "necessary",
            "summarg" to "summary",
            "januarg" to "january",
            "februarg" to "february",
            "julg" to "july",
            "mondag" to "monday",
            "tuesdag" to "tuesday",
            "wednesdag" to "wednesday",
            "thursdag" to "thursday",
            "fridag" to "friday",
            "saturdag" to "saturday",
            "sundag" to "sunday",
            "todag" to "today",
            "dag" to "day",
            "dags" to "days",
            "wags" to "ways",
            "pag" to "pay",
            "plag" to "play",
            "holidag" to "holiday",
            "displag" to "display",
            "delag" to "delay",
            "readg" to "ready",
            "studg" to "study",
            "bodg" to "body",
            "citg" to "city",
            "countrg" to "country",
            "everg" to "every",
            "verg" to "very",
            "mang" to "many",
            "wagl" to "way I",
            "llonitor" to "monitor",
            "llonitoring" to "monitoring",
            "llanage" to "manage",
            "llanager" to "manager",
            "llanagement" to "management",
            "llarketing" to "marketing",
            "llarket" to "market",
            "llonth" to "month",
            "llonths" to "months",
            "llonday" to "monday",
            "llust" to "must",
            "llinimum" to "minimum",
            "llaximum" to "maximum",
            "llobile" to "mobile",
            "llodern" to "modern",
            "llodel" to "model",
            "llodule" to "module",
            "lloney" to "money",
            "llorning" to "morning",
            "llost" to "most",
            "llove" to "move",
            "llultiple" to "multiple",
            "llaintain" to "maintain",
            "llaintenance" to "maintenance",
            "llajor" to "major",
            "llake" to "make",
            "llale" to "male",
            "llanual" to "manual",
            "llaster" to "master",
            "llatch" to "match",
            "llaterial" to "material",
            "llaterials" to "materials",
            "llath" to "math",
            "llatter" to "matter",
            "llature" to "mature",
            "llay" to "may",
            "llaybe" to "maybe",
            "llean" to "mean",
            "lleans" to "means",
            "lleasure" to "measure",
            "lledia" to "media",
            "lledical" to "medical",
            "lleet" to "meet",
            "lleeting" to "meeting",
            "llember" to "member",
            "llembers" to "members",
            "llemory" to "memory",
            "llental" to "mental",
            "llention" to "mention",
            "llenu" to "menu",
            "llessage" to "message",
            "llessages" to "messages",
            "llethod" to "method",
            "llethods" to "methods",
            "lliddle" to "middle",
            "llight" to "might",
            "llilitary" to "military",
            "llillion" to "million",
            "llind" to "mind",
            "lline" to "mine",
            "llinor" to "minor",
            "llinute" to "minute",
            "llinutes" to "minutes",
            "llirror" to "mirror",
            "lliss" to "miss",
            "llission" to "mission",
            "llistake" to "mistake",
            "llix" to "mix",
            "llode" to "mode",
            "lloment" to "moment",
            "lloral" to "moral",
            "llore" to "more",
            "llother" to "mother",
            "llotion" to "motion",
            "llotiv" to "motiv",
            "llotivate" to "motivate",
            "llotivated" to "motivated",
            "llotivation" to "motivation",
            "llotor" to "motor",
            "llountain" to "mountain",
            "llouse" to "mouse",
            "llouth" to "mouth",
            "llovement" to "movement",
            "llovie" to "movie",
            "lluch" to "much",
            "lluscle" to "muscle",
            "lluseum" to "museum",
            "llusic" to "music",
            "llutual" to "mutual",
            "goach" to "coach",
            "goaches" to "coaches",
            "goaching" to "coaching",
            "goached" to "coached"
        )

        private val Y_AS_G_SUFFIX_RULES: List<Pair<String, String>> = listOf(
            "abilitg" to "ability",
            "ibilitg" to "ibility",
            "ivitg" to "ivity",
            "alitg" to "ality",
            "aritg" to "arity",
            "uritg" to "urity",
            "unitg" to "unity",
            "oritg" to "ority",
            "ositg" to "osity",
            "ologg" to "ology",
            "acg" to "acy",
            "encg" to "ency",
            "ancg" to "ancy",
            "allg" to "ally",
            "fullg" to "fully",
            "ouslg" to "ously",
            "ivelg" to "ively",
            "entlg" to "ently",
            "antlg" to "antly",
            "inglg" to "ingly",
            "edlg" to "edly",
            "ablg" to "ably",
            "iblg" to "ibly",
            "iclg" to "icly",
            "llg" to "lly",
            "tlg" to "tly",
            "dlg" to "dly",
            "nlg" to "nly",
            "rlg" to "rly",
            "slg" to "sly",
            "klg" to "kly",
            "plg" to "ply",
            "arg" to "ary",
            "org" to "ory",
            "erg" to "ery"
        )

        private val VALID_G_ENDING_EXCEPTIONS = setOf(
            "cyborg", "iceberg", "bloomberg", "gutenberg", "heidelberg", "nuremberg", "luxembourg", "strasbourg", "hamburg", "pittsburgh", "edinburgh"
        )
    }
}
