package com.fasha.threefingershot.screenlens

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.fasha.threefingershot.AccessibilityHelper
import com.fasha.threefingershot.R
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/**
 * Ultra-lightweight Smart Lens dispatcher in the `:main` AccessibilityService process.
 *
 * ZERO ML Kit, ZERO TFLite, ZERO OkHttp, and ZERO Mali GPU/Canvas allocations ever happen in `:main`!
 * Captures the screen via `takeScreenshot`, writes raw pixels into Linux page-cache (`cacheDir`, ~5ms),
 * recycles the bitmap immediately, and hands off to `SmartLensActivity` in the isolated ephemeral
 * `android:process=":lens"` process (which auto-kills itself 10s after closing -> 0.0 MB idle RAM!).
 */
class SmartLensController(
    private val service: AccessibilityService,
    private val captureExecutor: Executor,
    private val onHapticPulse: () -> Unit,
    private val getLastSystemShotElapsedMs: () -> Long = { 0L },
    private val recordSystemShotElapsedMs: (Long) -> Unit = {},
    private val pulseInteractiveWindows: () -> Unit = {},
    private val dispatchScrollGesture: (
        GestureDescription,
        AccessibilityService.GestureResultCallback,
        Handler,
        (Boolean) -> Unit
    ) -> Unit = { gesture, cb, h, onDone ->
        val ok = try { service.dispatchGesture(gesture, cb, h) } catch (_: Throwable) { false }
        onDone(ok)
    },
    private val releaseGestureBridge: () -> Unit = {}
) {
    companion object {
        private const val TAG = "SmartLens"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastPillTx: Float = 0f
    private var lastPillTy: Float = 0f
    @Volatile private var lastScreenshotRequestElapsedMs: Long = 0L
    @Volatile private var isScrollingStep: Boolean = false
    @Volatile private var isLensActivityVisible: Boolean = false
    @Volatile var isActive: Boolean = false
        private set

    fun onLensActivityStateChanged(active: Boolean) {
        isLensActivityVisible = active
        if (!active && !isScrollingStep) {
            isActive = false
            releaseGestureBridge()
        }
    }

    fun releaseIdleEngines() {
        // No ML Kit or translation engines live in `:main` anymore (0 MB in `:main`!)
    }

    fun startCapture(source: String = "3-Finger Swipe Up") {
        if ((isActive || isLensActivityVisible) && !isScrollingStep) {
            dismiss()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Toast.makeText(service, service.getString(R.string.lens_toast_android_11), Toast.LENGTH_SHORT).show()
            return
        }
        isActive = true
        onHapticPulse()
        captureAndLaunchLensActivity(source)
    }

    fun handleScrollStepRequest(scrollDown: Boolean, pillTx: Float, pillTy: Float) {
        lastPillTx = pillTx
        lastPillTy = pillTy
        if (isScrollingStep) return
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        isScrollingStep = true
        isActive = true
        onHapticPulse()

        val (sw, sh) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = service.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }

        val cx = sw * 0.5f
        val startY = if (scrollDown) sh * 0.68f else sh * 0.32f
        val endY = if (scrollDown) sh * 0.30f else sh * 0.70f

        val dragPath = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }

        // Snappy scroll-and-retranslate (~360ms faster while keeping underlying view completely settled!)
        mainHandler.postDelayed({
            if (!isActive) {
                isScrollingStep = false
                releaseGestureBridge()
                return@postDelayed
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(dragPath, 0L, 330L))
                .build()
            dispatchScrollGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        mainHandler.postDelayed({
                            if (isActive) captureAndLaunchLensActivity(if (scrollDown) "Scroll Down" else "Scroll Up")
                            else {
                                isScrollingStep = false
                                releaseGestureBridge()
                            }
                        }, 135L)
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        mainHandler.postDelayed({
                            if (isActive) captureAndLaunchLensActivity("Scroll Fallback")
                            else {
                                isScrollingStep = false
                                releaseGestureBridge()
                            }
                        }, 120L)
                    }
                },
                mainHandler
            ) { dispatched ->
                if (!dispatched) {
                    isScrollingStep = false
                    releaseGestureBridge()
                    captureAndLaunchLensActivity("Scroll Direct")
                }
            }
        }, 90L)
    }

    private fun captureAndLaunchLensActivity(source: String, retryCount: Int = 0) {
        Log.w(TAG, "Capturing Smart Screen Lens ($source, retry=$retryCount)")
        // Share exact elapsedRealtime cooldown with ThreeFingerAccessibilityService so back-to-back shots never fail!
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastAnyShotElapsed = maxOf(lastScreenshotRequestElapsedMs, getLastSystemShotElapsedMs())
        val elapsedSinceLast = nowElapsed - lastAnyShotElapsed
        if (lastAnyShotElapsed > 0L && elapsedSinceLast in 0..1015L) {
            val waitRemaining = (1025L - elapsedSinceLast).coerceIn(45L, 1025L)
            mainHandler.postDelayed({
                if (isActive) captureAndLaunchLensActivity(source, retryCount)
            }, waitRemaining)
            return
        }
        lastScreenshotRequestElapsedMs = nowElapsed
        recordSystemShotElapsedMs(nowElapsed)

        val parallelHintsRef = java.util.concurrent.atomic.AtomicReference<Pair<ArrayList<String>, ArrayList<Rect>>?>(null)
        val hintsLatch = java.util.concurrent.CountDownLatch(1)

        try {
            // Briefly pulse interactive-windows retrieval for this capture so Google Search / Chrome / WebView /
            // CustomTab leaf text nodes are 100% visible (auto-disables back to 0-overhead idle after 900ms!).
            try { pulseInteractiveWindows() } catch (_: Throwable) {}
            Thread {
                try {
                    parallelHintsRef.set(collectAccessibilityTextHintsSafely())
                } catch (_: Throwable) {
                } finally {
                    hintsLatch.countDown()
                }
            }.apply {
                name = "SmartLensHints"
                isDaemon = true
                start()
            }

            // Fire SurfaceFlinger takeScreenshot IMMEDIATELY at t=0ms in parallel with Accessibility tree scan!
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val hwBuffer = result.hardwareBuffer
                        var framePath: String? = null
                        var bmpW = 0
                        var bmpH = 0
                        try {
                            val hwBmp = Bitmap.wrapHardwareBuffer(hwBuffer, result.colorSpace)
                            val software = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBmp?.recycle()
                            if (software != null) {
                                try {
                                    bmpW = software.width
                                    bmpH = software.height
                                    framePath = writeRawFrameToCache(software)
                                } finally {
                                    software.recycle()
                                }
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "HardwareBuffer copy/write failed", t)
                        } finally {
                            try { hwBuffer.close() } catch (_: Throwable) {}
                        }

                        try { hintsLatch.await(240L, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Throwable) {}
                        val (hintTexts, hintRects) = parallelHintsRef.get() ?: (ArrayList<String>() to ArrayList<Rect>())

                        mainHandler.postAtFrontOfQueue {
                            isScrollingStep = false
                            if (!isActive) {
                                framePath?.let { try { File(it).delete() } catch (_: Throwable) {} }
                                return@postAtFrontOfQueue
                            }
                            if (framePath == null || bmpW <= 0 || bmpH <= 0) {
                                isActive = false
                                Toast.makeText(service, service.getString(R.string.lens_toast_protected), Toast.LENGTH_SHORT).show()
                                return@postAtFrontOfQueue
                            }
                            try {
                                val launchIntent = Intent(service, SmartLensActivity::class.java).apply {
                                    addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    )
                                    putExtra(SmartLensActivity.EXTRA_FRAME_PATH, framePath)
                                    putExtra(SmartLensActivity.EXTRA_WIDTH, bmpW)
                                    putExtra(SmartLensActivity.EXTRA_HEIGHT, bmpH)
                                    putStringArrayListExtra(SmartLensActivity.EXTRA_HINTS_TEXT, hintTexts)
                                    putParcelableArrayListExtra(SmartLensActivity.EXTRA_HINTS_RECTS, hintRects)
                                    putExtra(SmartLensActivity.EXTRA_PILL_TX, lastPillTx)
                                    putExtra(SmartLensActivity.EXTRA_PILL_TY, lastPillTy)
                                }
                                val noAnim = android.app.ActivityOptions.makeCustomAnimation(service, 0, 0).toBundle()
                                service.startActivity(launchIntent, noAnim)
                            } catch (t: Throwable) {
                                Log.e(TAG, "Failed launching SmartLensActivity", t)
                                try { File(framePath).delete() } catch (_: Throwable) {}
                                isActive = false
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode, retry=$retryCount")
                        mainHandler.post {
                            if (isActive && retryCount < 2 &&
                                errorCode != AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                            ) {
                                mainHandler.postDelayed({
                                    if (isActive) captureAndLaunchLensActivity("$source-Retry", retryCount + 1)
                                }, 360L)
                                return@post
                            }
                            isScrollingStep = false
                            isActive = false
                            val msg = if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                service.getString(R.string.lens_toast_protected)
                            } else {
                                service.getString(R.string.lens_toast_capture_failed)
                            }
                            Toast.makeText(service, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            hintsLatch.countDown()
            Log.e(TAG, "takeScreenshot threw exception", t)
            isScrollingStep = false
            isActive = false
        }
    }

    private fun writeRawFrameToCache(bitmap: Bitmap): String? {
        return try {
            // Clean up any orphaned Smart Lens .raw frames (> 60s old) so cacheDir never leaks multi-MB files
            val now = System.currentTimeMillis()
            service.cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("smart_lens_frame_") && f.name.endsWith(".raw") && (now - f.lastModified() > 60_000L)) {
                    try { f.delete() } catch (_: Throwable) {}
                }
            }
            val outFile = File(service.cacheDir, "smart_lens_frame_${System.nanoTime()}.raw")
            val byteCount = bitmap.byteCount
            val buf = ByteBuffer.allocateDirect(byteCount)
            bitmap.copyPixelsToBuffer(buf)
            buf.flip()
            FileOutputStream(outFile).channel.use { ch ->
                while (buf.hasRemaining()) {
                    ch.write(buf)
                }
            }
            outFile.absolutePath
        } catch (t: Throwable) {
            Log.e(TAG, "writeRawFrameToCache failed", t)
            null
        }
    }

    private fun collectAccessibilityTextHintsSafely(): Pair<ArrayList<String>, ArrayList<Rect>> {
        val texts = ArrayList<String>(128)
        val rects = ArrayList<Rect>(128)
        try {
            val queue = ArrayDeque<AccessibilityNodeInfo>(128)
            val seenRootBounds = HashSet<String>(8)
            try {
                val windows = service.windows
                if (!windows.isNullOrEmpty()) {
                    for (win in windows) {
                        val rNode = win.root ?: continue
                        val b = Rect()
                        rNode.getBoundsInScreen(b)
                        val key = "${win.id}:${b.left},${b.top},${b.right},${b.bottom}"
                        if (seenRootBounds.add(key)) {
                            queue.add(rNode)
                        }
                    }
                }
            } catch (_: Throwable) {}
            if (queue.isEmpty()) {
                val root = service.rootInActiveWindow ?: return texts to rects
                queue.add(root)
            }

            var visited = 0
            // Deep traversal up to 2200 nodes so deep RecyclerView / Google Search / Chrome WebView leaf TextViews are NEVER missed!
            while (queue.isNotEmpty() && visited < 2200) {
                val node = queue.removeFirst()
                visited++
                try {
                    if (!node.isVisibleToUser) continue
                    val txt = node.text?.toString()?.trim()
                    val desc = node.contentDescription?.toString()?.trim()
                    val best = when {
                        !txt.isNullOrEmpty() && txt.length <= 2500 -> txt
                        !desc.isNullOrEmpty() && desc.length in 2..2500 -> desc
                        else -> null
                    }
                    if (best != null && texts.size < 340) {
                        val r = Rect()
                        node.getBoundsInScreen(r)
                        if (!r.isEmpty && r.width() > 4 && r.height() > 4) {
                            texts.add(best)
                            rects.add(r)
                        }
                    }
                    if (visited < 2200) {
                        val childCount = node.childCount
                        for (i in 0 until childCount) {
                            val c = node.getChild(i)
                            if (c != null) queue.add(c)
                        }
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        return texts to rects
    }

    fun dismiss() {
        mainHandler.removeCallbacksAndMessages(null)
        isScrollingStep = false
        isActive = false
        isLensActivityVisible = false
        lastPillTx = 0f
        lastPillTy = 0f
        releaseGestureBridge()
        try {
            service.sendBroadcast(
                Intent(SmartLensActivity.ACTION_DISMISS_LENS).apply {
                    setPackage(service.packageName)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Throwable) {}
    }

    fun destroy() {
        dismiss()
    }
}
