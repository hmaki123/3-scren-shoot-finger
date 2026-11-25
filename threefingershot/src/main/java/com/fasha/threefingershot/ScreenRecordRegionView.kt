package com.fasha.threefingershot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * Interactive Region Selection View for Screen Recording.
 * Allows reaching 100% of the screen (0,0 to full width/height) with zero blocked areas.
 * Once Start is pressed, this view is completely removed so zero overlays ever appear in the video
 * or slow down screen touches.
 */
class ScreenRecordRegionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    val cropRect = RectF()
    private val screenBounds = RectF()
    private val borderPath = Path()
    private val clipPath = Path()

    var isFullScreen = false
        private set

    private val savedCropRect = RectF()
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()
    private var lastDownTime = 0L
    private var lastDownX = 0f
    private var lastDownY = 0f
    private var isDragStateNotified = false

    var onRegionChanged: ((RectF) -> Unit)? = null
    var onDragStateChanged: ((Boolean, RectF) -> Unit)? = null

    private fun notifyDragState(dragging: Boolean) {
        if (isDragStateNotified == dragging) return
        isDragStateNotified = dragging
        onDragStateChanged?.invoke(dragging, cropRect)
    }

    fun toggleFullScreen(): Boolean {
        setFullScreen(!isFullScreen)
        return isFullScreen
    }

    private val screenEdgeMargin get() = 7.5f * density
    private val fallbackCornerRadius get() = 38f * density

    fun setFullScreen(full: Boolean) {
        if (width <= 0 || height <= 0) return
        isFullScreen = full
        val margin = screenEdgeMargin
        screenBounds.set(margin, margin, (width.toFloat() - margin).coerceAtLeast(margin + 1f), (height.toFloat() - margin).coerceAtLeast(margin + 1f))
        if (full) {
            if (!cropRect.isEmpty && (cropRect.width() < screenBounds.width() * 0.95f || cropRect.height() < screenBounds.height() * 0.95f)) {
                savedCropRect.set(cropRect)
            }
            cropRect.set(screenBounds)
        } else {
            if (!savedCropRect.isEmpty) {
                cropRect.set(savedCropRect)
                clampCropRectToBounds()
            } else {
                val initLeft = width * 0.08f
                val initRight = width * 0.92f
                val initTop = (36f * density).coerceAtMost(height * 0.25f)
                val initBottom = height * 0.82f
                cropRect.set(initLeft, initTop, initRight, initBottom)
                clampCropRectToBounds()
            }
        }
        onRegionChanged?.invoke(cropRect)
        invalidate()
    }

    private val density = resources.displayMetrics.density

    private val dimSelectPaint = Paint().apply {
        color = Color.parseColor("#99000000")
        style = Paint.Style.FILL
    }

    private val borderTrackPaint = Paint().apply {
        color = Color.parseColor("#B0181818")
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        isAntiAlias = true
    }

    private val borderPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        pathEffect = DashPathEffect(floatArrayOf(12f * density, 6f * density), 0f)
        isAntiAlias = true
    }

    private val gridPaint = Paint().apply {
        color = Color.parseColor("#44FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        isAntiAlias = true
    }

    private val cornerHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val touchRadius = 48f * density
    private val minCropSize = 75f * density

    private enum class Handle {
        NONE,
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT,
        EDGE_LEFT, EDGE_TOP, EDGE_RIGHT, EDGE_BOTTOM,
        CENTER
    }

    private var activeHandle = Handle.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                activeHandle = Handle.NONE
                notifyDragState(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isNaN() || factor.isInfinite() || factor == 1f) return false

                val currentW = cropRect.width()
                val currentH = cropRect.height()
                val maxW = screenBounds.width()
                val maxH = screenBounds.height()
                val effMinW = minCropSize.coerceAtMost(maxW)
                val effMinH = minCropSize.coerceAtMost(maxH)

                val targetW = (currentW * factor).coerceIn(effMinW, maxW)
                val targetH = (currentH * factor).coerceIn(effMinH, maxH)

                val deltaW = targetW - currentW
                val deltaH = targetH - currentH

                val rx = if (currentW > 0) ((detector.focusX - cropRect.left) / currentW).coerceIn(0f, 1f) else 0.5f
                val ry = if (currentH > 0) ((detector.focusY - cropRect.top) / currentH).coerceIn(0f, 1f) else 0.5f

                val newLeft = (cropRect.left - deltaW * rx).coerceAtLeast(screenBounds.left)
                val newRight = (cropRect.right + deltaW * (1f - rx)).coerceAtMost(screenBounds.right)
                val newTop = (cropRect.top - deltaH * ry).coerceAtLeast(screenBounds.top)
                val newBottom = (cropRect.bottom + deltaH * (1f - ry)).coerceAtMost(screenBounds.bottom)

                if (newRight - newLeft >= effMinW && newBottom - newTop >= effMinH) {
                    isFullScreen = false
                    cropRect.set(newLeft, newTop, newRight, newBottom)
                    onRegionChanged?.invoke(cropRect)
                    invalidate()
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                updateGestureExclusion(width, height)
                notifyDragState(false)
            }
        }
    )

    private fun clampCropRectToBounds() {
        val maxW = screenBounds.width()
        val maxH = screenBounds.height()
        if (maxW <= 0f || maxH <= 0f) return
        val effMinW = minCropSize.coerceAtMost(maxW)
        val effMinH = minCropSize.coerceAtMost(maxH)

        cropRect.left = cropRect.left.coerceIn(screenBounds.left, (screenBounds.right - effMinW).coerceAtLeast(screenBounds.left))
        cropRect.top = cropRect.top.coerceIn(screenBounds.top, (screenBounds.bottom - effMinH).coerceAtLeast(screenBounds.top))
        cropRect.right = cropRect.right.coerceIn((cropRect.left + effMinW).coerceAtMost(screenBounds.right), screenBounds.right)
        cropRect.bottom = cropRect.bottom.coerceIn((cropRect.top + effMinH).coerceAtMost(screenBounds.bottom), screenBounds.bottom)
    }

    fun getSelectedRectInScreenPx(): Rect {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val offsetX = loc[0].coerceAtLeast(0)
        val offsetY = loc[1].coerceAtLeast(0)

        val margin = screenEdgeMargin
        if (isFullScreen || cropRect.isEmpty || (cropRect.left <= margin + 6f &&
                cropRect.top <= margin + 6f &&
                cropRect.right >= safeW.toFloat() - margin - 6f &&
                cropRect.bottom >= safeH.toFloat() - margin - 6f)) {
            return Rect(offsetX, offsetY, offsetX + safeW, offsetY + safeH)
        }
        val left = (cropRect.left + offsetX).toInt().coerceIn(offsetX, offsetX + safeW - 1)
        val top = (cropRect.top + offsetY).toInt().coerceIn(offsetY, offsetY + safeH - 1)
        val right = (cropRect.right + offsetX).toInt().coerceIn(left + 1, offsetX + safeW)
        val bottom = (cropRect.bottom + offsetY).toInt().coerceIn(top + 1, offsetY + safeH)
        return Rect(left, top, right, bottom)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            val margin = screenEdgeMargin.coerceAtMost(minOf(w, h) * 0.25f)
            screenBounds.set(margin, margin, (w.toFloat() - margin).coerceAtLeast(margin + 1f), (h.toFloat() - margin).coerceAtLeast(margin + 1f))

            val orientationFlipped = oldw > 0 && oldh > 0 && ((w > h) != (oldw > oldh))
            if (isFullScreen) {
                cropRect.set(screenBounds)
            } else if (cropRect.isEmpty || orientationFlipped) {
                val initLeft = w * 0.08f
                val initRight = w * 0.92f
                val initTop = (36f * density).coerceAtMost(h * 0.25f)
                val initBottom = h * 0.82f
                cropRect.set(initLeft, initTop, initRight, initBottom)
                clampCropRectToBounds()
            } else {
                clampCropRectToBounds()
            }
            updateGestureExclusion(w, h)
            onRegionChanged?.invoke(cropRect)
        }
    }

    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
        if (dm != null) {
            val listener = object : android.hardware.display.DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                    // Redraw so onDraw skips while display is OFF and reappears immediately when STATE_ON resumes
                    invalidate()
                }
            }
            displayListener = listener
            dm.registerDisplayListener(listener, handler)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
        displayListener?.let { dm?.unregisterDisplayListener(it) }
        displayListener = null
    }

    private fun updateGestureExclusion(w: Int, h: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && w > 0 && h > 0) {
            val edgeW = (60f * density).toInt()
            val maxEdgeTotalPx = (180f * density).toInt()
            val padPx = (24f * density).toInt()
            val bandPx = (maxEdgeTotalPx / 2).coerceAtLeast(1)

            val topY = cropRect.top.toInt()
            val botY = cropRect.bottom.toInt()
            val rects = mutableListOf<Rect>()

            if (cropRect.isEmpty || (botY - topY + padPx * 2) <= maxEdgeTotalPx) {
                val cY = if (cropRect.isEmpty) h / 2 else cropRect.centerY().toInt()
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

    private fun getScreenCornerRadius(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val rc = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                if (rc != null && rc.radius > 0) {
                    return rc.radius.toFloat()
                }
            } catch (_: Exception) {}
        }
        return fallbackCornerRadius
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cropRect.isEmpty) return
        val dState = display?.state
        if (dState != null && dState != android.view.Display.STATE_ON) {
            return
        }

        val drawRect = cropRect
        val margin = screenEdgeMargin
        val isAtEdges = isFullScreen || (cropRect.left <= margin + 6f && cropRect.top <= margin + 6f &&
                cropRect.right >= width - margin - 6f && cropRect.bottom >= height - margin - 6f)
        val cornerRadius = if (isAtEdges) getScreenCornerRadius() else 14f * density

        // 1. Sleek dimming outside the rounded frame
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(drawRect, cornerRadius, cornerRadius, Path.Direction.CW)
        canvas.clipOutPath(clipPath)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimSelectPaint)
        canvas.restore()

        // 2. Solid calm dark base track following the rounded corners
        borderPath.reset()
        borderPath.addRoundRect(drawRect, cornerRadius, cornerRadius, Path.Direction.CW)
        canvas.drawPath(borderPath, borderTrackPaint)

        // 3. Continuous uniform dashed border curving with the screen corners
        canvas.drawPath(borderPath, borderPaint)

        // 4. 1/3 Rule Grid (hidden in full screen mode for clean preview)
        if (!isFullScreen && drawRect.width() > 80f * density && drawRect.height() > 80f * density) {
            val oneThirdW = drawRect.width() / 3f
            val oneThirdH = drawRect.height() / 3f
            canvas.drawLine(drawRect.left + oneThirdW, drawRect.top, drawRect.left + oneThirdW, drawRect.bottom, gridPaint)
            canvas.drawLine(drawRect.left + oneThirdW * 2f, drawRect.top, drawRect.left + oneThirdW * 2f, drawRect.bottom, gridPaint)
            canvas.drawLine(drawRect.left, drawRect.top + oneThirdH, drawRect.right, drawRect.top + oneThirdH, gridPaint)
            canvas.drawLine(drawRect.left, drawRect.top + oneThirdH * 2f, drawRect.right, drawRect.top + oneThirdH * 2f, gridPaint)
        }

        // 5. Crisp visible corner grabbers so users immediately see how to resize the recording box
        if (!isFullScreen && drawRect.width() >= 40f * density && drawRect.height() >= 40f * density) {
            val handleLen = (18f * density).coerceAtMost(minOf(drawRect.width(), drawRect.height()) * 0.28f)
            // Top-Left
            canvas.drawLine(drawRect.left, drawRect.top + handleLen, drawRect.left, drawRect.top, cornerHandlePaint)
            canvas.drawLine(drawRect.left, drawRect.top, drawRect.left + handleLen, drawRect.top, cornerHandlePaint)
            // Top-Right
            canvas.drawLine(drawRect.right - handleLen, drawRect.top, drawRect.right, drawRect.top, cornerHandlePaint)
            canvas.drawLine(drawRect.right, drawRect.top, drawRect.right, drawRect.top + handleLen, cornerHandlePaint)
            // Bottom-Left
            canvas.drawLine(drawRect.left, drawRect.bottom - handleLen, drawRect.left, drawRect.bottom, cornerHandlePaint)
            canvas.drawLine(drawRect.left, drawRect.bottom, drawRect.left + handleLen, drawRect.bottom, cornerHandlePaint)
            // Bottom-Right
            canvas.drawLine(drawRect.right - handleLen, drawRect.bottom, drawRect.right, drawRect.bottom, cornerHandlePaint)
            canvas.drawLine(drawRect.right, drawRect.bottom, drawRect.right, drawRect.bottom - handleLen, cornerHandlePaint)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) {
            parent?.requestDisallowInterceptTouchEvent(true)
            activeHandle = Handle.NONE
            return true
        }

        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val now = android.os.SystemClock.uptimeMillis()
                val dxTap = x - lastDownX
                val dyTap = y - lastDownY
                val withinDoubleTapSlop = (dxTap * dxTap + dyTap * dyTap) <= (doubleTapSlop * doubleTapSlop)
                if (now - lastDownTime < 320L && withinDoubleTapSlop && cropRect.contains(x, y)) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    toggleFullScreen()
                    updateGestureExclusion(width, height)
                    lastDownTime = 0L
                    return true
                }
                lastDownTime = now
                lastDownX = x
                lastDownY = y

                activeHandle = detectHandle(x, y)
                lastTouchX = x
                lastTouchY = y
                if (activeHandle != Handle.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    notifyDragState(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeHandle != Handle.NONE) {
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    updateCropRect(dx, dy)
                    lastTouchX = x
                    lastTouchY = y
                    onRegionChanged?.invoke(cropRect)
                    invalidate()
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasHandling = activeHandle != Handle.NONE || isDragStateNotified
                activeHandle = Handle.NONE
                if (wasHandling) {
                    updateGestureExclusion(width, height)
                    notifyDragState(false)
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun detectHandle(x: Float, y: Float): Handle {
        // Scale touch radius proportionally on small boxes and pick the CLOSEST corner so TOP_LEFT never steals touches
        val effectiveRadius = minOf(
            touchRadius,
            (cropRect.width() * 0.35f).coerceAtLeast(18f * density),
            (cropRect.height() * 0.35f).coerceAtLeast(18f * density)
        )
        val corners = listOf(
            Triple(Handle.TOP_LEFT, cropRect.left, cropRect.top),
            Triple(Handle.TOP_RIGHT, cropRect.right, cropRect.top),
            Triple(Handle.BOTTOM_LEFT, cropRect.left, cropRect.bottom),
            Triple(Handle.BOTTOM_RIGHT, cropRect.right, cropRect.bottom)
        )
        var bestCorner = Handle.NONE
        var bestDistSq = effectiveRadius * effectiveRadius
        for ((handle, cx, cy) in corners) {
            val dx = x - cx
            val dy = y - cy
            val distSq = dx * dx + dy * dy
            if (distSq <= bestDistSq) {
                bestDistSq = distSq
                bestCorner = handle
            }
        }
        if (bestCorner != Handle.NONE) return bestCorner

        if (abs(x - cropRect.left) <= effectiveRadius && y in (cropRect.top - effectiveRadius)..(cropRect.bottom + effectiveRadius)) return Handle.EDGE_LEFT
        if (abs(x - cropRect.right) <= effectiveRadius && y in (cropRect.top - effectiveRadius)..(cropRect.bottom + effectiveRadius)) return Handle.EDGE_RIGHT
        if (abs(y - cropRect.top) <= effectiveRadius && x in (cropRect.left - effectiveRadius)..(cropRect.right + effectiveRadius)) return Handle.EDGE_TOP
        if (abs(y - cropRect.bottom) <= effectiveRadius && x in (cropRect.left - effectiveRadius)..(cropRect.right + effectiveRadius)) return Handle.EDGE_BOTTOM

        if (cropRect.contains(x, y)) return Handle.CENTER
        return Handle.NONE
    }

    private fun updateCropRect(dx: Float, dy: Float) {
        if (activeHandle == Handle.NONE) return
        val maxW = screenBounds.width()
        val maxH = screenBounds.height()
        if (maxW <= 0f || maxH <= 0f) return
        val minW = minCropSize.coerceAtMost(maxW)
        val minH = minCropSize.coerceAtMost(maxH)

        // Manual resize/move exits full-screen mode so button state and export rect stay accurate
        if (abs(dx) > 0.5f || abs(dy) > 0.5f) {
            isFullScreen = false
        }

        when (activeHandle) {
            Handle.TOP_LEFT -> {
                cropRect.left = (cropRect.left + dx).coerceIn(screenBounds.left, (cropRect.right - minW).coerceAtLeast(screenBounds.left))
                cropRect.top = (cropRect.top + dy).coerceIn(screenBounds.top, (cropRect.bottom - minH).coerceAtLeast(screenBounds.top))
            }
            Handle.TOP_RIGHT -> {
                cropRect.right = (cropRect.right + dx).coerceIn((cropRect.left + minW).coerceAtMost(screenBounds.right), screenBounds.right)
                cropRect.top = (cropRect.top + dy).coerceIn(screenBounds.top, (cropRect.bottom - minH).coerceAtLeast(screenBounds.top))
            }
            Handle.BOTTOM_LEFT -> {
                cropRect.left = (cropRect.left + dx).coerceIn(screenBounds.left, (cropRect.right - minW).coerceAtLeast(screenBounds.left))
                cropRect.bottom = (cropRect.bottom + dy).coerceIn((cropRect.top + minH).coerceAtMost(screenBounds.bottom), screenBounds.bottom)
            }
            Handle.BOTTOM_RIGHT -> {
                cropRect.right = (cropRect.right + dx).coerceIn((cropRect.left + minW).coerceAtMost(screenBounds.right), screenBounds.right)
                cropRect.bottom = (cropRect.bottom + dy).coerceIn((cropRect.top + minH).coerceAtMost(screenBounds.bottom), screenBounds.bottom)
            }
            Handle.EDGE_LEFT -> {
                cropRect.left = (cropRect.left + dx).coerceIn(screenBounds.left, (cropRect.right - minW).coerceAtLeast(screenBounds.left))
            }
            Handle.EDGE_RIGHT -> {
                cropRect.right = (cropRect.right + dx).coerceIn((cropRect.left + minW).coerceAtMost(screenBounds.right), screenBounds.right)
            }
            Handle.EDGE_TOP -> {
                cropRect.top = (cropRect.top + dy).coerceIn(screenBounds.top, (cropRect.bottom - minH).coerceAtLeast(screenBounds.top))
            }
            Handle.EDGE_BOTTOM -> {
                cropRect.bottom = (cropRect.bottom + dy).coerceIn((cropRect.top + minH).coerceAtMost(screenBounds.bottom), screenBounds.bottom)
            }
            Handle.CENTER -> {
                val w = cropRect.width().coerceAtMost(maxW)
                val h = cropRect.height().coerceAtMost(maxH)
                val newLeft = (cropRect.left + dx).coerceIn(screenBounds.left, (screenBounds.right - w).coerceAtLeast(screenBounds.left))
                val newTop = (cropRect.top + dy).coerceIn(screenBounds.top, (screenBounds.bottom - h).coerceAtLeast(screenBounds.top))
                cropRect.set(newLeft, newTop, newLeft + w, newTop + h)
            }
            Handle.NONE -> Unit
        }
    }
}
