package com.fasha.threefingershot

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Flagship Screenshot Crop, Zoom & Privacy-Blur Editor View.
 *
 * Key engineering invariants:
 * - All annotations and crop bounds live in ORIGINAL BITMAP COORDINATES so rotation,
 *   resizing, and pinch-to-zoom NEVER drift strokes or privacy blur off target.
 * - Privacy mosaic blur uses a tiny (~15KB) nearest-neighbor downscaled bitmap with
 *   isFilterBitmap=false so it is generated deterministically (<2ms) with zero OOM risk
 *   and NEVER falls back to unblurred source pixels on export.
 * - Export allocates ONLY the cropped (w x h) output bitmap instead of duplicating the
 *   entire 14,000px scrolling screenshot in RAM.
 */
class CropImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class EditMode {
        CROP,
        PAN,
        PEN,
        HIGHLIGHTER,
        BLUR
    }

    enum class StrokeSize(val penWidthDp: Float, val highlighterWidthDp: Float, val blurWidthDp: Float) {
        THIN(3.5f, 16f, 22f),
        MEDIUM(7.5f, 26f, 36f),
        THICK(15f, 40f, 54f)
    }

    data class AnnotationPath(
        val bitmapPath: Path,
        val mode: EditMode,
        val color: Int,
        val strokeWidthBmpPx: Float
    )

    private enum class Handle {
        NONE,
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT,
        EDGE_LEFT, EDGE_TOP, EDGE_RIGHT, EDGE_BOTTOM,
        CENTER
    }

    private val density = resources.displayMetrics.density

    private var sourceBitmap: Bitmap? = null
    private var safeInsetTopPx = (72f * density)
    private var safeInsetBottomPx = (118f * density)
    private var safeInsetLeftPx = (16f * density)
    private var safeInsetRightPx = (16f * density)

    // Base fit rect (zoom=1) in view space
    private val baseFitBounds = RectF()
    // Current crop rect in ORIGINAL BITMAP pixel coordinates
    private val cropRectBmp = RectF()
    // Mapped crop rect & image bounds in current zoomed/panned view space
    private val viewImageBounds = RectF()
    private val viewCropRect = RectF()

    // Zoom & pan state (applied on top of baseFitBounds)
    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private val minZoom = 1f
    private val maxZoom = 6f

    private val bmpToViewMatrix = Matrix()
    private val viewToBmpMatrix = Matrix()
    private val tempPoint = FloatArray(2)
    private val tempPath = Path()

    var currentMode: EditMode = EditMode.CROP
        private set

    var currentColor: Int = Color.parseColor("#FF4D4D")
        private set

    var currentStrokeSize: StrokeSize = StrokeSize.MEDIUM
        private set

    var onStateChanged: (() -> Unit)? = null

    private val annotations = mutableListOf<AnnotationPath>()
    private sealed interface HistoryEntry {
        data class Stroke(val item: AnnotationPath) : HistoryEntry
        data class Crop(val before: RectF, val after: RectF) : HistoryEntry
    }
    private val undoHistory = mutableListOf<HistoryEntry>()
    private val redoHistory = mutableListOf<HistoryEntry>()
    private val cropBeforeDrag = RectF()
    private var activeBitmapPath: Path? = null
    private var activePathMoved = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    // Hardware-safe GPU tiles (<= 4096px tall) so 14,000px scrolling screenshots NEVER exceed GL_MAX_TEXTURE_SIZE (8192 on Mali-G52)
    private data class DisplayTile(val bitmap: Bitmap, val topY: Int, val bottomY: Int)
    private val SAFE_GPU_TILE_PX = 4096
    private var displayTiles: List<DisplayTile> = emptyList()
    private val visibleBmpRect = RectF()

    // Lightweight (~15KB) nearest-neighbor mosaic bitmap for guaranteed privacy blur
    @Volatile private var mosaicBitmap: Bitmap? = null
    @Volatile private var mosaicShader: BitmapShader? = null
    private val shaderMatrix = Matrix()
    private val mosaicLock = Any()

    // Paints
    private val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val highlighterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val highlighterLayerPaint = Paint().apply {
        alpha = 96
    }

    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isFilterBitmap = false
    }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
        isDither = true
    }

    private val bgPaint = Paint().apply {
        color = Color.parseColor("#0A0D14")
        style = Paint.Style.FILL
    }

    private val dimPaint = Paint().apply {
        color = Color.parseColor("#99000000")
        style = Paint.Style.FILL
    }

    private val borderTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B010141C")
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
    }

    private val handleOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0A0D14")
        style = Paint.Style.STROKE
        strokeWidth = 5.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#44FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }

    private val touchRadius = 38f * density
    private val minCropViewPx = 32f * density

    private var activeHandle = Handle.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastBmpX = 0f
    private var lastBmpY = 0f
    private var isMultiTouchActive = false
    private var isSingleFingerPanning = false
    private var suppressDrawUntilAllUp = false
    private var panPointerId = MotionEvent.INVALID_POINTER_ID
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var lastMultiFocusX = 0f
    private var lastMultiFocusY = 0f
    private var handledDoubleTap = false

    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private var zoomAnimator: ValueAnimator? = null

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentMode != EditMode.CROP && currentMode != EditMode.PAN) return false
                if (sourceBitmap == null || baseFitBounds.isEmpty) return false
                if (currentMode == EditMode.CROP && !isZoomed() &&
                    getHitHandle(e.x, e.y, includeCenter = false) != Handle.NONE
                ) {
                    return false
                }
                handledDoubleTap = true
                activeHandle = Handle.NONE
                isSingleFingerPanning = false
                panPointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
                scroller.forceFinished(true)

                if (zoomScale > 1.05f) {
                    animateZoomTo(1f, 0f, 0f)
                } else {
                    val safeW = (width - safeInsetLeftPx - safeInsetRightPx).coerceAtLeast(80f)
                    val widthFillZoom = safeW / baseFitBounds.width().coerceAtLeast(1f)
                    val targetZoom = max(2.5f, widthFillZoom).coerceAtMost(effectiveMaxZoom())
                    val cx = baseFitBounds.centerX()
                    val cy = baseFitBounds.centerY()
                    val rawPanX = -(e.x - cx) * targetZoom
                    val rawPanY = -(e.y - cy) * targetZoom
                    val (maxPX, maxPY) = maxPanBoundsForScale(targetZoom)
                    animateZoomTo(
                        targetZoom,
                        rawPanX.coerceIn(-maxPX, maxPX),
                        rawPanY.coerceIn(-maxPY, maxPY)
                    )
                }
                return true
            }
        }
    )

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scroller.forceFinished(true)
                zoomAnimator?.cancel()
                activeHandle = Handle.NONE
                activeBitmapPath = null
                activePointerId = MotionEvent.INVALID_POINTER_ID
                isSingleFingerPanning = false
                panPointerId = MotionEvent.INVALID_POINTER_ID
                isMultiTouchActive = true
                suppressDrawUntilAllUp = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isNaN() || factor.isInfinite()) return false
                val oldScale = zoomScale
                val newScale = (oldScale * factor).coerceIn(minZoom, effectiveMaxZoom())
                val ratio = newScale / oldScale

                val focusX = detector.focusX
                val focusY = detector.focusY
                val cx = baseFitBounds.centerX()
                val cy = baseFitBounds.centerY()
                // Pure focal-point scale (centroid translation dx/dy is applied continuously in onTouchEvent)
                panX = (panX - (focusX - cx)) * ratio + (focusX - cx)
                panY = (panY - (focusY - cy)) * ratio + (focusY - cy)
                zoomScale = newScale
                clampPanAndRebuildMatrices()
                invalidate()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                updateGestureExclusion()
                onStateChanged?.invoke()
            }
        }
    ).apply {
        isQuickScaleEnabled = false
    }

    fun setSafeInsets(topPx: Int, bottomPx: Int, leftPx: Int, rightPx: Int) {
        safeInsetTopPx = topPx.toFloat().coerceAtLeast(16f * density)
        safeInsetBottomPx = bottomPx.toFloat().coerceAtLeast(24f * density)
        safeInsetLeftPx = leftPx.toFloat().coerceAtLeast(12f * density)
        safeInsetRightPx = rightPx.toFloat().coerceAtLeast(12f * density)
        calculateBaseFitBounds()
        invalidate()
    }

    fun setMode(mode: EditMode) {
        currentMode = mode
        activeHandle = Handle.NONE
        activeBitmapPath = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        isSingleFingerPanning = false
        panPointerId = MotionEvent.INVALID_POINTER_ID
        suppressDrawUntilAllUp = false
        recycleVelocityTracker()
        onStateChanged?.invoke()
        invalidate()
    }

    fun isZoomed(): Boolean = zoomScale > 1.001f

    fun setColor(color: Int) {
        currentColor = color
        invalidate()
    }

    fun setStrokeSize(size: StrokeSize) {
        currentStrokeSize = size
        invalidate()
    }

    fun canUndo(): Boolean = undoHistory.isNotEmpty()
    fun canRedo(): Boolean = redoHistory.isNotEmpty()

    fun isCropped(): Boolean {
        val bmp = sourceBitmap ?: return false
        if (cropRectBmp.isEmpty) return false
        return cropRectBmp.left > 2f ||
            cropRectBmp.top > 2f ||
            cropRectBmp.right < bmp.width - 2f ||
            cropRectBmp.bottom < bmp.height - 2f
    }

    fun hasUnsavedChanges(): Boolean = annotations.isNotEmpty() || isCropped()

    fun undo(): Boolean {
        if (undoHistory.isEmpty()) return false
        val entry = undoHistory.removeAt(undoHistory.lastIndex)
        when (entry) {
            is HistoryEntry.Stroke -> {
                val idx = annotations.lastIndexOf(entry.item)
                if (idx >= 0) annotations.removeAt(idx)
            }
            is HistoryEntry.Crop -> {
                cropRectBmp.set(entry.before)
                clampPanAndRebuildMatrices()
                updateGestureExclusion()
            }
        }
        redoHistory.add(entry)
        onStateChanged?.invoke()
        invalidate()
        return true
    }

    fun redo(): Boolean {
        if (redoHistory.isEmpty()) return false
        val entry = redoHistory.removeAt(redoHistory.lastIndex)
        when (entry) {
            is HistoryEntry.Stroke -> {
                annotations.add(entry.item)
            }
            is HistoryEntry.Crop -> {
                cropRectBmp.set(entry.after)
                clampPanAndRebuildMatrices()
                updateGestureExclusion()
            }
        }
        undoHistory.add(entry)
        onStateChanged?.invoke()
        invalidate()
        return true
    }

    fun resetCrop() {
        val bmp = sourceBitmap ?: return
        scroller.forceFinished(true)
        zoomAnimator?.cancel()
        val hadCrop = isCropped()
        val prevCrop = if (hadCrop) RectF(cropRectBmp) else null
        cropRectBmp.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        if (prevCrop != null) {
            undoHistory.add(HistoryEntry.Crop(prevCrop, RectF(cropRectBmp)))
            redoHistory.clear()
        }
        zoomScale = 1f
        panX = 0f
        panY = 0f
        clampPanAndRebuildMatrices()
        updateGestureExclusion()
        onStateChanged?.invoke()
        invalidate()
    }

    private fun buildDisplayTilesIfNeeded(bmp: Bitmap) {
        releaseDisplayTiles()
        if (bmp.height <= SAFE_GPU_TILE_PX && bmp.width <= SAFE_GPU_TILE_PX) return
        val tiles = ArrayList<DisplayTile>((bmp.height / SAFE_GPU_TILE_PX) + 2)
        var y = 0
        while (y < bmp.height) {
            val h = min(SAFE_GPU_TILE_PX, bmp.height - y)
            val slice = try {
                Bitmap.createBitmap(bmp, 0, y, bmp.width, h)
            } catch (t: Throwable) {
                Log.e("CropImageView", "Failed creating display tile at y=$y", t)
                releaseDisplayTiles()
                return
            }
            tiles.add(DisplayTile(slice, y, y + h))
            y += h
        }
        displayTiles = tiles
    }

    private fun releaseDisplayTiles() {
        val old = displayTiles
        displayTiles = emptyList()
        for (t in old) {
            if (t.bitmap !== sourceBitmap && !t.bitmap.isRecycled) {
                try { t.bitmap.recycle() } catch (_: Exception) {}
            }
        }
    }

    fun setBitmap(bitmap: Bitmap) {
        releaseResources()
        sourceBitmap = bitmap
        annotations.clear()
        undoHistory.clear()
        redoHistory.clear()
        activeBitmapPath = null
        zoomScale = 1f
        panX = 0f
        panY = 0f
        cropRectBmp.set(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        buildDisplayTilesIfNeeded(bitmap)
        calculateBaseFitBounds()
        onStateChanged?.invoke()
        requestLayout()
        invalidate()
    }

    /**
     * Generates a compact (~15KB) downscaled bitmap used with nearest-neighbor scaling
     * (isFilterBitmap = false) for crisp, deterministic mosaic privacy blur.
     * Safe to call from both UI thread and background export thread.
     */
    private fun getOrCreateMosaicBitmap(bmp: Bitmap): Bitmap? {
        mosaicBitmap?.let { existing ->
            if (!existing.isRecycled) return existing
        }
        synchronized(mosaicLock) {
            mosaicBitmap?.let { existing ->
                if (!existing.isRecycled) return existing
            }
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
            return try {
                val blockSize = (min(bmp.width, bmp.height) / 36f).coerceIn(18f, 34f)
                val downW = (bmp.width / blockSize).roundToInt().coerceIn(8, 96)
                val downH = (bmp.height / blockSize).roundToInt().coerceIn(8, 360)
                val small = Bitmap.createScaledBitmap(bmp, downW, downH, false)
                val ownedSmall = if (small === bmp) {
                    bmp.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    small
                }
                mosaicBitmap = ownedSmall
                mosaicShader = BitmapShader(ownedSmall, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                ownedSmall
            } catch (t: Throwable) {
                Log.e("CropImageView", "Failed creating privacy mosaic bitmap", t)
                null
            }
        }
    }

    fun releaseResources() {
        scroller.forceFinished(true)
        zoomAnimator?.cancel()
        zoomAnimator = null
        recycleVelocityTracker()
        releaseDisplayTiles()
        synchronized(mosaicLock) {
            blurPaint.shader = null
            mosaicShader = null
            val bmp = mosaicBitmap
            mosaicBitmap = null
            if (bmp != null && bmp !== sourceBitmap && !bmp.isRecycled) {
                try { bmp.recycle() } catch (_: Exception) {}
            }
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            panX = scroller.currX.toFloat()
            panY = scroller.currY.toFloat()
            clampPanAndRebuildMatrices()
            postInvalidateOnAnimation()
        }
    }

    private fun initVelocityTracker(event: MotionEvent) {
        recycleVelocityTracker()
        velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
    }

    private fun recycleVelocityTracker() {
        try { velocityTracker?.recycle() } catch (_: Exception) {}
        velocityTracker = null
    }

    private fun animateZoomTo(targetZoom: Float, targetPanX: Float, targetPanY: Float) {
        zoomAnimator?.cancel()
        val startZoom = zoomScale
        val startPanX = panX
        val startPanY = panY
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                zoomScale = startZoom + (targetZoom - startZoom) * t
                panX = startPanX + (targetPanX - startPanX) * t
                panY = startPanY + (targetPanY - startPanY) * t
                clampPanAndRebuildMatrices()
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    updateGestureExclusion()
                    onStateChanged?.invoke()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        releaseResources()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        calculateBaseFitBounds()
        updateGestureExclusion()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) {
            calculateBaseFitBounds()
            updateGestureExclusion()
        }
    }

    private fun calculateBaseFitBounds() {
        val bmp = sourceBitmap ?: return
        if (width <= 0 || height <= 0 || bmp.width <= 0 || bmp.height <= 0) return

        val availW = (width - safeInsetLeftPx - safeInsetRightPx).coerceAtLeast(80f)
        val availH = (height - safeInsetTopPx - safeInsetBottomPx).coerceAtLeast(80f)

        val bmpW = bmp.width.toFloat()
        val bmpH = bmp.height.toFloat()
        val scale = min(availW / bmpW, availH / bmpH)
        val drawnW = bmpW * scale
        val drawnH = bmpH * scale

        val left = safeInsetLeftPx + (availW - drawnW) / 2f
        val top = safeInsetTopPx + (availH - drawnH) / 2f
        baseFitBounds.set(left, top, left + drawnW, top + drawnH)

        if (cropRectBmp.isEmpty) {
            cropRectBmp.set(0f, 0f, bmpW, bmpH)
        }
        clampPanAndRebuildMatrices()
    }

    private fun effectiveMaxZoom(): Float {
        if (baseFitBounds.isEmpty || width <= 0 || height <= 0) return maxZoom
        val safeW = (width - safeInsetLeftPx - safeInsetRightPx).coerceAtLeast(80f)
        val safeH = (height - safeInsetTopPx - safeInsetBottomPx).coerceAtLeast(80f)
        val fillWZoom = safeW / baseFitBounds.width().coerceAtLeast(1f)
        val fillHZoom = safeH / baseFitBounds.height().coerceAtLeast(1f)
        val aspectBoost = max(fillWZoom, fillHZoom) * 3.5f
        return max(maxZoom, aspectBoost).coerceAtMost(42f)
    }

    private fun maxPanBoundsForScale(scale: Float): Pair<Float, Float> {
        if (baseFitBounds.isEmpty || scale <= 1.001f) return Pair(0f, 0f)
        val safeW = (width - safeInsetLeftPx - safeInsetRightPx).coerceAtLeast(1f)
        val safeH = (height - safeInsetTopPx - safeInsetBottomPx).coerceAtLeast(1f)
        val scaledW = baseFitBounds.width() * scale
        val scaledH = baseFitBounds.height() * scale
        val edgePad = (24f * density) * ((scale - 1f) / 0.25f).coerceIn(0f, 1f)
        val overflowX = (scaledW - safeW) / 2f
        val overflowY = (scaledH - safeH) / 2f
        val maxPanX = if (overflowX > 0f) overflowX + edgePad else 0f
        val maxPanY = if (overflowY > 0f) overflowY + edgePad else 0f
        return Pair(maxPanX, maxPanY)
    }

    private fun clampPanAndRebuildMatrices() {
        val bmp = sourceBitmap ?: return
        if (baseFitBounds.isEmpty) return

        if (zoomScale <= 1.001f) {
            zoomScale = 1f
            panX = 0f
            panY = 0f
        } else {
            val (maxPanX, maxPanY) = maxPanBoundsForScale(zoomScale)
            panX = panX.coerceIn(-maxPanX, maxPanX)
            panY = panY.coerceIn(-maxPanY, maxPanY)
        }

        val baseScale = baseFitBounds.width() / bmp.width.toFloat()
        val cx = baseFitBounds.centerX()
        val cy = baseFitBounds.centerY()

        bmpToViewMatrix.reset()
        bmpToViewMatrix.postScale(baseScale, baseScale)
        bmpToViewMatrix.postTranslate(baseFitBounds.left, baseFitBounds.top)
        bmpToViewMatrix.postScale(zoomScale, zoomScale, cx, cy)
        bmpToViewMatrix.postTranslate(panX, panY)
        bmpToViewMatrix.invert(viewToBmpMatrix)

        viewImageBounds.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        bmpToViewMatrix.mapRect(viewImageBounds)

        viewCropRect.set(cropRectBmp)
        bmpToViewMatrix.mapRect(viewCropRect)
    }

    private fun currentViewScale(): Float {
        val bmp = sourceBitmap ?: return 1f
        if (bmp.width <= 0 || viewImageBounds.width() <= 0f) return 1f
        return viewImageBounds.width() / bmp.width.toFloat()
    }

    private fun viewToBitmapPoint(vx: Float, vy: Float): Pair<Float, Float> {
        tempPoint[0] = vx
        tempPoint[1] = vy
        viewToBmpMatrix.mapPoints(tempPoint)
        return Pair(tempPoint[0], tempPoint[1])
    }

    private fun updateGestureExclusion() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val w = width
            val h = height
            if (w > 0 && h > 0) {
                val edgeW = (48f * density).toInt()
                val maxEdgeTotalPx = (180f * density).toInt()
                val padPx = (24f * density).toInt()
                val bandPx = (maxEdgeTotalPx / 2).coerceAtLeast(1)

                val topY = viewCropRect.top.toInt()
                val botY = viewCropRect.bottom.toInt()
                val rects = mutableListOf<Rect>()

                if (viewCropRect.isEmpty || (botY - topY + padPx * 2) <= maxEdgeTotalPx) {
                    val cY = if (viewCropRect.isEmpty) h / 2 else viewCropRect.centerY().toInt()
                    val half = maxEdgeTotalPx / 2
                    val rTop = (cY - half).coerceIn(0, (h - maxEdgeTotalPx).coerceAtLeast(0))
                    val rBot = (rTop + maxEdgeTotalPx).coerceAtMost(h)
                    rects.add(Rect(0, rTop, edgeW, rBot))
                    rects.add(Rect(w - edgeW, rTop, w, rBot))
                } else {
                    val tTop = (topY - padPx).coerceIn(0, (h - bandPx).coerceAtLeast(0))
                    val tBot = (tTop + bandPx).coerceAtMost(h)
                    val bBot = (botY + padPx).coerceIn(bandPx.coerceAtMost(h), h)
                    val bTop = (bBot - bandPx).coerceAtLeast(tBot)
                    rects.add(Rect(0, tTop, edgeW, tBot))
                    rects.add(Rect(w - edgeW, tTop, w, tBot))
                    if (bBot > bTop) {
                        rects.add(Rect(0, bTop, edgeW, bBot))
                        rects.add(Rect(w - edgeW, bTop, w, bBot))
                    }
                }
                systemGestureExclusionRects = rects
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = sourceBitmap ?: return
        if (bmp.isRecycled || viewImageBounds.isEmpty) return

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // 1. Draw image (using <= 4096px GPU tiles when tall!) + clipped bitmap-space annotations
        canvas.save()
        canvas.clipRect(viewImageBounds)
        val tiles = displayTiles
        if (tiles.isEmpty()) {
            canvas.drawBitmap(bmp, bmpToViewMatrix, bitmapPaint)
        } else {
            visibleBmpRect.set(0f, 0f, width.toFloat(), height.toFloat())
            viewToBmpMatrix.mapRect(visibleBmpRect)
            val visTop = visibleBmpRect.top - 16f
            val visBot = visibleBmpRect.bottom + 16f
            canvas.save()
            canvas.concat(bmpToViewMatrix)
            for (tile in tiles) {
                if (tile.bottomY >= visTop && tile.topY <= visBot && !tile.bitmap.isRecycled) {
                    canvas.drawBitmap(tile.bitmap, 0f, tile.topY.toFloat(), bitmapPaint)
                }
            }
            canvas.restore()
        }

        val needsBlurShader = currentMode == EditMode.BLUR || annotations.any { it.mode == EditMode.BLUR }
        val currentMosaic = if (needsBlurShader) getOrCreateMosaicBitmap(bmp) else null
        val shader = if (needsBlurShader) mosaicShader else null
        if (shader != null && currentMosaic != null && !currentMosaic.isRecycled &&
            currentMosaic.width > 0 && currentMosaic.height > 0
        ) {
            shaderMatrix.reset()
            shaderMatrix.setScale(
                bmp.width.toFloat() / currentMosaic.width.toFloat(),
                bmp.height.toFloat() / currentMosaic.height.toFloat()
            )
            shader.setLocalMatrix(shaderMatrix)
        }

        // Render all annotations directly in bitmap space via bmpToViewMatrix!
        // Consecutive HIGHLIGHTER strokes share a translucent screen-clipped layer so strokes never alpha-compound!
        canvas.concat(bmpToViewMatrix)
        var inHighlighterLayer = false
        fun closeHighlighterLayerIfOpen() {
            if (inHighlighterLayer) {
                canvas.restore()
                inHighlighterLayer = false
            }
        }
        fun renderStrokeWithLayering(stroke: AnnotationPath) {
            if (stroke.mode == EditMode.HIGHLIGHTER) {
                if (!inHighlighterLayer) {
                    canvas.saveLayer(null, highlighterLayerPaint)
                    inHighlighterLayer = true
                }
                val c = stroke.color
                highlighterPaint.color = Color.rgb(Color.red(c), Color.green(c), Color.blue(c))
                highlighterPaint.strokeWidth = stroke.strokeWidthBmpPx
                canvas.drawPath(stroke.bitmapPath, highlighterPaint)
            } else {
                closeHighlighterLayerIfOpen()
                drawBitmapSpaceAnnotation(canvas, stroke, shader)
            }
        }
        for (item in annotations) {
            renderStrokeWithLayering(item)
        }
        activeBitmapPath?.let { p ->
            val strokeBmpPx = currentStrokeWidthInBitmapPx()
            renderStrokeWithLayering(AnnotationPath(p, currentMode, currentColor, strokeBmpPx))
        }
        closeHighlighterLayerIfOpen()
        canvas.restore()

        if (viewCropRect.isEmpty) return
        val drawRect = viewCropRect

        // 2. Dim outside the crop frame
        canvas.save()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            canvas.clipOutRect(drawRect)
        } else {
            @Suppress("DEPRECATION")
            canvas.clipRect(drawRect, Region.Op.DIFFERENCE)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
        canvas.restore()

        // 3. Crop border (track + crisp dashed line)
        canvas.drawRect(drawRect, borderTrackPaint)
        canvas.drawRect(drawRect, borderPaint)

        // 4. Rule-of-thirds grid in CROP mode
        if (currentMode == EditMode.CROP && drawRect.width() > 72f * density && drawRect.height() > 72f * density) {
            val oneThirdW = drawRect.width() / 3f
            val oneThirdH = drawRect.height() / 3f
            canvas.drawLine(drawRect.left + oneThirdW, drawRect.top, drawRect.left + oneThirdW, drawRect.bottom, gridPaint)
            canvas.drawLine(drawRect.left + oneThirdW * 2f, drawRect.top, drawRect.left + oneThirdW * 2f, drawRect.bottom, gridPaint)
            canvas.drawLine(drawRect.left, drawRect.top + oneThirdH, drawRect.right, drawRect.top + oneThirdH, gridPaint)
            canvas.drawLine(drawRect.left, drawRect.top + oneThirdH * 2f, drawRect.right, drawRect.top + oneThirdH * 2f, gridPaint)
        }

        // 5. Flagship L-shaped corner brackets & edge midpoint pills (in CROP mode)
        if (currentMode == EditMode.CROP) {
            drawCropHandles(canvas, drawRect)
        }
    }

    private fun drawCropHandles(canvas: Canvas, r: RectF) {
        val arm = min(20f * density, min(r.width(), r.height()) * 0.28f).coerceAtLeast(8f * density)
        tempPath.reset()
        // Top-left L
        tempPath.moveTo(r.left, r.top + arm)
        tempPath.lineTo(r.left, r.top)
        tempPath.lineTo(r.left + arm, r.top)
        // Top-right L
        tempPath.moveTo(r.right - arm, r.top)
        tempPath.lineTo(r.right, r.top)
        tempPath.lineTo(r.right, r.top + arm)
        // Bottom-left L
        tempPath.moveTo(r.left, r.bottom - arm)
        tempPath.lineTo(r.left, r.bottom)
        tempPath.lineTo(r.left + arm, r.bottom)
        // Bottom-right L
        tempPath.moveTo(r.right - arm, r.bottom)
        tempPath.lineTo(r.right, r.bottom)
        tempPath.lineTo(r.right, r.bottom - arm)

        // Midpoint edge pills when box is wide/tall enough
        val pillHalf = (11f * density).coerceAtMost(min(r.width(), r.height()) * 0.16f)
        if (r.width() > 68f * density) {
            val midX = r.centerX()
            tempPath.moveTo(midX - pillHalf, r.top)
            tempPath.lineTo(midX + pillHalf, r.top)
            tempPath.moveTo(midX - pillHalf, r.bottom)
            tempPath.lineTo(midX + pillHalf, r.bottom)
        }
        if (r.height() > 68f * density) {
            val midY = r.centerY()
            tempPath.moveTo(r.left, midY - pillHalf)
            tempPath.lineTo(r.left, midY + pillHalf)
            tempPath.moveTo(r.right, midY - pillHalf)
            tempPath.lineTo(r.right, midY + pillHalf)
        }

        canvas.drawPath(tempPath, handleOutlinePaint)
        canvas.drawPath(tempPath, handlePaint)
    }

    private fun currentStrokeWidthInBitmapPx(): Float {
        val dp = when (currentMode) {
            EditMode.BLUR -> currentStrokeSize.blurWidthDp
            EditMode.HIGHLIGHTER -> currentStrokeSize.highlighterWidthDp
            else -> currentStrokeSize.penWidthDp
        }
        val viewScale = currentViewScale().coerceAtLeast(0.05f)
        return (dp * density) / viewScale
    }

    private fun drawBitmapSpaceAnnotation(canvas: Canvas, item: AnnotationPath, blurShader: Shader?) {
        when (item.mode) {
            EditMode.BLUR -> {
                if (blurShader == null) return
                blurPaint.shader = blurShader
                blurPaint.isFilterBitmap = false
                blurPaint.strokeWidth = item.strokeWidthBmpPx
                canvas.drawPath(item.bitmapPath, blurPaint)
            }
            EditMode.HIGHLIGHTER -> {
                val c = item.color
                highlighterPaint.color = Color.argb(128, Color.red(c), Color.green(c), Color.blue(c))
                highlighterPaint.strokeWidth = item.strokeWidthBmpPx
                canvas.drawPath(item.bitmapPath, highlighterPaint)
            }
            EditMode.PEN -> {
                penPaint.color = item.color
                penPaint.strokeWidth = item.strokeWidthBmpPx
                canvas.drawPath(item.bitmapPath, penPaint)
            }
            EditMode.CROP, EditMode.PAN -> Unit
        }
    }

    private fun computePointerCentroid(event: MotionEvent, skipIndex: Int = -1): Pair<Float, Float> {
        var sumX = 0f
        var sumY = 0f
        var count = 0
        for (i in 0 until event.pointerCount) {
            if (i == skipIndex) continue
            sumX += event.getX(i)
            sumY += event.getY(i)
            count++
        }
        return if (count > 0) Pair(sumX / count, sumY / count) else Pair(0f, 0f)
    }

    private fun handleSingleFingerPan(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val idx = event.actionIndex
                panPointerId = event.getPointerId(idx)
                lastPanX = event.getX(idx)
                lastPanY = event.getY(idx)
                isSingleFingerPanning = isZoomed()
                if (isSingleFingerPanning) {
                    initVelocityTracker(event)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isZoomed()) return true
                val ptrIdx = event.findPointerIndex(panPointerId)
                if (ptrIdx < 0) return true
                velocityTracker?.addMovement(event)
                val x = event.getX(ptrIdx)
                val y = event.getY(ptrIdx)
                val dx = x - lastPanX
                val dy = y - lastPanY
                lastPanX = x
                lastPanY = y
                panX += dx
                panY += dy
                clampPanAndRebuildMatrices()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (isSingleFingerPanning && isZoomed()) {
                    velocityTracker?.let { vt ->
                        vt.addMovement(event)
                        vt.computeCurrentVelocity(1000, maxFlingVelocity)
                        val vx = vt.getXVelocity(panPointerId)
                        val vy = vt.getYVelocity(panPointerId)
                        if (hypot(vx.toDouble(), vy.toDouble()) > minFlingVelocity) {
                            val (maxPX, maxPY) = maxPanBoundsForScale(zoomScale)
                            scroller.fling(
                                panX.roundToInt(),
                                panY.roundToInt(),
                                vx.roundToInt(),
                                vy.roundToInt(),
                                -maxPX.roundToInt(),
                                maxPX.roundToInt(),
                                -maxPY.roundToInt(),
                                maxPY.roundToInt()
                            )
                            postInvalidateOnAnimation()
                        }
                    }
                    updateGestureExclusion()
                }
                isSingleFingerPanning = false
                panPointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isSingleFingerPanning = false
                panPointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)

        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            scroller.forceFinished(true)
            zoomAnimator?.cancel()
        }

        // 1. Double-tap to zoom in / reset zoom in CROP & PAN modes
        if (currentMode == EditMode.CROP || currentMode == EditMode.PAN) {
            handledDoubleTap = false
            doubleTapDetector.onTouchEvent(event)
            if (handledDoubleTap) {
                return true
            }
        }

        // 2. Multi-touch pinch-to-zoom AND simultaneous 2-finger pan (works in ALL edit modes!)
        if (event.pointerCount >= 2) {
            when (action) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    activeHandle = Handle.NONE
                    activeBitmapPath = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    isSingleFingerPanning = false
                    panPointerId = MotionEvent.INVALID_POINTER_ID
                    recycleVelocityTracker()
                    suppressDrawUntilAllUp = true

                    val (fx, fy) = computePointerCentroid(event)
                    lastMultiFocusX = fx
                    lastMultiFocusY = fy
                    isMultiTouchActive = true
                    scaleDetector.onTouchEvent(event)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (fx, fy) = computePointerCentroid(event)
                    if (isMultiTouchActive) {
                        val dx = fx - lastMultiFocusX
                        val dy = fy - lastMultiFocusY
                        lastMultiFocusX = fx
                        lastMultiFocusY = fy
                        panX += dx
                        panY += dy
                    } else {
                        lastMultiFocusX = fx
                        lastMultiFocusY = fy
                        isMultiTouchActive = true
                    }
                    val wasZoomed = isZoomed()
                    scaleDetector.onTouchEvent(event)
                    clampPanAndRebuildMatrices()
                    if (wasZoomed != isZoomed()) {
                        onStateChanged?.invoke()
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    scaleDetector.onTouchEvent(event)
                    val upIndex = event.actionIndex
                    if (event.pointerCount == 2) {
                        // Dropping from 2 fingers -> 1 finger
                        isMultiTouchActive = false
                        val remainingIndex = if (upIndex == 0) 1 else 0
                        if ((currentMode == EditMode.CROP || currentMode == EditMode.PAN) && isZoomed()) {
                            // Seamless handoff to 1-finger panning with ZERO jump!
                            isSingleFingerPanning = true
                            panPointerId = event.getPointerId(remainingIndex)
                            lastPanX = event.getX(remainingIndex)
                            lastPanY = event.getY(remainingIndex)
                            initVelocityTracker(event)
                        } else {
                            isSingleFingerPanning = false
                            panPointerId = MotionEvent.INVALID_POINTER_ID
                            suppressDrawUntilAllUp = true
                        }
                        updateGestureExclusion()
                        onStateChanged?.invoke()
                    } else {
                        val (fx, fy) = computePointerCentroid(event, skipIndex = upIndex)
                        lastMultiFocusX = fx
                        lastMultiFocusY = fy
                    }
                    return true
                }
                else -> {
                    scaleDetector.onTouchEvent(event)
                    return true
                }
            }
        }

        // Feed single-pointer events to scaleDetector to keep its internal gesture state clean
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) {
            return true
        }

        // 3. Explicit PAN / Move mode: single-finger drag moves the zoomed image anywhere
        if (currentMode == EditMode.PAN) {
            return handleSingleFingerPan(event)
        }

        // 4. Annotation modes (Pen, Highlighter, Blur) — 1 finger draws, 2 fingers pan & zoom
        if (currentMode != EditMode.CROP) {
            if (suppressDrawUntilAllUp) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    suppressDrawUntilAllUp = false
                    isMultiTouchActive = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    if (isMultiTouchActive) return true
                    val idx = event.actionIndex
                    val vx = event.getX(idx)
                    val vy = event.getY(idx)
                    if (!viewImageBounds.contains(vx, vy)) return true
                    activePointerId = event.getPointerId(idx)
                    val (bx, by) = viewToBitmapPoint(vx, vy)
                    val p = Path().apply { moveTo(bx, by) }
                    activeBitmapPath = p
                    activePathMoved = false
                    lastBmpX = bx
                    lastBmpY = by
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val ptrIdx = event.findPointerIndex(activePointerId)
                    if (ptrIdx < 0) return true
                    val (bx, by) = viewToBitmapPoint(event.getX(ptrIdx), event.getY(ptrIdx))
                    activeBitmapPath?.let { p ->
                        p.quadTo(lastBmpX, lastBmpY, (bx + lastBmpX) / 2f, (by + lastBmpY) / 2f)
                        if (abs(bx - lastBmpX) > 1f || abs(by - lastBmpY) > 1f) {
                            activePathMoved = true
                        }
                        lastBmpX = bx
                        lastBmpY = by
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val ptrIdx = event.findPointerIndex(activePointerId)
                    val p = activeBitmapPath
                    activeBitmapPath = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (p != null) {
                        if (ptrIdx >= 0) {
                            val (bx, by) = viewToBitmapPoint(event.getX(ptrIdx), event.getY(ptrIdx))
                            if (activePathMoved) {
                                p.lineTo(bx, by)
                            } else {
                                // Render a clean dot on single tap
                                p.lineTo(bx + 0.5f, by + 0.5f)
                            }
                        }
                        val added = AnnotationPath(
                            bitmapPath = p,
                            mode = currentMode,
                            color = currentColor,
                            strokeWidthBmpPx = currentStrokeWidthInBitmapPx()
                        )
                        annotations.add(added)
                        undoHistory.add(HistoryEntry.Stroke(added))
                        redoHistory.clear()
                        onStateChanged?.invoke()
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    activeBitmapPath = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
            }
            return true
        }

        // 5. CROP mode:
        //    - Corner & edge handles resize the crop frame at any zoom level
        //    - When ZOOMED IN (zoomScale > 1.001f): touching anywhere else pans the zoomed image with 1 finger!
        //    - When NOT zoomed in (1.0x): touching inside a cropped frame moves the crop frame (Handle.CENTER)
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val idx = event.actionIndex
                val x = event.getX(idx)
                val y = event.getY(idx)
                val zoomed = isZoomed()
                activeHandle = getHitHandle(x, y, includeCenter = !zoomed)
                if (activeHandle != Handle.NONE) {
                    cropBeforeDrag.set(cropRectBmp)
                    activePointerId = event.getPointerId(idx)
                    lastTouchX = x
                    lastTouchY = y
                    isSingleFingerPanning = false
                    panPointerId = MotionEvent.INVALID_POINTER_ID
                } else if (zoomed) {
                    isSingleFingerPanning = true
                    panPointerId = event.getPointerId(idx)
                    lastPanX = x
                    lastPanY = y
                    initVelocityTracker(event)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isSingleFingerPanning) {
                    return handleSingleFingerPan(event)
                }
                val ptrIdx = event.findPointerIndex(activePointerId)
                if (ptrIdx < 0) return true
                val x = event.getX(ptrIdx)
                val y = event.getY(ptrIdx)
                if (activeHandle != Handle.NONE) {
                    val dxView = x - lastTouchX
                    val dyView = y - lastTouchY
                    lastTouchX = x
                    lastTouchY = y
                    updateCropRectByViewDelta(dxView, dyView)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isSingleFingerPanning) {
                    handleSingleFingerPan(event)
                    isMultiTouchActive = false
                    suppressDrawUntilAllUp = false
                    return true
                }
                val wasEditingCrop = activeHandle != Handle.NONE
                activeHandle = Handle.NONE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                isMultiTouchActive = false
                suppressDrawUntilAllUp = false
                parent?.requestDisallowInterceptTouchEvent(false)
                if (wasEditingCrop) {
                    val cropMoved = abs(cropBeforeDrag.left - cropRectBmp.left) > 1f ||
                        abs(cropBeforeDrag.top - cropRectBmp.top) > 1f ||
                        abs(cropBeforeDrag.right - cropRectBmp.right) > 1f ||
                        abs(cropBeforeDrag.bottom - cropRectBmp.bottom) > 1f
                    if (cropMoved) {
                        undoHistory.add(HistoryEntry.Crop(RectF(cropBeforeDrag), RectF(cropRectBmp)))
                        redoHistory.clear()
                    }
                    updateGestureExclusion()
                    onStateChanged?.invoke()
                }
                return true
            }
        }
        return true
    }

    private fun getHitHandle(x: Float, y: Float, includeCenter: Boolean = true): Handle {
        // Dynamically shrink hit radius on tiny boxes so corners & edges remain individually grabbable
        val minBoxDim = min(viewCropRect.width(), viewCropRect.height())
        val cornerR = min(touchRadius, max(16f * density, minBoxDim * 0.38f))
        val edgeR = min(touchRadius * 0.65f, max(12f * density, minBoxDim * 0.28f))

        // 1. Corners ALWAYS first
        if (isNear(x, y, viewCropRect.left, viewCropRect.top, cornerR)) return Handle.TOP_LEFT
        if (isNear(x, y, viewCropRect.right, viewCropRect.top, cornerR)) return Handle.TOP_RIGHT
        if (isNear(x, y, viewCropRect.left, viewCropRect.bottom, cornerR)) return Handle.BOTTOM_LEFT
        if (isNear(x, y, viewCropRect.right, viewCropRect.bottom, cornerR)) return Handle.BOTTOM_RIGHT

        // 2. Edges second
        if (x in (viewCropRect.left - edgeR)..(viewCropRect.right + edgeR)) {
            if (abs(y - viewCropRect.top) <= edgeR) return Handle.EDGE_TOP
            if (abs(y - viewCropRect.bottom) <= edgeR) return Handle.EDGE_BOTTOM
        }
        if (y in (viewCropRect.top - edgeR)..(viewCropRect.bottom + edgeR)) {
            if (abs(x - viewCropRect.left) <= edgeR) return Handle.EDGE_LEFT
            if (abs(x - viewCropRect.right) <= edgeR) return Handle.EDGE_RIGHT
        }

        // 3. Center interior move third (disabled when zoomed in so 1-finger drag pans the zoomed image!)
        if (includeCenter && viewCropRect.contains(x, y)) return Handle.CENTER
        return Handle.NONE
    }

    private fun isNear(x1: Float, y1: Float, x2: Float, y2: Float, radius: Float): Boolean {
        val dx = x1 - x2
        val dy = y1 - y2
        return (dx * dx + dy * dy) <= (radius * radius)
    }

    private fun updateCropRectByViewDelta(dxView: Float, dyView: Float) {
        val bmp = sourceBitmap ?: return
        val scale = currentViewScale().coerceAtLeast(0.05f)
        val dx = dxView / scale
        val dy = dyView / scale
        val bmpW = bmp.width.toFloat()
        val bmpH = bmp.height.toFloat()
        val minBmpSize = (minCropViewPx / scale).coerceIn(16f, min(bmpW, bmpH))

        when (activeHandle) {
            Handle.CENTER -> {
                val w = cropRectBmp.width()
                val h = cropRectBmp.height()
                val newLeft = (cropRectBmp.left + dx).coerceIn(0f, (bmpW - w).coerceAtLeast(0f))
                val newTop = (cropRectBmp.top + dy).coerceIn(0f, (bmpH - h).coerceAtLeast(0f))
                cropRectBmp.set(newLeft, newTop, newLeft + w, newTop + h)
            }
            Handle.TOP_LEFT -> {
                cropRectBmp.left = (cropRectBmp.left + dx).coerceIn(0f, (cropRectBmp.right - minBmpSize).coerceAtLeast(0f))
                cropRectBmp.top = (cropRectBmp.top + dy).coerceIn(0f, (cropRectBmp.bottom - minBmpSize).coerceAtLeast(0f))
            }
            Handle.TOP_RIGHT -> {
                cropRectBmp.right = (cropRectBmp.right + dx).coerceIn((cropRectBmp.left + minBmpSize).coerceAtMost(bmpW), bmpW)
                cropRectBmp.top = (cropRectBmp.top + dy).coerceIn(0f, (cropRectBmp.bottom - minBmpSize).coerceAtLeast(0f))
            }
            Handle.BOTTOM_LEFT -> {
                cropRectBmp.left = (cropRectBmp.left + dx).coerceIn(0f, (cropRectBmp.right - minBmpSize).coerceAtLeast(0f))
                cropRectBmp.bottom = (cropRectBmp.bottom + dy).coerceIn((cropRectBmp.top + minBmpSize).coerceAtMost(bmpH), bmpH)
            }
            Handle.BOTTOM_RIGHT -> {
                cropRectBmp.right = (cropRectBmp.right + dx).coerceIn((cropRectBmp.left + minBmpSize).coerceAtMost(bmpW), bmpW)
                cropRectBmp.bottom = (cropRectBmp.bottom + dy).coerceIn((cropRectBmp.top + minBmpSize).coerceAtMost(bmpH), bmpH)
            }
            Handle.EDGE_LEFT -> {
                cropRectBmp.left = (cropRectBmp.left + dx).coerceIn(0f, (cropRectBmp.right - minBmpSize).coerceAtLeast(0f))
            }
            Handle.EDGE_RIGHT -> {
                cropRectBmp.right = (cropRectBmp.right + dx).coerceIn((cropRectBmp.left + minBmpSize).coerceAtMost(bmpW), bmpW)
            }
            Handle.EDGE_TOP -> {
                cropRectBmp.top = (cropRectBmp.top + dy).coerceIn(0f, (cropRectBmp.bottom - minBmpSize).coerceAtLeast(0f))
            }
            Handle.EDGE_BOTTOM -> {
                cropRectBmp.bottom = (cropRectBmp.bottom + dy).coerceIn((cropRectBmp.top + minBmpSize).coerceAtMost(bmpH), bmpH)
            }
            Handle.NONE -> Unit
        }
        viewCropRect.set(cropRectBmp)
        bmpToViewMatrix.mapRect(viewCropRect)
    }

    /**
     * Thread-safe snapshot of current crop + annotation state so export can run off the UI thread.
     */
    data class ExportSnapshot(
        val source: Bitmap,
        val cropRect: Rect,
        val annotations: List<AnnotationPath>,
        val mosaicCopy: Bitmap? = null
    )

    fun createExportSnapshot(): ExportSnapshot? {
        val bmp = sourceBitmap ?: return null
        if (bmp.isRecycled || cropRectBmp.isEmpty) return null

        val x = cropRectBmp.left.roundToInt().coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
        val y = cropRectBmp.top.roundToInt().coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
        val r = cropRectBmp.right.roundToInt().coerceIn(x + 1, bmp.width)
        val b = cropRectBmp.bottom.roundToInt().coerceIn(y + 1, bmp.height)

        val copiedPaths = annotations.map { it.copy(bitmapPath = Path(it.bitmapPath)) }
        val needsBlur = copiedPaths.any { it.mode == EditMode.BLUR }
        // Clone the tiny (~15KB) mosaic bitmap upfront so Activity onDestroy() -> releaseResources()
        // can NEVER recycle the shader bitmap out from under exportExecutor!
        val snapshotMosaic = if (needsBlur) {
            synchronized(mosaicLock) {
                val base = getOrCreateMosaicBitmap(bmp)
                if (base != null && !base.isRecycled) {
                    try { base.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
                } else {
                    null
                }
            }
        } else {
            null
        }
        return ExportSnapshot(bmp, Rect(x, y, r, b), copiedPaths, snapshotMosaic)
    }

    /**
     * Renders the cropped output bitmap (ONLY w x h in RAM, never duplicating the full scroll image!)
     * with guaranteed pixelated privacy blur. Call on a background thread using [createExportSnapshot].
     */
    fun renderExportSnapshot(snapshot: ExportSnapshot): Bitmap? {
        val bmp = snapshot.source
        if (bmp.isRecycled) {
            try { snapshot.mosaicCopy?.recycle() } catch (_: Exception) {}
            return null
        }
        val x = snapshot.cropRect.left
        val y = snapshot.cropRect.top
        val w = snapshot.cropRect.width().coerceAtLeast(1)
        val h = snapshot.cropRect.height().coerceAtLeast(1)

        if (snapshot.annotations.isEmpty()) {
            try { snapshot.mosaicCopy?.recycle() } catch (_: Exception) {}
            // Zero-copy fast path: when full image is uncropped & unannotated, return source directly (0ms, 0 RAM!)
            if (x == 0 && y == 0 && w == bmp.width && h == bmp.height) {
                return bmp
            }
            return try {
                Bitmap.createBitmap(bmp, x, y, w, h)
            } catch (t: Throwable) {
                Log.e("CropImageView", "Error cropping bitmap directly", t)
                null
            }
        }

        var outBmp: Bitmap? = null
        var ownedLocalMosaic: Bitmap? = snapshot.mosaicCopy
        return try {
            outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBmp)
            // Translate into cropped window so annotations in original bitmap space align pixel-perfectly
            canvas.translate(-x.toFloat(), -y.toFloat())
            canvas.drawBitmap(bmp, 0f, 0f, null)

            val hasBlur = snapshot.annotations.any { it.mode == EditMode.BLUR }
            var exportBlurShader: BitmapShader? = null
            if (hasBlur) {
                val mosaic = ownedLocalMosaic?.takeIf { !it.isRecycled } ?: run {
                    // Build a fresh isolated mosaic bitmap if snapshot copy was unavailable
                    val blockSize = (min(bmp.width, bmp.height) / 36f).coerceIn(18f, 34f)
                    val downW = (bmp.width / blockSize).roundToInt().coerceIn(8, 96)
                    val downH = (bmp.height / blockSize).roundToInt().coerceIn(8, 360)
                    val small = Bitmap.createScaledBitmap(bmp, downW, downH, false)
                    val isolated = if (small === bmp) bmp.copy(Bitmap.Config.ARGB_8888, false) else small
                    ownedLocalMosaic = isolated
                    isolated
                }
                if (mosaic == null || mosaic.isRecycled) {
                    throw IllegalStateException("Privacy mosaic bitmap could not be created; aborting export to prevent unblurred leak")
                }
                exportBlurShader = BitmapShader(mosaic, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    val m = Matrix()
                    m.setScale(
                        bmp.width.toFloat() / mosaic.width.toFloat(),
                        bmp.height.toFloat() / mosaic.height.toFloat()
                    )
                    setLocalMatrix(m)
                }
            }

            val fullPenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val fullHighlighterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val fullBlurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                isFilterBitmap = false
                shader = exportBlurShader
            }

            val exportLayerPaint = Paint().apply { alpha = 96 }
            var inExportHighlightLayer = false
            fun closeExportHighlightLayer() {
                if (inExportHighlightLayer) {
                    canvas.restore()
                    inExportHighlightLayer = false
                }
            }
            for (item in snapshot.annotations) {
                when (item.mode) {
                    EditMode.BLUR -> {
                        closeExportHighlightLayer()
                        fullBlurPaint.strokeWidth = item.strokeWidthBmpPx
                        canvas.drawPath(item.bitmapPath, fullBlurPaint)
                    }
                    EditMode.HIGHLIGHTER -> {
                        if (!inExportHighlightLayer) {
                            canvas.saveLayer(
                                x.toFloat(),
                                y.toFloat(),
                                (x + w).toFloat(),
                                (y + h).toFloat(),
                                exportLayerPaint
                            )
                            inExportHighlightLayer = true
                        }
                        val c = item.color
                        fullHighlighterPaint.color = Color.rgb(Color.red(c), Color.green(c), Color.blue(c))
                        fullHighlighterPaint.strokeWidth = item.strokeWidthBmpPx
                        canvas.drawPath(item.bitmapPath, fullHighlighterPaint)
                    }
                    EditMode.PEN -> {
                        closeExportHighlightLayer()
                        fullPenPaint.color = item.color
                        fullPenPaint.strokeWidth = item.strokeWidthBmpPx
                        canvas.drawPath(item.bitmapPath, fullPenPaint)
                    }
                    EditMode.CROP, EditMode.PAN -> Unit
                }
            }
            closeExportHighlightLayer()
            outBmp
        } catch (t: Throwable) {
            Log.e("CropImageView", "Error rendering annotated cropped bitmap", t)
            if (outBmp != null && !outBmp.isRecycled) {
                try { outBmp.recycle() } catch (_: Exception) {}
            }
            null
        } finally {
            if (ownedLocalMosaic != null && ownedLocalMosaic !== bmp && !ownedLocalMosaic!!.isRecycled) {
                try { ownedLocalMosaic!!.recycle() } catch (_: Exception) {}
            }
        }
    }

    fun getCroppedBitmap(): Bitmap? {
        val snap = createExportSnapshot() ?: return null
        return renderExportSnapshot(snap)
    }
}
