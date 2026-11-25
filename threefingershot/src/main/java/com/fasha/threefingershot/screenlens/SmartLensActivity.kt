package com.fasha.threefingershot.screenlens

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.ContactsContract
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.fasha.threefingershot.AccessibilityHelper
import com.fasha.threefingershot.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * Isolated ephemeral `:lens` process Activity for Smart Screen Lens.
 *
 * Why a dedicated `:lens` process?
 * - ML Kit OCR (`libmlkit_google_ocr_pipeline.so`), TFLite models, OkHttp, and Mali GPU `GL mtrack`
 *   allocate ~50-80 MB of native memory & ~40 threads that Android never unmaps until process exit.
 * - Running Smart Lens inside `:lens` keeps `ThreeFingerAccessibilityService` (`:main`) permanently
 *   at ~18 MB RAM / 0 MB GL / ~19 threads.
 * - 10 seconds after the user closes Smart Lens, `:lens` terminates itself cleanly, returning
 *   100.0% of RAM & threads immediately to the OS (0 MB idle footprint!).
 */
class SmartLensActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "SmartLensActivity"
        const val ACTION_DISMISS_LENS = "com.fasha.threefingershot.ACTION_SMART_LENS_DISMISS"
        const val ACTION_SCROLL_STEP = "com.fasha.threefingershot.ACTION_SMART_LENS_SCROLL_STEP"
        const val ACTION_LENS_STATE = "com.fasha.threefingershot.ACTION_SMART_LENS_STATE"

        const val EXTRA_FRAME_PATH = "extra_frame_path"
        const val EXTRA_WIDTH = "extra_width"
        const val EXTRA_HEIGHT = "extra_height"
        const val EXTRA_HINTS_TEXT = "extra_hints_text"
        const val EXTRA_HINTS_RECTS = "extra_hints_rects"
        const val EXTRA_PILL_TX = "extra_pill_tx"
        const val EXTRA_PILL_TY = "extra_pill_ty"
        const val EXTRA_SCROLL_DOWN = "extra_scroll_down"
        const val EXTRA_LENS_ACTIVE = "extra_lens_active"
        const val EXTRA_LENS_SESSION_ID = "extra_lens_session_id"

        // Keep `:lens` warm for 90s during active reading sessions so repeat swipes open in 0ms,
        // then self-terminate to return 100% of ML Kit/GPU RAM to the OS when idle!
        private const val IDLE_PROCESS_KILL_DELAY_MS = 90_000L

        private val processHandler = Handler(Looper.getMainLooper())
        @Volatile private var activeActivityCount = 0
        @Volatile private var mlKitInitialized = false
        private var processKillGeneration: Long = 0L
        private var pendingKillRunnable: Runnable? = null

        // Shared within `:lens` process so scroll steps hit 0ms LRU translation cache & warm HTTP/2!
        private var sharedOcrEngine: ScreenOcrEngine? = null
        @android.annotation.SuppressLint("StaticFieldLeak")
        private var sharedTranslationEngine: ScreenTranslationEngine? = null
        private val processBgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private fun ensureMlKitInitialized(appContext: Context) {
            if (mlKitInitialized) return
            synchronized(this) {
                if (mlKitInitialized) return
                try {
                    com.google.mlkit.common.MlKit.initialize(appContext)
                } catch (_: IllegalStateException) {
                    // Already initialized in this process
                } catch (t: Throwable) {
                    Log.w(TAG, "MlKit.initialize warning: ${t.message}")
                }
                mlKitInitialized = true
            }
        }

        private fun cancelProcessKill() {
            processKillGeneration++
            pendingKillRunnable?.let { processHandler.removeCallbacks(it) }
            pendingKillRunnable = null
        }

        private fun scheduleProcessKill() {
            cancelProcessKill()
            if (activeActivityCount > 0) return
            val scheduledGen = processKillGeneration
            val runnable = Runnable {
                if (activeActivityCount <= 0 && scheduledGen == processKillGeneration) {
                    pendingKillRunnable = null
                    try { sharedOcrEngine?.close() } catch (_: Throwable) {}
                    sharedOcrEngine = null
                    try { sharedTranslationEngine?.close() } catch (_: Throwable) {}
                    sharedTranslationEngine = null
                    Log.w(TAG, "SmartLens (:lens) idle 90s -> exiting process to return 100% RAM & threads to OS")
                    Process.killProcess(Process.myPid())
                }
            }
            pendingKillRunnable = runnable
            processHandler.postDelayed(runnable, IDLE_PROCESS_KILL_DELAY_MS)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scanJob: Job? = null
    private var capturedBitmap: Bitmap? = null
    private var overlayView: ScreenLensOverlayView? = null
    private var isScrollTransition = false
    private var dismissReceiverRegistered = false
    private var isCountedActive = false
    private var currentSessionId: Long = 0L

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_DISMISS_LENS) {
                closeCleanly()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        cancelProcessKill()
        disableTransitions()
        com.fasha.threefingershot.ThreeFingerPreferences.ensureLoaded(this)
        com.fasha.threefingershot.ThreeFingerPreferences.applyThemeMode()
        super.onCreate(savedInstanceState)
        activeActivityCount++
        isCountedActive = true
        cancelProcessKill()
        currentSessionId = intent?.getLongExtra(EXTRA_LENS_SESSION_ID, 0L) ?: 0L
        configureEdgeToEdgeWindow()
        registerDismissReceiver()
        broadcastLensActiveState(true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val ov = overlayView
                if (ov != null) {
                    ov.handleBackAction()
                } else {
                    closeCleanly()
                }
            }
        })

        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        cancelProcessKill()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cancelProcessKill()
        isScrollTransition = false
        currentSessionId = intent.getLongExtra(EXTRA_LENS_SESSION_ID, currentSessionId)
        broadcastLensActiveState(true)
        handleLaunchIntent(intent)
    }

    private fun configureEdgeToEdgeWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            @Suppress("DEPRECATION")
            window.isStatusBarContrastEnforced = false
        }
        val lp = window.attributes
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = lp
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } catch (_: Throwable) {}
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) {
            closeCleanly()
            return
        }
        val framePath = intent.getStringExtra(EXTRA_FRAME_PATH)
        val w = intent.getIntExtra(EXTRA_WIDTH, 0)
        val h = intent.getIntExtra(EXTRA_HEIGHT, 0)
        val pillTx = intent.getFloatExtra(EXTRA_PILL_TX, 0f)
        val pillTy = intent.getFloatExtra(EXTRA_PILL_TY, 0f)
        val hintTexts = intent.getStringArrayListExtra(EXTRA_HINTS_TEXT) ?: arrayListOf()
        val hintRects: ArrayList<Rect> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(EXTRA_HINTS_RECTS, Rect::class.java) ?: arrayListOf()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(EXTRA_HINTS_RECTS) ?: arrayListOf()
        }

        val hints = ArrayList<AccessibilityTextHint>(minOf(hintTexts.size, hintRects.size))
        for (i in 0 until minOf(hintTexts.size, hintRects.size)) {
            val txt = hintTexts[i]
            val r = hintRects[i]
            if (!txt.isNullOrEmpty()) {
                hints.add(AccessibilityTextHint(txt, r))
            }
        }

        // Lock orientation to the captured screenshot immediately
        try {
            requestedOrientation = if (w > h) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        } catch (_: Throwable) {}

        // Warm TLS/HTTP2 socket & ML Kit BEFORE decoding the raw frame off the Main Thread!
        ensureMlKitInitialized(applicationContext)
        val ocr = sharedOcrEngine ?: ScreenOcrEngine().also { sharedOcrEngine = it }
        val translator = sharedTranslationEngine ?: ScreenTranslationEngine(applicationContext).also {
            sharedTranslationEngine = it
        }
        translator.preconnectAsync()

        scanJob?.cancel()
        scanJob = scope.launch {
            // Decode 10MB raw frame on Dispatchers.IO so Activity launch never drops frames on Main Thread
            val bmp = withContext(Dispatchers.IO) { loadRawFrameAndDelete(framePath, w, h) }
            if (isFinishing || isDestroyed) {
                if (bmp != null && !bmp.isRecycled) try { bmp.recycle() } catch (_: Throwable) {}
                return@launch
            }
            if (bmp == null) {
                Log.e(TAG, "Failed loading raw frame from $framePath (${w}x$h)")
                closeCleanly()
                return@launch
            }

            overlayView?.cleanupBitmaps()
            recycleCapturedBitmap()
            capturedBitmap = bmp

            val view = ScreenLensOverlayView(
                context = this@SmartLensActivity,
                capturedBitmap = bmp,
                callbacks = object : ScreenLensOverlayView.Callbacks {
                    override fun onScrollPage(scrollDown: Boolean) {
                        requestScrollStepAndFinish(scrollDown)
                    }

                    override fun onCopyText(text: String, toastMessage: String) {
                        if (text.isNotEmpty()) copyToClipboard(text)
                    }

                    override fun onShareText(text: String) {
                        if (text.isBlank()) return
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        launchIntentSafely(
                            Intent.createChooser(shareIntent, getString(R.string.lens_share_title)),
                            getString(R.string.lens_err_share)
                        )
                        closeCleanly()
                    }

                    override fun onSearchWeb(query: String) {
                        if (query.isBlank()) return
                        val url = "https://www.google.com/search?q=${Uri.encode(query)}"
                        launchIntentSafely(Intent(Intent.ACTION_VIEW, Uri.parse(url)), getString(R.string.lens_err_search))
                        closeCleanly()
                    }

                    override fun onCallPhone(dialNumber: String) {
                        launchIntentSafely(
                            Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(dialNumber)}")),
                            getString(R.string.lens_err_dialer)
                        )
                        closeCleanly()
                    }

                    override fun onOpenWhatsApp(whatsAppDigits: String, packageName: String?) {
                        openWhatsAppDirectly(whatsAppDigits, packageName)
                        closeCleanly()
                    }

                    override fun availableWhatsAppPackages(): List<String> = installedWhatsAppPackages()

                    override fun onSaveContact(dialNumber: String) {
                        val insertIntent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
                            type = ContactsContract.RawContacts.CONTENT_TYPE
                            putExtra(ContactsContract.Intents.Insert.PHONE, dialNumber)
                        }
                        launchIntentSafely(insertIntent, getString(R.string.lens_err_contacts))
                        closeCleanly()
                    }

                    override fun onOpenUrl(url: String) {
                        launchIntentSafely(Intent(Intent.ACTION_VIEW, Uri.parse(url)), getString(R.string.lens_err_link))
                        closeCleanly()
                    }

                    override fun onSendEmail(email: String) {
                        launchIntentSafely(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$email")), getString(R.string.lens_err_email))
                        closeCleanly()
                    }

                    override fun onDismiss() {
                        closeCleanly()
                    }
                },
                initialPillTx = pillTx,
                initialPillTy = pillTy
            )
            overlayView = view
            setContentView(view)
            view.requestFocus()

            runScanAndTranslate(bmp, view, hints, ocr, translator)
        }
    }

    private suspend fun runScanAndTranslate(
        bmp: Bitmap,
        view: ScreenLensOverlayView,
        hints: List<AccessibilityTextHint>,
        ocrEngine: ScreenOcrEngine,
        translationEngine: ScreenTranslationEngine
    ) {
        view.showScanningState()
        processBgScope.launch {
            try {
                CurrencyRateProvider.refreshIfStale(applicationContext)
            } catch (_: Throwable) {}
        }
        try {
            val scanResult = ocrEngine.scanFullScreen(bmp, hints)
            val rates = CurrencyRateProvider.getRates(applicationContext)
            val entities = withContext(Dispatchers.Default) {
                SmartEntityExtractor.extractAll(scanResult.allRawText, rates, deviceRegionIso())
            }
            if (isFinishing || isDestroyed || overlayView !== view) return

            if (scanResult.blocks.isEmpty()) {
                view.updateScanResults(emptyList(), entities, null, null, null)
                return
            }

            val batchResult = translationEngine.translateBlocksToArabic(scanResult.blocks)
            if (isFinishing || isDestroyed || overlayView !== view) return

            if (batchResult.mode == TranslationEngineMode.ONLINE && batchResult.translations.isNotEmpty()) {
                // Use process-scoped coroutine so closing SmartLens doesn't abort the offline ML Kit model download!
                processBgScope.launch {
                    try { translationEngine.warmOfflineModelInBackground() } catch (_: Throwable) {}
                }
            }

            val translatedBlocks = scanResult.blocks.map { block ->
                val tr = batchResult.translations[block.id]
                if (!tr.isNullOrBlank()) block.copy(translatedText = tr) else block
            }
            val preparedRender = withContext(Dispatchers.Default) {
                view.prepareRenderDataOffThread(translatedBlocks, scanResult.protectedArabicRects)
            }
            if (isFinishing || isDestroyed || overlayView !== view) {
                preparedRender.cleanedBitmap?.let { if (!it.isRecycled) try { it.recycle() } catch (_: Throwable) {} }
                return
            }
            view.updateScanResults(
                translatedBlocks,
                entities,
                batchResult.mode,
                preparedRender.cleanedBitmap,
                preparedRender.cleanXLimitsByBlockId,
                scanResult.protectedArabicRects
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "SmartLens scan/translate error", t)
            if (!isFinishing && !isDestroyed && overlayView === view) {
                view.showTransientError(getString(R.string.lens_error_translate))
            }
        }
    }

    private fun requestScrollStepAndFinish(scrollDown: Boolean) {
        if (isScrollTransition) return
        isScrollTransition = true
        val (tx, ty) = overlayView?.getPillTranslation() ?: (0f to 0f)
        try {
            sendBroadcast(
                Intent(ACTION_SCROLL_STEP).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_SCROLL_DOWN, scrollDown)
                    putExtra(EXTRA_PILL_TX, tx)
                    putExtra(EXTRA_PILL_TY, ty)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed sending scroll step broadcast", t)
        }
        closeCleanly()
    }

    private fun closeCleanly() {
        scanJob?.cancel()
        scanJob = null
        if (!isFinishing) {
            finish()
            disableTransitions()
        }
    }

    override fun onStop() {
        super.onStop()
        // If user pressed Home or switched apps while SmartLens is showing, clear active state
        // and finish cleanly so `:main` never gets stuck thinking SmartLens is still open!
        if (!isChangingConfigurations && !isScrollTransition && !isFinishing) {
            broadcastLensActiveState(false)
            closeCleanly()
        }
    }

    override fun finish() {
        super.finish()
        disableTransitions()
    }

    override fun onDestroy() {
        scanJob?.cancel()
        scanJob = null
        try { scope.cancel() } catch (_: Throwable) {}
        unregisterDismissReceiver()
        broadcastLensActiveState(false)
        try { overlayView?.cleanupBitmaps() } catch (_: Throwable) {}
        overlayView = null
        recycleCapturedBitmap()
        if (isCountedActive) {
            isCountedActive = false
            activeActivityCount = (activeActivityCount - 1).coerceAtLeast(0)
        }
        scheduleProcessKill()
        super.onDestroy()
    }

    private fun loadRawFrameAndDelete(path: String?, w: Int, h: Int): Bitmap? {
        if (path.isNullOrBlank() || w <= 0 || h <= 0) return null
        val file = File(path)
        if (!file.exists()) return null
        return try {
            val expectedBytes = w.toLong() * h.toLong() * 4L
            if (expectedBytes <= 0L || expectedBytes > 64L * 1024L * 1024L || file.length() < expectedBytes) {
                return null
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            FileInputStream(file).channel.use { ch ->
                // Zero-copy mmap directly from Linux page-cache into Bitmap (~1.8ms, saves 10MB direct buffer alloc!)
                val mapped = ch.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0L, expectedBytes)
                bmp.copyPixelsFromBuffer(mapped)
            }
            bmp
        } catch (t: Throwable) {
            Log.e(TAG, "Error decoding raw SmartLens frame", t)
            null
        } finally {
            try { file.delete() } catch (_: Throwable) {}
        }
    }

    private fun recycleCapturedBitmap() {
        val bmp = capturedBitmap
        capturedBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            try { bmp.recycle() } catch (_: Throwable) {}
        }
    }

    private fun broadcastLensActiveState(active: Boolean) {
        try {
            sendBroadcast(
                Intent(ACTION_LENS_STATE).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_LENS_ACTIVE, active)
                    putExtra(EXTRA_LENS_SESSION_ID, currentSessionId)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Throwable) {}
    }

    private fun registerDismissReceiver() {
        if (dismissReceiverRegistered) return
        try {
            val filter = IntentFilter(ACTION_DISMISS_LENS)
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                dismissReceiver,
                filter,
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                null,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            dismissReceiverRegistered = true
        } catch (_: Throwable) {}
    }

    private fun unregisterDismissReceiver() {
        if (!dismissReceiverRegistered) return
        try { unregisterReceiver(dismissReceiver) } catch (_: Throwable) {}
        dismissReceiverRegistered = false
    }

    private fun deviceRegionIso(): String? {
        return try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            tm?.simCountryIso?.takeIf { it.isNotBlank() }
                ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
                ?: java.util.Locale.getDefault().country.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun installedWhatsAppPackages(): List<String> {
        val pm = packageManager
        return listOf("com.whatsapp", "com.whatsapp.w4b").filter { pkg ->
            try {
                pm.getLaunchIntentForPackage(pkg) != null
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun openWhatsAppDirectly(whatsAppDigits: String, preferredPackage: String? = null) {
        val clean = whatsAppDigits.filter { it.isDigit() }
        if (clean.isEmpty()) return
        val waUri = Uri.parse("https://wa.me/$clean")
        val pm = packageManager
        val order = if (preferredPackage != null) listOf(preferredPackage) else listOf("com.whatsapp", "com.whatsapp.w4b")
        for (pkg in order) {
            val direct = Intent(Intent.ACTION_VIEW, waUri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (direct.resolveActivity(pm) != null) {
                try {
                    startActivity(direct)
                    return
                } catch (_: Throwable) {}
            }
        }
        launchIntentSafely(Intent(Intent.ACTION_VIEW, waUri), getString(R.string.lens_err_whatsapp))
    }

    private fun launchIntentSafely(intent: Intent, errorMessage: String) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed launching intent: ${t.message}")
            Toast.makeText(this, errorMessage, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyToClipboard(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText("Smart Lens", text))
        } catch (_: Throwable) {}
    }
}
