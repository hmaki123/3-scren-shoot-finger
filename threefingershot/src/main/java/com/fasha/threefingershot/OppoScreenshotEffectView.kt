package com.fasha.threefingershot

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared layout metrics for the floating screenshot preview thumbnail so the
 * OPPO ColorOS shrink-and-glide animation lands pixel-exact on `thumbnailFrame`.
 */
internal data class FloatingPreviewMetrics(
    val windowX: Int,
    val windowY: Int,
    val windowTop: Int = 0,
    val thumbnailLeft: Float,
    val thumbnailTop: Float,
    val thumbnailRight: Float,
    val thumbnailBottom: Float,
    val framePaddingPx: Float,
    val outerCornerRadiusPx: Float,
    val innerCornerRadiusPx: Float
)

/**
 * Per-frame evaluated visual parameters for the OPPO ColorOS screenshot effect.
 * Pure Kotlin (no Android framework calls required to compute) for deterministic unit testing.
 */
internal data class OppoEffectFrameState(
    val cardLeft: Float,
    val cardTop: Float,
    val cardRight: Float,
    val cardBottom: Float,
    val borderThicknessPx: Float,
    val outerRadiusPx: Float,
    val innerRadiusPx: Float,
    val scrimAlpha: Int,
    val shadowAlpha: Int,
    val shadowOffsetYPx: Float,
    val shadowSpreadPx: Float,
    val edgeFlashAlpha: Int,
    val edgeFlashStrokePx: Float,
    val shutterFlashAlpha: Int,
    val frameWhiteMix: Float,
    val sheenAlpha: Int,
    val sheenSlide: Float,
    val srcCropProgress: Float
)

internal data class IntRectBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/**
 * Pure animation math for the OPPO ColorOS screenshot animation:
 * 1. Instant crisp white edge-border + soft camera shutter flash + physical card lift.
 * 2. Fluid Aquamorphic shrink-and-glide along a graceful organic arc directly into
 *    the exact floating preview thumbnail slot with a subtle glossy sheen sweep.
 * 3. Smooth border transition from pure ColorOS white into the obsidian glass preview
 *    frame and rock-steady hold during cross-fade handoff.
 */
internal object OppoScreenshotAnimationMath {

    const val DURATION_MS: Long = 390L
    const val HANDOFF_PROGRESS: Float = 0.85f
    const val FALLBACK_CLEANUP_DELAY_MS: Long = 520L

    // Exact layout constants matching `floating_screenshot_preview.xml`
    private const val WINDOW_MARGIN_START_DP = 6f
    private const val WINDOW_OFFSET_Y_DP = -90f
    private const val ROOT_PADDING_START_DP = 10f
    private const val ROOT_PADDING_VERTICAL_DP = 14f
    private const val THUMB_WIDTH_PORTRAIT_DP = 102f
    private const val THUMB_HEIGHT_PORTRAIT_DP = 210f
    private const val THUMB_WIDTH_LANDSCAPE_DP = 172f
    private const val THUMB_HEIGHT_LANDSCAPE_DP = 106f
    private const val THUMB_PADDING_DP = 2f
    private const val THUMB_OUTER_RADIUS_DP = 17f
    private const val THUMB_INNER_RADIUS_DP = 15f

    private fun dpToPxInt(dp: Float, density: Float): Int = (dp * density + 0.5f).toInt()

    fun computePreviewMetrics(
        screenW: Int,
        screenH: Int,
        density: Float,
        isRtl: Boolean
    ): FloatingPreviewMetrics {
        val safeW = screenW.coerceAtLeast(1)
        val safeH = screenH.coerceAtLeast(1)
        val isLandscape = safeW > safeH
        val windowX = (WINDOW_MARGIN_START_DP * density).toInt()
        val rawDefaultY = (WINDOW_OFFSET_Y_DP * density).toInt()

        val padStart = dpToPxInt(ROOT_PADDING_START_DP, density)
        val padVertical = dpToPxInt(ROOT_PADDING_VERTICAL_DP, density)
        val thumbW = dpToPxInt(if (isLandscape) THUMB_WIDTH_LANDSCAPE_DP else THUMB_WIDTH_PORTRAIT_DP, density)
        val thumbH = dpToPxInt(if (isLandscape) THUMB_HEIGHT_LANDSCAPE_DP else THUMB_HEIGHT_PORTRAIT_DP, density)
        val rootH = thumbH + (padVertical * 2)

        val maxUpShift = minOf(safeH / 4, ((safeH - rootH) / 2).coerceAtLeast(0))
        val windowY = rawDefaultY.coerceIn(-maxUpShift, 0)

        val windowTop = (safeH - rootH) / 2 + windowY
        val thumbTop = (windowTop + padVertical).toFloat()
        val thumbBottom = thumbTop + thumbH.toFloat()

        val thumbLeft: Float
        val thumbRight: Float
        if (isRtl) {
            thumbRight = (safeW - windowX - padStart).toFloat()
            thumbLeft = thumbRight - thumbW.toFloat()
        } else {
            thumbLeft = (windowX + padStart).toFloat()
            thumbRight = thumbLeft + thumbW.toFloat()
        }

        return FloatingPreviewMetrics(
            windowX = windowX,
            windowY = windowY,
            windowTop = windowTop,
            thumbnailLeft = thumbLeft,
            thumbnailTop = thumbTop,
            thumbnailRight = thumbRight,
            thumbnailBottom = thumbBottom,
            framePaddingPx = dpToPxInt(THUMB_PADDING_DP, density).toFloat(),
            outerCornerRadiusPx = THUMB_OUTER_RADIUS_DP * density,
            innerCornerRadiusPx = THUMB_INNER_RADIUS_DP * density
        )
    }

    fun computeCenterCropSrcBounds(
        bitmapWidth: Int,
        bitmapHeight: Int,
        targetInnerWidth: Float,
        targetInnerHeight: Float
    ): IntRectBounds {
        val bw = bitmapWidth.coerceAtLeast(1)
        val bh = bitmapHeight.coerceAtLeast(1)
        val tw = targetInnerWidth.coerceAtLeast(1f)
        val th = targetInnerHeight.coerceAtLeast(1f)

        val bmpAspect = bw.toFloat() / bh.toFloat()
        val dstAspect = tw / th

        return if (bmpAspect > dstAspect) {
            val cropW = (bh * dstAspect).roundToInt().coerceIn(1, bw)
            val left = ((bw - cropW) / 2).coerceAtLeast(0)
            IntRectBounds(left, 0, (left + cropW).coerceAtMost(bw), bh)
        } else {
            val cropH = (bw / dstAspect).roundToInt().coerceIn(1, bh)
            val top = ((bh - cropH) / 2).coerceAtLeast(0)
            IntRectBounds(0, top, bw, (top + cropH).coerceAtMost(bh))
        }
    }

    fun interpolateSrcBounds(
        bitmapWidth: Int,
        bitmapHeight: Int,
        targetCrop: IntRectBounds,
        t: Float
    ): IntRectBounds {
        val c = t.coerceIn(0f, 1f)
        val bw = bitmapWidth.coerceAtLeast(1)
        val bh = bitmapHeight.coerceAtLeast(1)
        val left = lerp(0f, targetCrop.left.toFloat(), c).roundToInt().coerceIn(0, bw - 1)
        val top = lerp(0f, targetCrop.top.toFloat(), c).roundToInt().coerceIn(0, bh - 1)
        val right = lerp(bw.toFloat(), targetCrop.right.toFloat(), c).roundToInt().coerceIn(left + 1, bw)
        val bottom = lerp(bh.toFloat(), targetCrop.bottom.toFloat(), c).roundToInt().coerceIn(top + 1, bh)
        return IntRectBounds(left, top, right, bottom)
    }

    internal class MutableOppoEffectFrameState {
        var cardLeft: Float = 0f
        var cardTop: Float = 0f
        var cardRight: Float = 0f
        var cardBottom: Float = 0f
        var borderThicknessPx: Float = 0f
        var outerRadiusPx: Float = 0f
        var innerRadiusPx: Float = 0f
        var scrimAlpha: Int = 0
        var shadowAlpha: Int = 0
        var shadowOffsetYPx: Float = 0f
        var shadowSpreadPx: Float = 0f
        var edgeFlashAlpha: Int = 0
        var edgeFlashStrokePx: Float = 0f
        var shutterFlashAlpha: Int = 0
        var frameWhiteMix: Float = 0f
        var sheenAlpha: Int = 0
        var sheenSlide: Float = 0f
        var srcCropProgress: Float = 0f
    }

    fun evaluateFrame(
        progress: Float,
        screenW: Float,
        screenH: Float,
        density: Float,
        metrics: FloatingPreviewMetrics
    ): OppoEffectFrameState {
        val out = MutableOppoEffectFrameState()
        evaluateFrameInto(progress, screenW, screenH, density, metrics, out)
        return OppoEffectFrameState(
            cardLeft = out.cardLeft,
            cardTop = out.cardTop,
            cardRight = out.cardRight,
            cardBottom = out.cardBottom,
            borderThicknessPx = out.borderThicknessPx,
            outerRadiusPx = out.outerRadiusPx,
            innerRadiusPx = out.innerRadiusPx,
            scrimAlpha = out.scrimAlpha,
            shadowAlpha = out.shadowAlpha,
            shadowOffsetYPx = out.shadowOffsetYPx,
            shadowSpreadPx = out.shadowSpreadPx,
            edgeFlashAlpha = out.edgeFlashAlpha,
            edgeFlashStrokePx = out.edgeFlashStrokePx,
            shutterFlashAlpha = out.shutterFlashAlpha,
            frameWhiteMix = out.frameWhiteMix,
            sheenAlpha = out.sheenAlpha,
            sheenSlide = out.sheenSlide,
            srcCropProgress = out.srcCropProgress
        )
    }

    internal fun evaluateFrameInto(
        progress: Float,
        screenW: Float,
        screenH: Float,
        density: Float,
        metrics: FloatingPreviewMetrics,
        out: MutableOppoEffectFrameState
    ) {
        val p = progress.coerceIn(0f, 1f)
        val w = screenW.coerceAtLeast(1f)
        val h = screenH.coerceAtLeast(1f)

        // Stage 1: Instant physical lift off the display so the crisp OPPO white frame snaps in
        val liftT = easeOutCubic((p / 0.16f).coerceIn(0f, 1f))
        val liftInsetX = w * 0.036f * liftT
        val liftInsetY = h * 0.024f * liftT
        val liftedW = (w - 2f * liftInsetX).coerceAtLeast(1f)
        val liftedH = (h - 2f * liftInsetY).coerceAtLeast(1f)
        val liftedCx = w * 0.5f
        val liftedCy = h * 0.5f

        // Stage 2: Continuous ColorOS Aquamorphic shrink & organic curved glide into thumbnail slot
        // Overlaps lift smoothly [0.09..0.84], holding rock-steady [0.84..1.00] for flicker-free handoff
        val glideU = ((p - 0.09f) / 0.75f).coerceIn(0f, 1f)
        val glideT = cubicBezier(glideU, 0.20f, 0.86f, 0.22f, 1.0f)
        val glideTX = cubicBezier(glideU, 0.17f, 0.89f, 0.21f, 1.0f)
        val glideTY = cubicBezier(glideU, 0.25f, 0.82f, 0.24f, 1.0f)

        val targetW = (metrics.thumbnailRight - metrics.thumbnailLeft).coerceAtLeast(1f)
        val targetH = (metrics.thumbnailBottom - metrics.thumbnailTop).coerceAtLeast(1f)
        val targetCx = (metrics.thumbnailLeft + metrics.thumbnailRight) * 0.5f
        val targetCy = (metrics.thumbnailTop + metrics.thumbnailBottom) * 0.5f

        // Subtle organic vertical arc during mid-flight (zero offset at start & end)
        val arcLiftY = -12f * density * sin(glideU * PI).toFloat()

        // Whisper-soft tactile cushion right before seating, arriving at exact 1.000 by p = 0.84
        val cushionScale = if (glideU in 0.72f..0.999f) {
            val cu = (glideU - 0.72f) / 0.28f
            1f - 0.016f * sin(cu * PI).toFloat()
        } else {
            1f
        }

        val curW = (lerp(liftedW, targetW, glideT) * cushionScale).coerceAtLeast(1f)
        val curH = (lerp(liftedH, targetH, glideT) * cushionScale).coerceAtLeast(1f)
        val curCx = lerp(liftedCx, targetCx, glideTX)
        val curCy = lerp(liftedCy, targetCy, glideTY) + arcLiftY

        val cardLeft = curCx - curW * 0.5f
        val cardTop = curCy - curH * 0.5f
        val cardRight = curCx + curW * 0.5f
        val cardBottom = curCy + curH * 0.5f

        // Sleek thin jet-black bezel thickness: 0 -> ~2.2dp at lift -> exact integer framePaddingPx at landing
        val peakBorderPx = 2.2f * density
        val borderPx = if (p <= 0.12f) {
            peakBorderPx * easeOutCubic(p / 0.12f)
        } else {
            lerp(peakBorderPx, metrics.framePaddingPx, glideT)
        }.coerceIn(0f, minOf(curW, curH) * 0.25f)

        // Corner radius: 0 -> 28dp screen-like lift corners -> exact 17dp thumbnail corners
        val liftedOuterRadius = 28f * density * liftT
        val outerRadius = lerp(liftedOuterRadius, metrics.outerCornerRadiusPx, glideT)
        val innerRadius = if (glideT >= 0.999f) {
            metrics.innerCornerRadiusPx
        } else {
            (outerRadius - borderPx).coerceAtLeast(0f)
        }

        // Translucent obsidian backdrop behind the flying card: lifts card cleanly then clears mid-flight
        val scrimFactor = when {
            p < 0.10f -> easeOutCubic(p / 0.10f)
            p < 0.52f -> 1f - easeOutCubic((p - 0.10f) / 0.42f)
            else -> 0f
        }
        val scrimAlpha = (scrimFactor * 68f).roundToInt().coerceIn(0, 255)

        // Elevated drop shadow underneath the floating photo card
        val shadowFactor = when {
            p < 0.02f -> 0f
            p < 0.14f -> easeOutCubic((p - 0.02f) / 0.12f)
            p < 0.76f -> 1f
            p < 0.88f -> lerp(1f, 0.52f, (p - 0.76f) / 0.12f)
            else -> 0.52f
        }
        val shadowAlpha = (shadowFactor * 74f).roundToInt().coerceIn(0, 255)
        val shadowOffsetYPx = lerp(9f * density, 4f * density, glideT)
        val shadowSpreadPx = lerp(6f * density, 2.5f * density, glideT)

        // Sleek thin jet-black edge-border around display perimeter [0.00..0.22]
        val edgeFlashFactor = when {
            p < 0.035f -> easeOutCubic(p / 0.035f)
            p < 0.22f -> {
                val u = (p - 0.035f) / 0.185f
                (1f - u) * (1f - u)
            }
            else -> 0f
        }
        val edgeFlashAlpha = (edgeFlashFactor * 225f).roundToInt().coerceIn(0, 255)
        val edgeFlashStrokePx = lerp(3.0f * density, 1.1f * density, (p / 0.22f).coerceIn(0f, 1f))

        // Subtle camera shutter glint inside the captured photo [0.00..0.16] (never washes screen white)
        val shutterFactor = when {
            p < 0.035f -> easeOutCubic(p / 0.035f)
            p < 0.16f -> {
                val u = (p - 0.035f) / 0.125f
                (1f - u) * (1f - u)
            }
            else -> 0f
        }
        val shutterFlashAlpha = (shutterFactor * 38f).roundToInt().coerceIn(0, 255)

        // ColorOS pure-white frame throughout flight, smoothly blending to obsidian-glass dock frame on landing
        val frameWhiteMix = when {
            p <= 0.64f -> 1f
            p < 0.85f -> 1f - easeInOutCubic((p - 0.64f) / 0.21f)
            else -> 0f
        }

        // Subtle diagonal glossy sheen sweeping across the photo card [0.08..0.44]
        val sheenU = ((p - 0.08f) / 0.36f).coerceIn(0f, 1f)
        val sheenActive = p in 0.08f..0.44f
        val sheenAlpha = if (sheenActive) {
            (sin(sheenU * PI).toFloat() * 58f).roundToInt().coerceIn(0, 255)
        } else {
            0
        }

        out.cardLeft = cardLeft
        out.cardTop = cardTop
        out.cardRight = cardRight
        out.cardBottom = cardBottom
        out.borderThicknessPx = borderPx
        out.outerRadiusPx = outerRadius
        out.innerRadiusPx = innerRadius
        out.scrimAlpha = scrimAlpha
        out.shadowAlpha = shadowAlpha
        out.shadowOffsetYPx = shadowOffsetYPx
        out.shadowSpreadPx = shadowSpreadPx
        out.edgeFlashAlpha = edgeFlashAlpha
        out.edgeFlashStrokePx = edgeFlashStrokePx
        out.shutterFlashAlpha = shutterFlashAlpha
        out.frameWhiteMix = frameWhiteMix
        out.sheenAlpha = sheenAlpha
        out.sheenSlide = sheenU
        out.srcCropProgress = glideT
    }

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    fun easeInOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return if (c < 0.5f) {
            4f * c * c * c
        } else {
            val f = -2f * c + 2f
            1f - (f * f * f) * 0.5f
        }
    }

    /**
     * Exact cubic Bézier timing curve matching Android PathInterpolator(x1, y1, x2, y2).
     */
    fun cubicBezier(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val cx = x.coerceIn(0f, 1f)
        if (cx <= 0f) return 0f
        if (cx >= 1f) return 1f

        // Solve Bx(t) = cx for parameter t in [0, 1] using Newton-Raphson with safe clamping
        var t = cx
        val ax = 3f * x1 - 3f * x2 + 1f
        val bx = 3f * x2 - 6f * x1
        val dx = 3f * x1

        for (i in 0 until 6) {
            val xt = ((ax * t + bx) * t + dx) * t - cx
            if (abs(xt) < 1e-5f) break
            val dxdt = (3f * ax * t + 2f * bx) * t + dx
            if (abs(dxdt) < 1e-5f) break
            t = (t - xt / dxdt).coerceIn(0f, 1f)
        }

        val ay = 3f * y1 - 3f * y2 + 1f
        val by = 3f * y2 - 6f * y1
        val dy = 3f * y1
        return ((ay * t + by) * t + dy) * t
    }
}

/**
 * Zero-allocation 60/90/120fps Canvas overlay rendering the authentic OPPO ColorOS
 * white-flash + white-framed shrink-and-glide screenshot effect straight into the
 * floating preview thumbnail slot.
 */
internal class OppoScreenshotEffectView(
    context: Context,
    private var frameBitmap: Bitmap?,
    private val density: Float,
    private val previewMetrics: FloatingPreviewMetrics
) : View(context) {

    private var progress: Float = 0.01f
    private var firstDrawNotified: Boolean = false
    var onFirstDraw: (() -> Unit)? = null

    // Pre-allocated paints (zero per-frame allocations in onDraw)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val frameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val frameStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.85f * density
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val edgeFlashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#090B0A")
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sheenShader = LinearGradient(
        0f, 0f, 180f * density, 90f * density,
        intArrayOf(
            Color.argb(0, 255, 255, 255),
            Color.argb(255, 255, 255, 255),
            Color.argb(0, 255, 255, 255)
        ),
        floatArrayOf(0f, 0.5f, 1f),
        Shader.TileMode.CLAMP
    ).also { sheenPaint.shader = it }
    private val bitmapMatrix = Matrix()
    private val sheenMatrix = Matrix()

    // Pre-allocated geometry
    private val cardRect = RectF()
    private val innerRect = RectF()
    private val shadowRect = RectF()
    private val edgeRect = RectF()
    private val innerClipPath = Path()
    private val frameState = OppoScreenshotAnimationMath.MutableOppoEffectFrameState()

    // Exact match to bg_screenshot_frame (#FF0B0D0C) for zero-seam handoff
    private val obsidianFrameR = 0x0B
    private val obsidianFrameG = 0x0D
    private val obsidianFrameB = 0x0C

    @Volatile
    private var softwareFallbackBitmap: Bitmap? = null

    fun setProgress(p: Float) {
        progress = p.coerceIn(0f, 1f)
        invalidate()
    }

    fun release() {
        frameBitmap = null
        onFirstDraw = null
        val sw = softwareFallbackBitmap
        softwareFallbackBitmap = null
        if (sw != null && !sw.isRecycled) {
            try { sw.recycle() } catch (_: Throwable) {}
        }
    }

    private fun resolveSoftwareFallback(source: Bitmap): Bitmap? {
        softwareFallbackBitmap?.takeIf { !it.isRecycled }?.let { return it }
        return try {
            source.copy(Bitmap.Config.ARGB_8888, false)?.also { softwareFallbackBitmap = it }
        } catch (_: Throwable) {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = frameBitmap ?: return
        if (bmp.isRecycled || width <= 0 || height <= 0) return

        if (!firstDrawNotified) {
            firstDrawNotified = true
            val cb = onFirstDraw
            onFirstDraw = null
            if (cb != null) {
                postOnAnimation(cb)
            }
        }

        val w = width.toFloat()
        val h = height.toFloat()

        val state = frameState
        OppoScreenshotAnimationMath.evaluateFrameInto(
            progress = progress,
            screenW = w,
            screenH = h,
            density = density,
            metrics = previewMetrics,
            out = state
        )

        // 1. Soft dark backdrop scrim for 3D separation during lift & early flight
        if (state.scrimAlpha > 0) {
            scrimPaint.alpha = state.scrimAlpha
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
        }

        // 2. Signature OPPO crisp white display-edge flash at capture instant
        if (state.edgeFlashAlpha > 0) {
            edgeFlashPaint.strokeWidth = state.edgeFlashStrokePx
            edgeFlashPaint.alpha = state.edgeFlashAlpha
            val halfStroke = state.edgeFlashStrokePx * 0.5f
            edgeRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)
            canvas.drawRoundRect(edgeRect, 14f * density, 14f * density, edgeFlashPaint)
        }

        cardRect.set(state.cardLeft, state.cardTop, state.cardRight, state.cardBottom)

        // 3. Multi-layer soft elevation shadow beneath the flying photo card
        if (state.shadowAlpha > 0) {
            val baseAlpha = state.shadowAlpha
            val spread = state.shadowSpreadPx
            val dy = state.shadowOffsetYPx

            // Outer ambient halo shadow
            shadowRect.set(
                cardRect.left - spread * 1.45f,
                cardRect.top + dy * 0.65f,
                cardRect.right + spread * 1.45f,
                cardRect.bottom + dy * 1.45f + spread
            )
            shadowPaint.alpha = (baseAlpha * 0.32f).roundToInt()
            canvas.drawRoundRect(
                shadowRect,
                state.outerRadiusPx + spread * 0.9f,
                state.outerRadiusPx + spread * 0.9f,
                shadowPaint
            )

            // Mid soft shadow
            shadowRect.set(
                cardRect.left - spread * 0.75f,
                cardRect.top + dy * 0.5f,
                cardRect.right + spread * 0.75f,
                cardRect.bottom + dy + spread * 0.5f
            )
            shadowPaint.alpha = (baseAlpha * 0.52f).roundToInt()
            canvas.drawRoundRect(
                shadowRect,
                state.outerRadiusPx + spread * 0.4f,
                state.outerRadiusPx + spread * 0.4f,
                shadowPaint
            )

            // Tight key shadow
            shadowRect.set(
                cardRect.left - spread * 0.25f,
                cardRect.top + dy * 0.35f,
                cardRect.right + spread * 0.25f,
                cardRect.bottom + dy * 0.65f
            )
            shadowPaint.alpha = (baseAlpha * 0.75f).roundToInt()
            canvas.drawRoundRect(
                shadowRect,
                state.outerRadiusPx + 1.5f * density,
                state.outerRadiusPx + 1.5f * density,
                shadowPaint
            )
        }

        // 4. Sleek Jet-Black Frame throughout flight, smoothly matching bg_screenshot_frame (#FF0B0D0C) on landing
        val blackFlightMix = state.frameWhiteMix.coerceIn(0f, 1f)
        val frameR = OppoScreenshotAnimationMath.lerp(obsidianFrameR.toFloat(), 8f, blackFlightMix).roundToInt()
        val frameG = OppoScreenshotAnimationMath.lerp(obsidianFrameG.toFloat(), 9f, blackFlightMix).roundToInt()
        val frameB = OppoScreenshotAnimationMath.lerp(obsidianFrameB.toFloat(), 9f, blackFlightMix).roundToInt()
        frameFillPaint.color = Color.argb(255, frameR, frameG, frameB)
        canvas.drawRoundRect(cardRect, state.outerRadiusPx, state.outerRadiusPx, frameFillPaint)

        // Hairline obsidian rim around the card matching bg_screenshot_frame (#26FFFFFF) on landing
        val rimAlpha = OppoScreenshotAnimationMath.lerp(38f, 26f, blackFlightMix).roundToInt()
        frameStrokePaint.color = Color.argb(rimAlpha, 255, 255, 255)
        canvas.drawRoundRect(cardRect, state.outerRadiusPx, state.outerRadiusPx, frameStrokePaint)

        // 5. Crisp full-resolution screenshot drawn with exact floating-point ImageView CENTER_CROP matrix (0px shift!)
        val pad = state.borderThicknessPx
        innerRect.set(
            cardRect.left + pad,
            cardRect.top + pad,
            (cardRect.right - pad).coerceAtLeast(cardRect.left + pad + 1f),
            (cardRect.bottom - pad).coerceAtLeast(cardRect.top + pad + 1f)
        )

        val inW = innerRect.width()
        val inH = innerRect.height()
        val bwF = bmp.width.coerceAtLeast(1).toFloat()
        val bhF = bmp.height.coerceAtLeast(1).toFloat()

        val fitScaleX = inW / bwF
        val fitScaleY = inH / bhF

        // Exact AOSP ImageView.ScaleType.CENTER_CROP matrix math at landing
        val cropScale: Float
        var cropDx = 0f
        var cropDy = 0f
        if (bwF * inH > inW * bhF) {
            cropScale = inH / bhF
            cropDx = ((inW - bwF * cropScale) * 0.5f).roundToInt().toFloat()
        } else {
            cropScale = inW / bwF
            cropDy = ((inH - bhF * cropScale) * 0.5f).roundToInt().toFloat()
        }

        val ct = state.srcCropProgress.coerceIn(0f, 1f)
        val curSx = OppoScreenshotAnimationMath.lerp(fitScaleX, cropScale, ct)
        val curSy = OppoScreenshotAnimationMath.lerp(fitScaleY, cropScale, ct)
        val curTx = innerRect.left + OppoScreenshotAnimationMath.lerp(0f, cropDx, ct)
        val curTy = innerRect.top + OppoScreenshotAnimationMath.lerp(0f, cropDy, ct)

        bitmapMatrix.reset()
        bitmapMatrix.setScale(curSx, curSy)
        bitmapMatrix.postTranslate(curTx, curTy)

        innerClipPath.reset()
        innerClipPath.addRoundRect(
            innerRect,
            state.innerRadiusPx,
            state.innerRadiusPx,
            Path.Direction.CW
        )

        val saveCount = canvas.save()
        try {
            canvas.clipPath(innerClipPath)
            val isHardwareBmp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                bmp.config == Bitmap.Config.HARDWARE
            val drawBmp = if (!canvas.isHardwareAccelerated && isHardwareBmp) {
                resolveSoftwareFallback(bmp)
            } else {
                bmp
            }
            if (drawBmp != null && !drawBmp.isRecycled) {
                try {
                    canvas.drawBitmap(drawBmp, bitmapMatrix, bitmapPaint)
                } catch (_: Throwable) {
                    if (drawBmp === bmp && isHardwareBmp) {
                        val fallback = resolveSoftwareFallback(bmp)
                        if (fallback != null && !fallback.isRecycled) {
                            try {
                                canvas.drawBitmap(fallback, bitmapMatrix, bitmapPaint)
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }

            // 6. Clean OPPO camera-shutter flash veil inside the photo
            if (state.shutterFlashAlpha > 0) {
                flashPaint.alpha = state.shutterFlashAlpha
                canvas.drawRect(innerRect, flashPaint)
            }

            // 7. Delicate diagonal glossy glass sheen sweeping across the shrinking screenshot
            if (state.sheenAlpha > 0) {
                val tx = OppoScreenshotAnimationMath.lerp(
                    innerRect.left - 180f * density,
                    innerRect.right,
                    state.sheenSlide
                )
                val ty = OppoScreenshotAnimationMath.lerp(
                    innerRect.top - 90f * density,
                    innerRect.bottom,
                    state.sheenSlide
                )
                sheenMatrix.reset()
                sheenMatrix.setTranslate(tx, ty)
                sheenShader.setLocalMatrix(sheenMatrix)
                sheenPaint.alpha = state.sheenAlpha
                canvas.drawRect(innerRect, sheenPaint)
            }
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }
}

/**
 * Drop-in [BitmapDrawable] wrapper that renders zero-copy GPU [Bitmap.Config.HARDWARE] bitmaps
 * at full speed on hardware-accelerated canvases while safely falling back to an ARGB_8888 copy
 * if Android or an OEM falls back to software rendering on a service overlay window.
 */
internal class HardwareSafeBitmapDrawable(
    private val res: Resources,
    bitmap: Bitmap
) : BitmapDrawable(res, bitmap) {

    @Volatile
    private var softwareFallback: BitmapDrawable? = null

    override fun draw(canvas: Canvas) {
        val bmp = bitmap ?: return
        if (bmp.isRecycled) return
        val isHardwareBmp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bmp.config == Bitmap.Config.HARDWARE
        if (canvas.isHardwareAccelerated || !isHardwareBmp) {
            try {
                super.draw(canvas)
                return
            } catch (_: Throwable) {
                if (!isHardwareBmp) return
            }
        }
        val fallback = getOrCreateSoftwareFallback(bmp) ?: return
        fallback.bounds = bounds
        fallback.alpha = alpha
        fallback.colorFilter = colorFilter
        fallback.gravity = gravity
        try {
            fallback.draw(canvas)
        } catch (_: Throwable) {}
    }

    private fun getOrCreateSoftwareFallback(source: Bitmap): BitmapDrawable? {
        softwareFallback?.let { existing ->
            val fbBmp = existing.bitmap
            if (fbBmp != null && !fbBmp.isRecycled) return existing
        }
        val copied = try {
            source.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            null
        } ?: return null
        return BitmapDrawable(res, copied).also { softwareFallback = it }
    }

    fun releaseFallback() {
        val fb = softwareFallback
        softwareFallback = null
        val fbBmp = fb?.bitmap
        if (fbBmp != null && !fbBmp.isRecycled) {
            try { fbBmp.recycle() } catch (_: Throwable) {}
        }
    }
}

