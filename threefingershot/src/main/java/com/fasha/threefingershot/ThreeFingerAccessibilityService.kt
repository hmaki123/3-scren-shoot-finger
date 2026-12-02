package com.fasha.threefingershot

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ComponentCallbacks2
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityGestureEvent
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Region
import android.hardware.camera2.CameraManager
import androidx.core.content.FileProvider
import android.media.AudioManager
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.telephony.TelephonyCallback
import android.telephony.PhoneStateListener
import android.media.MediaScannerConnection
import android.net.Uri
import android.app.KeyguardManager
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.ContextThemeWrapper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.widget.ImageView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import android.accessibilityservice.GestureDescription
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.widget.FrameLayout
import android.widget.TextView
import android.database.ContentObserver
import android.provider.Settings
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.media.MediaActionSound
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

class ThreeFingerAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ThreeFingerAccessibilityService? = null
            private set
        private const val TAG = "3FingerShot"

        private const val COOLDOWN_MS = 400L

        // Active Volume Adjustment session window (ms while volume slider is showing)
        private const val VOLUME_UI_ACTIVE_WINDOW_MS = 2500L

        // Default floating preview duration (overridable live via ThreeFingerPreferences: 2s / 4s / 6s)
        private const val PREVIEW_DISPLAY_DURATION_MS = 4000L

        @Volatile var isSavingOwnScreenshot = false
        @Volatile var lastOurScreenshotTime = 0L
        @Volatile var isMediaProjectionPending = false
        @Volatile var currentTopPackage: String = ""
        @Volatile private var lastUnexpectedUnbindHealElapsedMs = 0L
        @Volatile private var lastPoisonedConnectionHealElapsedMs = 0L

        private val screenshotSaveGen = java.util.concurrent.atomic.AtomicInteger(0)
        private val ownSaveHandler = Handler(Looper.getMainLooper())
        private val clearOwnSaveRunnable = Runnable { isSavingOwnScreenshot = false }

        fun markOwnScreenshotSave() {
            screenshotSaveGen.incrementAndGet()
            ownSaveHandler.removeCallbacksAndMessages(null)
            isSavingOwnScreenshot = true
            lastOurScreenshotTime = SystemClock.uptimeMillis()
            ownSaveHandler.postDelayed(clearOwnSaveRunnable, 5000L)
        }

        fun finishOwnScreenshotSave(delayMs: Long = 2000L) {
            val gen = screenshotSaveGen.get()
            ownSaveHandler.removeCallbacksAndMessages(null)
            ownSaveHandler.postDelayed({
                if (screenshotSaveGen.get() == gen) {
                    isSavingOwnScreenshot = false
                }
            }, delayMs)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r -> Thread(r, "FashaFastShot").apply { isDaemon = true; priority = Thread.MAX_PRIORITY } }
    ).apply { allowCoreThreadTimeOut(true) }
    // Dedicated executor for heavy long-screenshot stitching so it NEVER blocks the single
    // MAX_PRIORITY takeScreenshot-callback thread (a normal shot right after a long one stays instant).
    private val stitchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r -> Thread(r, "FashaStitch").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
    ).apply { allowCoreThreadTimeOut(true) }
    private val pilferExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r ->
            Thread(r, "FashaPilfer").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }
        }
    ).apply { allowCoreThreadTimeOut(true) }
    private val feedbackExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r ->
            Thread(r, "FashaFeedback").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        }
    ).apply { allowCoreThreadTimeOut(true) }
    private var smartLensController: com.fasha.threefingershot.screenlens.SmartLensController? = null
    private val imageSaveExecutor = java.util.concurrent.ThreadPoolExecutor(
        2,
        2,
        30L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(12),
        { r -> Thread(r, "FashaImgSave").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }
    private var prewarmedPreviewView: View? = null
    private var audioManager: AudioManager? = null
    private var windowManager: WindowManager? = null
    private var powerManager: PowerManager? = null
    private var keyguardManager: KeyguardManager? = null
    @Volatile private var cachedVibrator: Vibrator? = null
    @Volatile private var lastShotTime = 0L
    @Volatile private var lastTakeScreenshotElapsedMs = 0L

    // Dedicated high-priority thread for instant clipboard copy (never queues behind slow MediaStore Gallery writes!)
    private val clipboardExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r ->
            Thread(r, "FashaFastClipboard").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY - 1
            }
        }
    ).apply { allowCoreThreadTimeOut(true) }

    private fun executeClipboardTask(task: () -> Unit): Boolean {
        return try {
            if (!clipboardExecutor.isShutdown) {
                clipboardExecutor.execute(task)
                true
            } else {
                false
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            false
        }
    }

    private fun executeSaveTask(task: () -> Unit): Boolean {
        return try {
            if (!imageSaveExecutor.isShutdown) {
                imageSaveExecutor.execute(task)
                true
            } else {
                false
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "imageSaveExecutor rejected task: ${e.message}")
            false
        }
    }

    fun isPausedForBanking(): Boolean = isInstaPayPaused

    // ── Floating Screenshot Preview on the left ──
    private var floatingPreviewView: View? = null
    private var activeCaptureEffectView: OppoScreenshotEffectView? = null
    private var activeCaptureEffectAnimator: ValueAnimator? = null
    private var activeCaptureEffectCleanup: Runnable? = null
    private var dismissPreviewRunnable: Runnable? = null
    private var previewLongPressCopyRunnable: Runnable? = null
    private var copiedPopupView: View? = null
    private var dismissCopiedPopupRunnable: Runnable? = null
    private var activePreviewVelocityTracker: android.view.VelocityTracker? = null
    private var currentSavedUri: Uri? = null
    private var isPendingOpenWith = false
    private var currentScreenshotToken = 0L
    @Volatile private var isSaveInFlight = false
    private var inFlightSaveToken = 0L
    private val pendingSaveCallbacks = mutableMapOf<Long, MutableList<(Uri?) -> Unit>>()

    // ── Long / Scroll Screenshot State ──
    @Volatile private var isScrollCapturing = false
    private var captureBottomBarView: View? = null
    private val scrollBitmaps = mutableListOf<Bitmap>()
    @Volatile private var conveyorFailureCount = 0
    @Volatile private var scrollSessionToken = 0L

    // ── Cross-process Secret Camera (:camera) state ──
    @Volatile private var isSecretCameraRecording = false
    @Volatile private var lastCameraRunningCheckElapsed = 0L
    private var serviceControlReceiverRegistered = false
    private var screenStateReceiverRegistered = false
    private var displayListenerRegistered = false
    @Volatile private var lastKnownDisplayState = Display.STATE_ON
    private val displayStateListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || isInstaPayPaused) return
            val dm = getSystemService(DISPLAY_SERVICE) as? DisplayManager ?: return
            val state = dm.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: return
            if (state == lastKnownDisplayState) return
            val wasOn = lastKnownDisplayState == Display.STATE_ON
            lastKnownDisplayState = state
            val isNowDarkOrDoze = state == Display.STATE_OFF ||
                state == Display.STATE_DOZE ||
                state == Display.STATE_DOZE_SUSPEND
            if (isNowDarkOrDoze && wasOn) {
                ThreeFingerPreferences.ensureLoaded(this@ThreeFingerAccessibilityService)
                if (ThreeFingerPreferences.secretCameraEnabled || isSecretCameraCurrentlyRecording()) {
                    // Arm FashaScreenOffSession at 0ms when entering AOD/Dozing — well BEFORE
                    // ACTION_SCREEN_OFF (which can trail by 5–9s on AOD) and BEFORE Usf_Hiber freezes UID!
                    val amNow = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
                    musicWasActiveAtScreenOff = amNow != null && isExternalMusicPlaying(amNow)
                    Log.w(TAG, "Display entered DOZE/OFF (state=$state) -> pre-arming screen-off volume listener at 0ms")
                    recomputeInteractiveWindowsState()
                    enableScreenOffVolumeCapture()
                }
            }
        }
    }
    private val serviceControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                SecretCameraService.ACTION_CAMERA_STATE_CHANGED -> {
                    val active = intent.getBooleanExtra(SecretCameraService.EXTRA_IS_RECORDING, false)
                    isSecretCameraRecording = active
                    if (active) {
                        volUpTripleCount = 0
                        firstVolUpTapTime = 0L
                        secretTapSequenceStartTime = 0L
                        handler.removeCallbacks(resetSecretTapRunnable)
                    }
                    recomputeInteractiveWindowsState()
                    Log.d(TAG, "Received SECRET_CAMERA_STATE_CHANGED: active=$active")
                }
                AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT -> {
                    Log.w(TAG, "Received ACTION_RESUME_FROM_INSTAPAY_DORMANT broadcast")
                    resumeFromInstaPayDormant()
                }
                com.fasha.threefingershot.screenlens.SmartLensActivity.ACTION_SCROLL_STEP -> {
                    if (isInstaPayPaused) return
                    val scrollDown = intent.getBooleanExtra(
                        com.fasha.threefingershot.screenlens.SmartLensActivity.EXTRA_SCROLL_DOWN,
                        true
                    )
                    val tx = intent.getFloatExtra(
                        com.fasha.threefingershot.screenlens.SmartLensActivity.EXTRA_PILL_TX,
                        0f
                    )
                    val ty = intent.getFloatExtra(
                        com.fasha.threefingershot.screenlens.SmartLensActivity.EXTRA_PILL_TY,
                        0f
                    )
                    getOrCreateSmartLensController().handleScrollStepRequest(scrollDown, tx, ty)
                }
                com.fasha.threefingershot.screenlens.SmartLensActivity.ACTION_LENS_STATE -> {
                    val active = intent.getBooleanExtra(
                        com.fasha.threefingershot.screenlens.SmartLensActivity.EXTRA_LENS_ACTIVE,
                        false
                    )
                    smartLensController?.onLensActivityStateChanged(active)
                }
                ThreeFingerPreferences.ACTION_SETTINGS_CHANGED -> {
                    ThreeFingerPreferences.reloadFromDisk(this@ThreeFingerAccessibilityService)
                    recomputeInteractiveWindowsState()
                    val pm = getSystemService(POWER_SERVICE) as? PowerManager
                    if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) {
                        disableScreenOffVolumeCapture()
                        releaseScreenOffWakeLock()
                    } else if (pm?.isInteractive == false && ThreeFingerPreferences.secretCameraEnabled) {
                        enableScreenOffVolumeCapture()
                    }
                }
                AccessibilityHelper.ACTION_TRIGGER_SMART_LENS -> {
                    if (!isInstaPayPaused) {
                        triggerSmartScreenLens("Studio Launch")
                    }
                }
                AccessibilityHelper.ACTION_DISABLE_SERVICE_SELF -> {
                    val pauseReason = intent.getStringExtra("pause_reason")
                    if (!pauseReason.isNullOrBlank()) {
                        pauseForInstaPay(pauseReason)
                    } else {
                        try { disableSelf() } catch (_: Exception) {}
                    }
                }
                AccessibilityHelper.ACTION_REFRESH_CALL_CALLBACK -> {
                    ensureCallStateCallbackRegistered()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun isSecretCameraServiceRunning(): Boolean {
        return try {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return false
            am.getRunningServices(64).any {
                it.service.className == SecretCameraService::class.java.name
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isSecretCameraCurrentlyRecording(): Boolean {
        if (SecretCameraService.isSessionOrRecordingActive()) {
            isSecretCameraRecording = true
            return true
        }
        val active = isSecretCameraRecording
        if (!active) return false
        val nowElapsed = SystemClock.elapsedRealtime()
        val elapsedSinceToggle = nowElapsed - lastCameraToggleTime
        // Throttle AMS getRunningServices IPC so hot volume key events never stall the main thread.
        if (elapsedSinceToggle > 5000L && nowElapsed - lastCameraRunningCheckElapsed > 3000L) {
            lastCameraRunningCheckElapsed = nowElapsed
            if (!isSecretCameraServiceRunning()) {
                isSecretCameraRecording = false
                try {
                    getSharedPreferences(SecretCameraService.PREFS_STATE, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(SecretCameraService.KEY_IS_RECORDING, false)
                        .apply()
                } catch (_: Exception) {}
                return false
            }
        }
        return true
    }

    private fun registerServiceControlReceiver() {
        if (serviceControlReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(SecretCameraService.ACTION_CAMERA_STATE_CHANGED)
            addAction(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT)
            addAction(AccessibilityHelper.ACTION_TRIGGER_SMART_LENS)
            addAction(AccessibilityHelper.ACTION_DISABLE_SERVICE_SELF)
            addAction(AccessibilityHelper.ACTION_REFRESH_CALL_CALLBACK)
            addAction(com.fasha.threefingershot.screenlens.SmartLensActivity.ACTION_SCROLL_STEP)
            addAction(com.fasha.threefingershot.screenlens.SmartLensActivity.ACTION_LENS_STATE)
            addAction(ThreeFingerPreferences.ACTION_SETTINGS_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(
                    serviceControlReceiver,
                    filter,
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                    handler,
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                registerReceiver(
                    serviceControlReceiver,
                    filter,
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                    handler
                )
            }
            serviceControlReceiverRegistered = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed registering serviceControlReceiver", e)
        }
    }

    private fun unregisterServiceControlReceiver() {
        if (!serviceControlReceiverRegistered) return
        try {
            unregisterReceiver(serviceControlReceiver)
        } catch (_: Exception) {}
        serviceControlReceiverRegistered = false
    }

    // ── Secret Camera (Vol Up 3x fast when locked/screen-off) ──
    private var volUpTripleCount = 0
    private var lastVolUpTapTime = 0L
    private var firstVolUpTapTime = 0L
    private var lastHandledSecretTapTime = 0L
    private var lastHardwareSecretKeyTime = 0L
    @Volatile private var lastProgrammaticVolumeSetTime = 0L
    // Fast consecutive presses with generous 900ms interval and 2300ms total window
    private val VOL_UP_MAX_INTERVAL_MS = 900L
    private val VOL_UP_TOTAL_WINDOW_MS = 2300L
    // Tighter deliberate 3x burst when sharing Vol-Up with a silent screen-off listener (e.g. Tasbeeh)
    private val VOL_UP_INTERCEPTOR_MAX_INTERVAL_MS = 385L
    private val VOL_UP_INTERCEPTOR_TOTAL_WINDOW_MS = 950L
    @Volatile private var musicWasActiveAtScreenOff = false
    @Volatile private var silentVolumeInterceptorDetected = false
    @Volatile private var lastRawScreenOffVolUpTime = 0L
    @Volatile private var lastRawScreenOffVolUpPrev = -1
    @Volatile private var lastRawScreenOffVolUpNew = -1
    private val resetSecretTapRunnable = Runnable {
        if (volUpTripleCount in 1..2) {
            Log.d(TAG, "Vol-Up sequence expired (too slow) -> resetting count from $volUpTripleCount to 0")
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
        }
        releaseScreenOffWakeLock()
    }

    private var silentScreenOffTrack: AudioTrack? = null
    private var audioPlaybackCallback: AudioManager.AudioPlaybackCallback? = null
    private val rearmScreenOffRunnable = Runnable {
        if (isInstaPayPaused) return@Runnable
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
        if (pm?.isInteractive == false && am != null && !isExternalMusicPlaying(am)) {
            startScreenOffAudioKeepAlive()
            startMediaSessionVolumeControl()
        }
    }

    private fun samplePlaybackConfigs(configs: List<AudioPlaybackConfiguration>?): List<PlaybackUsageSample> {
        if (configs.isNullOrEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return configs.map { cfg ->
            val attrs = cfg.audioAttributes
            PlaybackUsageSample(usage = attrs.usage, contentType = attrs.contentType)
        }
    }

    private fun isSilentAudioKeepAlivePlaying(): Boolean {
        val track = silentScreenOffTrack ?: return false
        return try {
            track.playState == AudioTrack.PLAYSTATE_PLAYING
        } catch (_: Exception) {
            false
        }
    }

    private fun isExternalMusicPlaying(am: AudioManager): Boolean {
        return try {
            if (am.mode != AudioManager.MODE_NORMAL) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Use activePlaybackConfigurations directly on API 26+ so lingering 2s AudioFlinger mixer tails
                // from lockscreen lock-sounds or UI touch clicks (USAGE_ASSISTANCE_SONIFICATION) NEVER block triple-tap!
                val configs = am.activePlaybackConfigurations
                val samples = samplePlaybackConfigs(configs)
                val silentActive = isSilentAudioKeepAlivePlaying()
                return ScreenOffAudioPolicy.hasExternalMediaSample(
                    activeSamples = samples,
                    expectedOwnCount = if (silentActive) 1 else 0
                )
            }
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = am.mode,
                isMusicActive = am.isMusicActive,
                silentKeepAliveActive = isSilentAudioKeepAlivePlaying(),
                activeSamples = emptyList()
            )
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Distinguishes real media playback (Spotify/YouTube/calls) from companion silent screen-off
     * volume-key listeners (e.g. a silent AudioTrack started *after* LCD off or snapping volume back).
     */
    private fun isRealExternalMusicBlockingSecretCamera(
        am: AudioManager?,
        isLockscreenInteractive: Boolean
    ): Boolean {
        if (am == null) return false
        if (am.mode != AudioManager.MODE_NORMAL) return true
        if (!isExternalMusicPlaying(am)) return false
        if (silentVolumeInterceptorDetected) return false
        if (!musicWasActiveAtScreenOff && (isLockscreenInteractive || isScreenDarkOrLocked())) {
            silentVolumeInterceptorDetected = true
            return false
        }
        return true
    }

    private var screenOffSavedMusicVol = -1
    // Disabled continuous looping PCM AudioTrack: MediaSession remote VolumeProvider + dynamic
    // screen-off key filtering handle lockscreen Vol-Up 3x without keeping MediaTek Audio HAL at
    // 28% CPU / AudioMix wakelock (which blocked deep sleep, heated SoC, and caused touch throttling).
    private val useSilentAudioKeepAlive = false
    @Volatile private var isScreenOffVolumeArmed = false

    private fun startScreenOffAudioKeepAlive() {
        if (!useSilentAudioKeepAlive || (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording())) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == true) return
        if (silentScreenOffTrack != null) return
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
        if (am != null && isExternalMusicPlaying(am) && !isSecretCameraCurrentlyRecording()) return
        try {
            if (am != null && !isExternalMusicPlaying(am)) {
                val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (screenOffSavedMusicVol < 0) {
                    screenOffSavedMusicVol = curVol
                }
                if (maxVol > 4 && curVol >= maxVol - 2) {
                    lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol - 4).coerceAtLeast(1), 0)
                }
            }
            val sampleRate = 48000
            val numFrames = sampleRate / 2 // 0.5s native-rate zeroed stereo PCM16 static buffer -> deep_buffer, zero resampler
            val byteCount = numFrames * 4
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(ScreenOffAudioPolicy.SILENT_TRACK_USAGE)
                        .setContentType(ScreenOffAudioPolicy.SILENT_TRACK_CONTENT_TYPE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(byteCount)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
                .build()

            val silence = ByteArray(byteCount)
            track.write(silence, 0, silence.size)
            track.setLoopPoints(0, numFrames, -1)
            track.setVolume(0f)
            track.play()
            silentScreenOffTrack = track
            Log.w(TAG, "Screen-off silent DEEP_BUFFER 48kHz AudioTrack started (playState=${track.playState})")
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting screen-off AudioTrack keep-alive", e)
            stopScreenOffAudioKeepAlive()
        }
    }

    private fun stopScreenOffAudioKeepAlive() {
        val track = silentScreenOffTrack
        silentScreenOffTrack = null
        if (track != null) {
            try { track.pause() } catch (_: Exception) {}
            try { track.stop() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
            Log.w(TAG, "Screen-off silent AudioTrack stopped")
        }
        val savedVol = screenOffSavedMusicVol
        if (savedVol >= 0) {
            screenOffSavedMusicVol = -1
            try {
                val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
                if (am != null && !isExternalMusicPlaying(am)) {
                    lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVol, 0)
                }
            } catch (_: Exception) {}
        }
    }

    private fun registerScreenOffPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioPlaybackCallback != null) return
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager) ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                val list = configs ?: emptyList()
                val samples = samplePlaybackConfigs(list)
                val silentActive = isSilentAudioKeepAlivePlaying()
                val externalPlaying = ScreenOffAudioPolicy.hasExternalMediaSample(
                    activeSamples = samples,
                    expectedOwnCount = if (silentActive) 1 else 0
                )
                if ((silentActive || mediaSession != null) && externalPlaying && !isSecretCameraCurrentlyRecording()) {
                    if (!musicWasActiveAtScreenOff) {
                        silentVolumeInterceptorDetected = true
                        Log.w(TAG, "Screen-off audio track started after LCD off -> yielding MediaSession while keeping passive rapid-3x Vol-Up watch")
                    } else {
                        Log.w(TAG, "External media playback started while screen off -> yielding audio & MediaSession")
                    }
                    handler.removeCallbacks(rearmScreenOffRunnable)
                    stopMediaSessionVolumeControl()
                    stopScreenOffAudioKeepAlive()
                    volUpTripleCount = 0
                    firstVolUpTapTime = 0L
                    secretTapSequenceStartTime = 0L
                } else if (!silentActive &&
                    mediaSession == null &&
                    (!externalPlaying || isSecretCameraCurrentlyRecording()) &&
                    !isInstaPayPaused
                ) {
                    val pm = getSystemService(POWER_SERVICE) as? PowerManager
                    if (pm?.isInteractive == false) {
                        handler.removeCallbacks(rearmScreenOffRunnable)
                        handler.postDelayed(rearmScreenOffRunnable, 250L)
                    }
                }
            }
        }
        try {
            am.registerAudioPlaybackCallback(cb, handler)
            audioPlaybackCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Could not register AudioPlaybackCallback: ${e.message}")
        }
    }

    private fun unregisterScreenOffPlaybackCallback() {
        val cb = audioPlaybackCallback ?: return
        audioPlaybackCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                audioManager?.unregisterAudioPlaybackCallback(cb)
            } catch (_: Exception) {}
        }
    }

    private fun enableScreenOffVolumeCapture() {
        if (isInstaPayPaused) return
        ThreeFingerPreferences.ensureLoaded(this)
        if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) return
        val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
        if (pm?.isInteractive == true) return
        if (isScreenOffVolumeArmed && (mediaSession != null || silentVolumeInterceptorDetected)) return
        isScreenOffVolumeArmed = true
        acquireScreenOffWakeLock(1_500L)
        try {
            registerVolumeObserver()
            registerScreenOffPlaybackCallback()
            startScreenOffAudioKeepAlive()
            startMediaSessionVolumeControl()
        } finally {
            handler.postDelayed({
                if (volUpTripleCount == 0) {
                    releaseScreenOffWakeLock()
                }
            }, 350L)
        }
    }

    private fun disableScreenOffVolumeCapture() {
        handler.removeCallbacks(rearmScreenOffRunnable)
        val hadActive = isScreenOffVolumeArmed ||
            mediaSession != null ||
            silentScreenOffTrack != null ||
            audioPlaybackCallback != null ||
            volumeChangedReceiver != null
        isScreenOffVolumeArmed = false
        if (!hadActive) return
        stopMediaSessionVolumeControl()
        stopScreenOffAudioKeepAlive()
        unregisterScreenOffPlaybackCallback()
        unregisterVolumeObserver()
    }

    // Grace period: if screen wakes up mid-sequence, keep counting taps briefly
    @Volatile private var secretTapSequenceStartTime = 0L
    private val SECRET_TAP_GRACE_MS = 1200L

    private fun isExternalAutoRouteDevice(type: Int): Boolean {
        return type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
                ))
    }

    // Track external Bluetooth / Headset routing changes (ignoring internal speaker wakeups!)
    @Volatile private var lastAudioRoutingChangeTime = 0L
    private val audioDeviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) {
            val hasExternal = addedDevices?.any { isExternalAutoRouteDevice(it.type) } == true
            if (!hasExternal) return
            lastAudioRoutingChangeTime = SystemClock.elapsedRealtime()
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            handler.removeCallbacks(resetSecretTapRunnable)
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
            if (am != null) {
                lastObservedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
            Log.w(TAG, "External audio device connected -> Reset tap sequence & updated baseline volume")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) {
            val hasExternal = removedDevices?.any { isExternalAutoRouteDevice(it.type) } == true
            if (!hasExternal) return
            lastAudioRoutingChangeTime = SystemClock.elapsedRealtime()
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            handler.removeCallbacks(resetSecretTapRunnable)
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
            if (am != null) {
                lastObservedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            }
            Log.w(TAG, "External audio device disconnected -> Reset tap sequence & updated baseline volume")
        }
    }

    // ── MediaSession + VolumeProvider: ONLY active when screen is OFF ──
    // Deactivated immediately when screen is ON so it NEVER conflicts with smartwatches (Mi Fitness),
    // Bluetooth headsets, or Android system media controls.
    private var mediaSession: android.media.session.MediaSession? = null
    private var lastObservedVolume = -1
    @Volatile private var lastMaxVolBroadcastUptime = 0L
    private var volumeChangedReceiver: BroadcastReceiver? = null

    private fun registerVolumeObserver() {
        if (volumeChangedReceiver != null) return

        volumeChangedReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context?, intent: Intent?) {
                if (intent?.action != "android.media.VOLUME_CHANGED_ACTION") return
                val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (streamType != AudioManager.STREAM_MUSIC) return
                val newVol = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                val prevVol = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)

                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                val nowElapsed = SystemClock.elapsedRealtime()
                val inGrace = secretTapSequenceStartTime > 0L &&
                    nowElapsed - secretTapSequenceStartTime < SECRET_TAP_GRACE_MS
                val isScreenDark = !(pm?.isInteractive ?: true)
                val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)

                Log.d(TAG, "VOLUME_CHANGED_ACTION: stream=$streamType new=$newVol prev=$prevVol screenDark=$isScreenDark grace=$inGrace isRecording=${isSecretCameraCurrentlyRecording()}")

                if ((isScreenDark || inGrace) && (nowElapsed - lastAudioRoutingChangeTime >= 600L)) {
                    if (nowElapsed - lastProgrammaticVolumeSetTime < 80L && newVol <= prevVol) {
                        return
                    }
                    // Detect silent screen-off volume interceptor snap-back (e.g. +1 followed by -1 within 350ms,
                    // which real Spotify/YouTube playback NEVER does!). Retroactively promote Tap #1 so the
                    // very first rapid 3x Vol-Up burst succeeds immediately.
                    if (newVol < prevVol &&
                        lastRawScreenOffVolUpTime > 0L &&
                        (nowElapsed - lastRawScreenOffVolUpTime) in 20L..350L &&
                        newVol == lastRawScreenOffVolUpPrev
                    ) {
                        val wasDetected = silentVolumeInterceptorDetected
                        silentVolumeInterceptorDetected = true
                        val firstTapTs = lastRawScreenOffVolUpTime
                        lastRawScreenOffVolUpTime = 0L
                        lastObservedVolume = newVol
                        if (!wasDetected &&
                            volUpTripleCount == 0 &&
                            ThreeFingerPreferences.secretCameraEnabled &&
                            am?.mode == AudioManager.MODE_NORMAL
                        ) {
                            Log.w(TAG, "Detected silent screen-off volume interceptor snap-back ($prevVol->$newVol) -> promoting Tap #1")
                            handler.postAtFrontOfQueue {
                                handleSecretVolumeUpSteps(
                                    steps = 1,
                                    fromScreenOffStream = true,
                                    tapTimestampElapsed = firstTapTs
                                )
                            }
                        }
                        return
                    }
                    val externalAudioActive = am != null && isExternalMusicPlaying(am)
                    val blockedByRealMusic = isRealExternalMusicBlockingSecretCamera(
                        am = am,
                        isLockscreenInteractive = false
                    ) && !isSecretCameraCurrentlyRecording()
                    val delta = newVol - prevVol
                    val maxVol = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: -1
                    if (delta >= 1) {
                        lastRawScreenOffVolUpTime = nowElapsed
                        lastRawScreenOffVolUpPrev = prevVol
                        lastRawScreenOffVolUpNew = newVol
                        lastObservedVolume = newVol
                        if (blockedByRealMusic) {
                            return
                        }
                        // Keep headroom below maxVol ONLY when no companion audio session is managing volume
                        if (am != null && maxVol > 4 && newVol >= maxVol - 1 && !externalAudioActive) {
                            lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                            val resetTarget = if (screenOffSavedMusicVol in 1..(maxVol - 3)) {
                                screenOffSavedMusicVol
                            } else {
                                (maxVol - 4).coerceAtLeast(1)
                            }
                            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, resetTarget, 0) } catch (_: Exception) {}
                        }
                        handler.postAtFrontOfQueue {
                            handleSecretVolumeUpSteps(1, fromScreenOffStream = true)
                        }
                    } else if (maxVol > 0 && newVol == maxVol && prevVol == maxVol &&
                        nowElapsed - lastMaxVolBroadcastUptime > 80L
                    ) {
                        lastMaxVolBroadcastUptime = nowElapsed
                        if (blockedByRealMusic) {
                            return
                        }
                        if (am != null && maxVol > 4 && !externalAudioActive) {
                            lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol - 4).coerceAtLeast(1), 0) } catch (_: Exception) {}
                        }
                        handler.postAtFrontOfQueue {
                            handleSecretVolumeUpSteps(1, fromScreenOffStream = true)
                        }
                    }
                }
            }
        }
        try {
            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volumeChangedReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(volumeChangedReceiver, filter)
            }
            Log.w(TAG, "VOLUME_CHANGED_ACTION receiver registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register VOLUME_CHANGED_ACTION receiver", e)
        }
    }
    private fun unregisterVolumeObserver() {
        volumeChangedReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        volumeChangedReceiver = null
    }

    // Ã¢â€â‚¬Ã¢â€â‚¬ External Screenshot Observer (detects native Infinix 3-finger swipe) Ã¢â€â‚¬Ã¢â€â‚¬
    private fun registerScreenshotObserver() = Unit
    private fun unregisterScreenshotObserver() = Unit

    private var screenOffWakeLock: PowerManager.WakeLock? = null

    private fun acquireScreenOffWakeLock(timeoutMs: Long = 3000L) {
        try {
            if (screenOffWakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                screenOffWakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Fasha:ScreenOffVolumeLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            screenOffWakeLock?.acquire(timeoutMs)
            Log.w(TAG, "ScreenOff WakeLock acquired (${timeoutMs}ms)")
        } catch (e: Exception) {
            Log.e(TAG, "WakeLock acquisition failed", e)
        }
    }

    private fun releaseScreenOffWakeLock() {
        try {
            if (screenOffWakeLock?.isHeld == true) {
                screenOffWakeLock?.release()
                Log.w(TAG, "ScreenOff WakeLock released")
            }
        } catch (_: Exception) {}
    }

    // ── Screen-state tracking: passive MediaSession + VolumeObserver only when screen is dark/locked ──
    @Volatile private var lastScreenOffTime = 0L
    @Volatile private var lastScreenOnTime  = 0L
    private val screenStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: android.content.Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_DREAMING_STARTED -> {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val duplicateDreamEvent = intent.action == Intent.ACTION_DREAMING_STARTED &&
                        (isScreenOffVolumeArmed || (nowElapsed - lastScreenOffTime < 3000L))
                    if (duplicateDreamEvent) return
                    lastScreenOffTime = nowElapsed
                    prewarmSurfaceRunnable?.let { handler.removeCallbacks(it) }
                    prewarmSurfaceRunnable = null
                    prewarmCaptureRunnable?.let { handler.removeCallbacks(it) }
                    prewarmCaptureRunnable = null
                    resetVolumeKeyTracking()
                    GestureBridgeAccessibilityService.releaseNow(this@ThreeFingerAccessibilityService)
                    screenRecordRegionView?.let { try { it.visibility = View.GONE } catch (_: Exception) {} }
                    screenRecordBarView?.let { try { it.visibility = View.GONE } catch (_: Exception) {} }
                    handler.post {
                        if (isScreenRecordActive) {
                            dismissScreenRecordOverlay(stopService = true, saveRecording = true)
                        } else if (screenRecordRegionView != null || screenRecordBarView != null) {
                            dismissScreenRecordOverlay(stopService = false, saveRecording = false)
                        }
                    }
                    if (isScrollCapturing || isScrollActive) {
                        handler.post { cancelScrollCapture() }
                    }
                    acquireScreenOffWakeLock(1_500L)
                    val amAtOff = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
                    musicWasActiveAtScreenOff = amAtOff != null && isExternalMusicPlaying(amAtOff)
                    silentVolumeInterceptorDetected = false
                    lastRawScreenOffVolUpTime = 0L
                    lastRawScreenOffVolUpPrev = -1
                    lastRawScreenOffVolUpNew = -1
                    Log.w(TAG, "Screen OFF - enabling passive lockscreen volume listener (musicAtOff=$musicWasActiveAtScreenOff)")
                    recomputeInteractiveWindowsState()
                    enableScreenOffVolumeCapture()
                    try {
                        if (amAtOff != null) {
                            lastObservedVolume = amAtOff.getStreamVolume(AudioManager.STREAM_MUSIC)
                        }
                    } catch (_: Exception) {}
                }
                Intent.ACTION_SCREEN_ON -> {
                    lastScreenOnTime = SystemClock.elapsedRealtime()
                    if (!isInstaPayPaused && !isTranMonitorAlive()) {
                        try {
                            if (!pilferExecutor.isShutdown) {
                                pilferExecutor.execute { registerTranThreeFingerMonitor() }
                            }
                        } catch (_: Exception) {}
                    }
                    val pmImmediate = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
                    Log.w(TAG, "Screen ON (interactive=${pmImmediate?.isInteractive}, tapCount=$volUpTripleCount, isRecording=${isSecretCameraCurrentlyRecording()})")
                    recomputeInteractiveWindowsState()
                    if (pmImmediate?.isInteractive != false) {
                        disableScreenOffVolumeCapture()
                    }
                    handler.postDelayed({
                        val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
                        val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
                        val isScreenOn = pm?.isInteractive == true
                        val isLocked = km?.isKeyguardLocked == true
                        if (isScreenOn) {
                            disableScreenOffVolumeCapture()
                            if (!isLocked && !isSecretCameraCurrentlyRecording()) {
                                volUpTripleCount = 0
                                firstVolUpTapTime = 0L
                                secretTapSequenceStartTime = 0L
                                releaseScreenOffWakeLock()
                            }
                            recomputeInteractiveWindowsState()
                        }
                    }, 350L)
                }
                Intent.ACTION_USER_PRESENT -> {
                    Log.w(TAG, "Device UNLOCKED (USER_PRESENT)")
                    musicWasActiveAtScreenOff = false
                    silentVolumeInterceptorDetected = false
                    lastRawScreenOffVolUpTime = 0L
                    lastRawScreenOffVolUpPrev = -1
                    lastRawScreenOffVolUpNew = -1
                    tranRegisterFailureCount = 0
                    lastTranRegisterAttemptElapsed = 0L
                    if (!isInstaPayPaused && !isTranMonitorAlive()) {
                        try {
                            if (!pilferExecutor.isShutdown) {
                                pilferExecutor.execute { registerTranThreeFingerMonitor() }
                            }
                        } catch (_: Exception) {}
                    }
                    resetVolumeKeyTracking()
                    disableScreenOffVolumeCapture()
                    if (!isSecretCameraCurrentlyRecording()) {
                        volUpTripleCount = 0
                        firstVolUpTapTime = 0L
                        secretTapSequenceStartTime = 0L
                        handler.removeCallbacks(resetSecretTapRunnable)
                        releaseScreenOffWakeLock()
                    }
                    recomputeInteractiveWindowsState()
                    prewarmScreenshotPipeline()
                }
            }
        }
    }

    private val disableInteractiveWindowsRunnable = Runnable {
        recomputeInteractiveWindowsState(forceDisable = true)
    }

    private fun recomputeInteractiveWindowsState(forceDisable: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val hasFreshRecordRequest = userRequestedRecordTime > 0L && (now - userRequestedRecordTime) < 5000L
        if (!hasFreshRecordRequest && userRequestedRecordTime != 0L) {
            userRequestedRecordTime = 0L
        }
        val shouldKeepHot = !forceDisable &&
            !isInstaPayPaused &&
            (isMediaProjectionPending || hasFreshRecordRequest)
        if (!shouldKeepHot) {
            setInteractiveWindowsRetrievalEnabled(false)
        }
    }

    /**
     * Dynamically toggles FLAG_RETRIEVE_INTERACTIVE_WINDOWS + FLAG_REPORT_VIEW_IDS ONLY for brief
     * active confirmation windows (MediaProjection, Call Record dialog, Smart Lens capture) and
     * dynamically drops FLAG_REQUEST_FILTER_KEY_EVENTS when unlocked & unused so Android's
     * AccessibilityInputFilter stays completely uninstalled (`InputFilterEnabled = false`) for
     * 100% pure native C++ touch latency!
     */
    private fun isScreenDarkOrLocked(): Boolean {
        val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
        val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
        return pm?.isInteractive == false || km?.isKeyguardLocked == true
    }

    private fun needsKeyEventFiltering(): Boolean {
        ThreeFingerPreferences.ensureLoaded(this)
        val secretNeedsKeys = (ThreeFingerPreferences.secretCameraEnabled && isScreenDarkOrLocked()) ||
            isSecretCameraCurrentlyRecording()
        val callNeedsKeys = (ThreeFingerPreferences.volumeShortcutEnabled && (isAnySimOffhook || isDialerInCallFlag)) ||
            isCallRecordingActive
        return ThreeFingerPreferences.volumeShortcutEnabled ||
            secretNeedsKeys ||
            callNeedsKeys ||
            isScreenRecordActive ||
            isScrollCapturing ||
            scrollTouchShieldViews.isNotEmpty()
    }

    private fun setInteractiveWindowsRetrievalEnabled(enabled: Boolean, autoDisableAfterMs: Long = 0L) {
        handler.removeCallbacks(disableInteractiveWindowsRunnable)
        try {
            val info = serviceInfo ?: return
            val keyFlag = if (needsKeyEventFiltering()) AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS else 0
            val desiredFlags = if (enabled) {
                keyFlag or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            } else {
                // Zero FLAG_REPORT_VIEW_IDS and zero FLAG_RETRIEVE_INTERACTIVE_WINDOWS while idle!
                keyFlag
            }
            val desiredEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            val desiredTimeout = if (enabled) 0L else 120L
            if (info.flags != desiredFlags ||
                info.eventTypes != desiredEvents ||
                info.notificationTimeout != desiredTimeout
            ) {
                info.flags = desiredFlags
                info.eventTypes = desiredEvents
                info.notificationTimeout = desiredTimeout
                serviceInfo = info
            }
            if (enabled && autoDisableAfterMs > 0L) {
                handler.postDelayed(disableInteractiveWindowsRunnable, autoDisableAfterMs)
            }
        } catch (_: Exception) {}
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Reset InstaPay pause guard immediately before registering TranThreeFingerMonitor
        // (disableSelf() -> re-enable can reuse this service instance in the same process).
        isInstaPayPaused = false
        AccessibilityHelper.setUserManuallyDisabled(this, false)
        GestureBridgeAccessibilityService.releaseNow(this)
        ThreeFingerPreferences.reloadFromDisk(this)
        Log.w(TAG, "=== SERVICE CONNECTED === API=${Build.VERSION.SDK_INT}")

        // Always register internal control receiver first so dormant mode can still receive resume broadcasts.
        registerServiceControlReceiver()

        // Guard against any premature re-bind while InstaPay is still in the foreground (e.g. behind a USB/system dialog)
        if (AccessibilityHelper.isInstaPayRecentlyInForeground(this)) {
            Log.w(TAG, "⚡ onServiceConnected detected InstaPay still active in foreground -> pausing immediately!")
            pauseForInstaPay("connect:instapay_active")
            return
        }

        // Write live connection marker IMMEDIATELY before monitor/FGS setup so :watchdog never
        // misreads cold process bind as stalled and aborts it with an OFF->ON reset!
        AccessibilityHelper.setServiceConnectedMarker(this, true)
        ServiceKeepAliveHelper.cancelImmediateReviveChecks(this)

        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        keyguardManager = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        // Safe vertical swipe thresholds: 20dp pilfer / 28dp confirm prevents accidental touch cancellations
        // in 3-finger claw gaming, palm touches, and fast multitouch typing while staying snappy for real swipes!
        cachedMinSwipePx = 28f * resources.displayMetrics.density
        cachedEarlyPilferPx = 20f * resources.displayMetrics.density
        tranRegisterFailureCount = 0
        lastTranRegisterAttemptElapsed = 0L
        calibrateMotionEventParcelPointerCountOffset()

        // Clean ultra-low-latency accessibility setup: ZERO permanent MotionEventInjector,
        // ZERO permanent FLAG_REPORT_VIEW_IDS, ZERO permanent FLAG_RETRIEVE_INTERACTIVE_WINDOWS!
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 120L
        val keyFlag = if (needsKeyEventFiltering()) AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS else 0
        info.flags = keyFlag
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.motionEventSources = 0
        }
        serviceInfo = info
        registerTranThreeFingerMonitor()
        registerCallStateCallback()
        registerCameraAvailabilityCallback()
        Log.w(TAG, "Standalone service connected: 0-alloc touch fast-path, ZERO idle MotionEventInjector/view-ID overhead")

        // Register AudioDeviceCallback to detect Bluetooth connect/disconnect
        try {
            audioManager?.registerAudioDeviceCallback(audioDeviceCallback, handler)
        } catch (_: Exception) {}

        // Track screen ON/OFF transitions and user unlocks
        if (!screenStateReceiverRegistered) {
            try {
                val screenFilter = android.content.IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                    addAction(Intent.ACTION_DREAMING_STARTED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_EXPORTED)
                } else {
                    registerReceiver(screenStateReceiver, screenFilter)
                }
                screenStateReceiverRegistered = true
            } catch (e: Exception) {
                Log.e(TAG, "Error registering screen receiver", e)
            }
        }

        if (!displayListenerRegistered) {
            try {
                val dm = getSystemService(DISPLAY_SERVICE) as? DisplayManager
                lastKnownDisplayState = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: Display.STATE_ON
                dm?.registerDisplayListener(displayStateListener, handler)
                displayListenerRegistered = true
            } catch (_: Exception) {}
        }

        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false) {
            enableScreenOffVolumeCapture()
        } else {
            releaseScreenOffWakeLock()
            disableScreenOffVolumeCapture()
        }

        startAccessibilityKeepAliveForeground()
        ServiceKeepAliveHelper.cancelImmediateReviveChecks(this)
        ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
        prewarmScreenshotPipeline()
        Log.w(TAG, "onServiceConnected complete — Bank-Safe, Low Overhead & Screen-Off Ready.")
    }

    private var callStateListenerRegistered = false
    private val registeredTelephonyCallbacks = mutableListOf<Pair<TelephonyManager, Any>>()
    private val simCallStates = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var isAnySimOffhook = false
    @Volatile private var isDialerInCallFlag = false
    private var dialerStateObserver: ContentObserver? = null

    private fun syncInCallInteractiveWindowsState() {
        // Never hold FLAG_RETRIEVE_INTERACTIVE_WINDOWS or TYPE_WINDOW_CONTENT_CHANGED open for the
        // duration of a phone call; refresh dynamic key-filter state so Vol Up+Down call recording
        // arms automatically during active calls and drops back to 0-overhead idle when call ends.
        recomputeInteractiveWindowsState()
    }

    private fun refreshDialerInCallFlag() {
        if (isInstaPayPaused) return
        val wasInCall = isDialerInCallFlag
        isDialerInCallFlag = try {
            val cr = contentResolver
            Settings.System.getInt(cr, "tran_os_dialer_is_calling", 0) == 1 ||
                Settings.System.getInt(cr, "tran_os_dialer_is_showing_incall_ui", 0) == 1 ||
                Settings.System.getInt(cr, "xos_incall_active", 0) == 1
        } catch (_: Throwable) {
            false
        }
        if (isDialerInCallFlag != wasInCall) {
            syncInCallInteractiveWindowsState()
        }
    }

    private fun handleSimCallStateUpdate(subId: Int, state: Int) {
        if (isInstaPayPaused) return
        simCallStates[subId] = state
        val anyOffhook = simCallStates.values.any { it == TelephonyManager.CALL_STATE_OFFHOOK }
        isAnySimOffhook = anyOffhook
        Log.w(TAG, "📞 CallState update (sub=$subId -> state=$state, anyOffhook=$anyOffhook)")
        syncInCallInteractiveWindowsState()
        if (state == TelephonyManager.CALL_STATE_IDLE && !anyOffhook && isCallRecordingActive) {
            if (!CallRecorderManager.isCellularCallActive(this)) {
                Log.w(TAG, "⚡ All SIMs idle -> stopping call recording state")
                stopCallRecordingInternal()
            }
        }
    }

    fun ensureCallStateCallbackRegistered() {
        handler.post {
            if (!isInstaPayPaused) {
                registerCallStateCallback()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerCallStateCallback() {
        if (dialerStateObserver == null) {
            refreshDialerInCallFlag()
            val obs = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    refreshDialerInCallFlag()
                }
            }
            for (key in listOf("tran_os_dialer_is_calling", "tran_os_dialer_is_showing_incall_ui", "xos_incall_active")) {
                try {
                    contentResolver.registerContentObserver(Settings.System.getUriFor(key), false, obs)
                } catch (_: Throwable) {}
            }
            dialerStateObserver = obs
        }

        if (callStateListenerRegistered) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "READ_PHONE_STATE not granted; skipping TelephonyCallback registration")
            return
        }
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            val subIds = mutableListOf<Int>()
            try {
                val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? android.telephony.SubscriptionManager
                @Suppress("DEPRECATION")
                sm?.activeSubscriptionInfoList?.forEach { info ->
                    subIds.add(info.subscriptionId)
                }
            } catch (_: Throwable) {}

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && subIds.isNotEmpty()) {
                for (subId in subIds) {
                    val subTm = tm.createForSubscriptionId(subId)
                    @Suppress("DEPRECATION")
                    if (subTm.callState == TelephonyManager.CALL_STATE_OFFHOOK) {
                        simCallStates[subId] = TelephonyManager.CALL_STATE_OFFHOOK
                        isAnySimOffhook = true
                    } else {
                        simCallStates[subId] = TelephonyManager.CALL_STATE_IDLE
                    }
                    val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) {
                            handleSimCallStateUpdate(subId, state)
                        }
                    }
                    subTm.registerTelephonyCallback(mainExecutor, cb)
                    registeredTelephonyCallbacks.add(subTm to cb)
                }
                callStateListenerRegistered = true
                Log.w(TAG, "⚡ Real-time Dual-SIM TelephonyCallback registered for subs=$subIds")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                if (tm.callState == TelephonyManager.CALL_STATE_OFFHOOK) {
                    simCallStates[-1] = TelephonyManager.CALL_STATE_OFFHOOK
                    isAnySimOffhook = true
                }
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleSimCallStateUpdate(-1, state)
                    }
                }
                tm.registerTelephonyCallback(mainExecutor, cb)
                registeredTelephonyCallbacks.add(tm to cb)
                callStateListenerRegistered = true
                Log.w(TAG, "⚡ Real-time TelephonyCallback registered (default sub)")
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleSimCallStateUpdate(-1, state)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                registeredTelephonyCallbacks.add(tm to listener)
                callStateListenerRegistered = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed registering call state callback", e)
        }
    }

    private fun unregisterCallStateCallback() {
        for ((tm, cb) in registeredTelephonyCallbacks) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                    tm.unregisterTelephonyCallback(cb)
                } else if (cb is PhoneStateListener) {
                    @Suppress("DEPRECATION")
                    tm.listen(cb, PhoneStateListener.LISTEN_NONE)
                }
            } catch (_: Exception) {}
        }
        registeredTelephonyCallbacks.clear()
        callStateListenerRegistered = false
        simCallStates.clear()
        isAnySimOffhook = false
    }

    private fun unregisterDialerStateObserver() {
        dialerStateObserver?.let { obs ->
            try { contentResolver.unregisterContentObserver(obs) } catch (_: Exception) {}
            dialerStateObserver = null
        }
        isDialerInCallFlag = false
    }

    /** Allow user to pause/disable the service instantly before opening sensitive banking apps like InstaPay */
    
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        repositionScreenRecordBarOnOrientationChange()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (!AccessibilityHelper.isResetPending()) {
            stopAccessibilityKeepAliveForeground()
        }
        unregisterCallStateCallback()
        unregisterDialerStateObserver()
        unregisterCameraAvailabilityCallback()
        unregisterTranThreeFingerMonitor()
        GestureBridgeAccessibilityService.releaseNow(this)
        unregisterScreenshotObserver()
        unregisterServiceControlReceiver()
        ScreenRecordPermissionActivity.onPermissionResult = null
        userRequestedRecordTime = 0L
        isMediaProjectionPending = false
        try { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
        dismissScreenRecordOverlay(stopService = isScreenRecordActive, saveRecording = false)
        resetVolumeKeyTracking()
        cleanupAllOverlays()
        try { smartLensController?.destroy() } catch (_: Exception) {}
        smartLensController = null
        releasePrewarmGraphicsResources()
        releaseScreenOffWakeLock()
        disableScreenOffVolumeCapture()
        if (screenStateReceiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
            screenStateReceiverRegistered = false
        }
        if (displayListenerRegistered) {
            try {
                (getSystemService(DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(displayStateListener)
            } catch (_: Exception) {}
            displayListenerRegistered = false
        }
        handler.removeCallbacksAndMessages(null)
        if (isSecretCameraCurrentlyRecording()) {
            try {
                startService(Intent(this, SecretCameraService::class.java).apply {
                    action = SecretCameraService.ACTION_STOP
                })
            } catch (_: Exception) {
                try { stopService(Intent(this, SecretCameraService::class.java)) } catch (_: Exception) {}
            }
        }
        val appCtx = applicationContext
        AccessibilityHelper.setServiceConnectedMarker(appCtx, false)
        instance = null
        if (!isInstaPayPaused &&
            !AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
            !AccessibilityHelper.isWatchdogActive(appCtx)
        ) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastUnexpectedUnbindHealElapsedMs >= 30_000L) {
                lastUnexpectedUnbindHealElapsedMs = nowElapsed
                ServiceKeepAliveHelper.scheduleImmediateReviveCheck(appCtx, delayMs = 2500L)
            }
        }
        return super.onUnbind(intent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            try { smartLensController?.releaseIdleEngines() } catch (_: Throwable) {}
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            if (floatingPreviewView == null) {
                prewarmedPreviewView = null
                pendingPreviewShot = null
            }
        }
    }

    /**
     * Elevates the main process (`:main`) to `oom_adj=200` (`prcp / FGS`) via our dedicated silent
     * [ThreeFingerKeepAliveService] (`IMPORTANCE_MIN`, `VISIBILITY_SECRET`, transparent icon) so
     * Infinix XOS `Usf_Hiber` never freezes the UID and `reclaim_process_avail` never kills it.
     * The AccessibilityService itself never calls startForeground() directly so lifecycles stay decoupled.
     */
    private fun startAccessibilityKeepAliveForeground() {
        if (isInstaPayPaused ||
            AccessibilityHelper.isUserManuallyDisabled(this) ||
            AccessibilityHelper.isWatchdogActive(this)
        ) {
            stopAccessibilityKeepAliveForeground()
            return
        }
        ThreeFingerKeepAliveService.start(this)
    }

    private fun stopAccessibilityKeepAliveForeground() {
        ThreeFingerKeepAliveService.stop(this)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun cleanupAllOverlays() {
        scrollSessionToken++
        try { smartLensController?.dismiss() } catch (_: Exception) {}
        try { dismissActiveCaptureEffect() } catch (_: Exception) {}
        try { dismissFloatingPreview(animated = false, saveIfPending = false) } catch (_: Exception) {}
        try { dismissCopiedPopup(animated = false) } catch (_: Exception) {}
        removeScrollTouchBlockers()
        GestureBridgeAccessibilityService.releaseNow(this)
        captureBottomBarView?.let { v ->
            try { windowManager?.removeViewImmediate(v) } catch (_: Exception) {}
            captureBottomBarView = null
        }
        isScrollCapturing = false
        isScrollActive = false
        isFrameCaptureInFlight = false
        synchronized(scrollBitmapLock) {
            for (bmp in scrollBitmaps) {
                if (!bmp.isRecycled) {
                    try { bmp.recycle() } catch (_: Exception) {}
                }
            }
            scrollBitmaps.clear()
        }
    }
    // â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•
    // KEY EVENTS: Volume Down 3x (zero volume change) & Combos & Continuous Hold
    // â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•
    // Buffering volume chord detector: suppresses OS volume UI when pressing Vol-Up + Vol-Down
    // together while preserving single-key tap & continuous hold volume steps cleanly.
    private val volumeChordDetector by lazy(LazyThreadSafetyMode.NONE) {
        VolumeChordDetector(
            comboWaitMs = 170L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = { delayMs, task -> handler.postDelayed(task, delayMs) },
            cancelTask = { task -> handler.removeCallbacks(task) },
            onSingleVolumeStep = { keyCode -> performSingleVolumeStep(keyCode) },
            onComboTriggered = { _ -> handleVolumeComboAction() }
        )
    }

    private fun performSingleVolumeStep(keyCode: Int) {
        try {
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it } ?: return
            val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                AudioManager.ADJUST_RAISE
            } else {
                AudioManager.ADJUST_LOWER
            }
            lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
            am.adjustSuggestedStreamVolume(
                direction,
                AudioManager.USE_DEFAULT_STREAM_TYPE,
                AudioManager.FLAG_SHOW_UI
            )
        } catch (_: Exception) {}
    }

    private var cameraAvailabilityRegistered = false
    private val knownCameraIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val activeInUseCameraIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val torchOnCameraIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            knownCameraIds.add(cameraId)
            activeInUseCameraIds.remove(cameraId)
        }

        override fun onCameraUnavailable(cameraId: String) {
            if (knownCameraIds.contains(cameraId)) {
                activeInUseCameraIds.add(cameraId)
            }
        }
    }

    private val cameraTorchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (enabled) {
                torchOnCameraIds.add(cameraId)
            } else {
                torchOnCameraIds.remove(cameraId)
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            torchOnCameraIds.remove(cameraId)
        }
    }

    private fun registerCameraAvailabilityCallback() {
        if (cameraAvailabilityRegistered) return
        try {
            val cm = getSystemService(CAMERA_SERVICE) as? CameraManager ?: return
            knownCameraIds.clear()
            activeInUseCameraIds.clear()
            torchOnCameraIds.clear()
            try {
                cm.cameraIdList.forEach { knownCameraIds.add(it) }
            } catch (_: Exception) {}
            cm.registerAvailabilityCallback(cameraAvailabilityCallback, handler)
            try { cm.registerTorchCallback(cameraTorchCallback, handler) } catch (_: Exception) {}
            cameraAvailabilityRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "registerCameraAvailabilityCallback failed: ${e.message}")
        }
    }

    private fun unregisterCameraAvailabilityCallback() {
        if (!cameraAvailabilityRegistered) return
        try {
            val cm = getSystemService(CAMERA_SERVICE) as? CameraManager
            cm?.unregisterAvailabilityCallback(cameraAvailabilityCallback)
            try { cm?.unregisterTorchCallback(cameraTorchCallback) } catch (_: Exception) {}
        } catch (_: Exception) {}
        cameraAvailabilityRegistered = false
        activeInUseCameraIds.clear()
        torchOnCameraIds.clear()
    }

    private fun isCameraAppPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val l = pkg.lowercase()
        return l == "com.transsion.camera" ||
            l.contains(".camera") ||
            l.endsWith("camera") ||
            l.contains("opencamera") ||
            l.contains("gcam") ||
            l.contains("camscanner") ||
            l == "com.snapchat.android"
    }

    private fun isAlarmClockPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val l = pkg.lowercase()
        return l.contains("deskclock") ||
            l.contains("alarmclock") ||
            l == "com.transsion.deskclock" ||
            l == "com.google.android.deskclock"
    }

    private fun shouldPassThroughVolumeForCamera(): Boolean {
        if (isScreenRecordActive || isCallRecordingActive || isAnySimOffhook || isDialerInCallFlag) return false
        // Exclude cameras that are merely unavailable because the phone Flashlight/Torch is ON!
        val cameraHardwareInUseByOtherApp = activeInUseCameraIds.any { it !in torchOnCameraIds } &&
            !isSecretCameraCurrentlyRecording()
        return cameraHardwareInUseByOtherApp || isCameraAppPackage(currentTopPackage)
    }

    private fun resetVolumeKeyTracking() {
        volumeChordDetector.reset()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (isInstaPayPaused) return false
        val keyCode = event.keyCode
        val action = event.action

        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }

        // 1. While capturing continuous scroll screenshot (or finalizing clean bottom frame), swallow Volume keys
        //    so the OS volume HUD NEVER pops over the screen and gets photographed into the image!
        if (isScrollCapturing || scrollTouchShieldViews.isNotEmpty()) {
            return true
        }

        val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
        val isInteractive = pm?.isInteractive == true
        val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
        val isLocked = km?.isKeyguardLocked == true || !isInteractive
        val passThroughForCamera = isInteractive && shouldPassThroughVolumeForCamera()
        // On Lockscreen, Face Unlock holds the front camera (device 1) for ~5s — never let that
        // block Quick Lockscreen Camera (back camera), only yield if an actual Camera app is foreground!
        val passThroughForSecretCamera = isInteractive && isCameraAppPackage(currentTopPackage)

        // 2. Secret Camera: count 3x fast Vol-Up when screen is dark/locked (or to stop active recording).
        // When stopping an active Secret Camera even while unlocked, swallow Vol-Up so the system volume bar NEVER pops up!
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
            val isLockscreenInteractive = isInteractive && (km?.isKeyguardLocked == true)
            val isBlockedByMusic = isRealExternalMusicBlockingSecretCamera(am, isLockscreenInteractive)
            val secretActive = isSecretCameraCurrentlyRecording()
            val secretAllowed = ThreeFingerPreferences.secretCameraEnabled
            if ((secretAllowed && isLocked && !isBlockedByMusic && !passThroughForSecretCamera) || secretActive) {
                if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    handleSecretVolumeUpPress()
                }
                // Swallow Vol-Up on dark screen, while active, or from Tap #2 onward on lockscreen
                if (secretActive || !isInteractive || volUpTripleCount >= 2 || (nowElapsedRecentlyTriggeredSecret())) {
                    return true
                }
            }
        }

        if (!ThreeFingerPreferences.volumeShortcutEnabled && !isScreenRecordActive && !isCallRecordingActive) {
            return false
        }

        // 3. Pass Volume Up / Down straight through natively when a Camera app or in-app camera viewfinder
        //    is active, during incoming call ringtone or alarm clock screen, or when screen is off!
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
        val passThroughForAlarm = isInteractive && isAlarmClockPackage(currentTopPackage) &&
            !isScreenRecordActive && !isCallRecordingActive
        if (!volumeChordDetector.hasActiveOrPendingState() &&
            (!isInteractive || am?.mode == AudioManager.MODE_RINGTONE || passThroughForCamera || passThroughForAlarm)
        ) {
            return false
        }

        return volumeChordDetector.onVolumeKeyEvent(
            keyCode = keyCode,
            action = action,
            repeatCount = event.repeatCount,
            nowMs = SystemClock.uptimeMillis()
        )
    }

    @Volatile private var lastScreenRecordStopRequestTime = 0L

    private fun isScreenRecorderServiceRunning(): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            @Suppress("DEPRECATION")
            am.getRunningServices(50).any {
                it.service.className == ScreenRecorderService::class.java.name
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isScreenRecordCurrentlyActive(): Boolean {
        if (!isScreenRecordActive) return false
        if (!isScreenRecorderServiceRunning()) {
            Log.w(TAG, "ScreenRecorderService (:recorder) is no longer running -> resetting stale isScreenRecordActive")
            isScreenRecordActive = false
            return false
        }
        return true
    }

    private fun stopActiveScreenRecording() {
        lastScreenRecordStopRequestTime = SystemClock.uptimeMillis()
        vibrateSnap()
        dismissScreenRecordOverlay(stopService = true, saveRecording = true)
    }

    private fun handleVolumeComboAction() {
        val now = SystemClock.uptimeMillis()
        if (now - lastShotTime < COOLDOWN_MS) return
        lastShotTime = now

        if (now - lastScreenRecordStopRequestTime < 1500L) {
            return
        }
        if (isScreenRecordCurrentlyActive()) {
            Log.w(TAG, "Volume Combo (Up + Down) pressed while recording -> Stopping Screen Record")
            stopActiveScreenRecording()
            return
        }

        val inCall = isDeviceInCall()
        Log.w(TAG, "🎯 Volume Combo (Up + Down) pressed! inCall=$inCall")
        if (inCall) {
            handleCallRecordAction()
        } else {
            doScreenshot("Vol Up + Down")
        }
    }

    private var lastCameraToggleTime = 0L
    private var lastCameraStartRequestTime = 0L

    private fun nowElapsedRecentlyTriggeredSecret(): Boolean =
        SystemClock.elapsedRealtime() - lastCameraToggleTime < 600L

    private fun handleSecretVolumeUpPress() {
        handleSecretVolumeUpSteps(1, fromScreenOffStream = false)
    }

    private fun handleSecretVolumeUpSteps(
        steps: Int = 1,
        fromScreenOffStream: Boolean = false,
        tapTimestampElapsed: Long? = null
    ) {
        val isRecordingNow = isSecretCameraCurrentlyRecording()
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        val isInteractiveNow = pm?.isInteractive == true
        val isScreenOffOrLocked = !isInteractiveNow || (km?.isKeyguardLocked == true)

        // NEVER allow starting secret camera if phone is ON and UNLOCKED!
        if (!isScreenOffOrLocked && !isRecordingNow) {
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            handler.removeCallbacks(resetSecretTapRunnable)
            releaseScreenOffWakeLock()
            return
        }

        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
        val isLockscreenInteractive = isInteractiveNow && (km?.isKeyguardLocked == true)
        val externalAudioActive = am != null && isExternalMusicPlaying(am)
        val isBlockedByRealMusic = isRealExternalMusicBlockingSecretCamera(am, isLockscreenInteractive)

        // If real media/music is active and secret camera is NOT currently recording,
        // NEVER count taps or open secret camera! Vol-Up functions purely as volume button.
        if (isBlockedByRealMusic && !isRecordingNow) {
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            handler.removeCallbacks(resetSecretTapRunnable)
            releaseScreenOffWakeLock()
            Log.d(TAG, "Real media/music is active -> Secret camera opening disabled. Vol-Up behaves normally.")
            return
        }

        val nowElapsed = tapTimestampElapsed ?: SystemClock.elapsedRealtime()
        // Suppress delayed async MediaSession / VOLUME_CHANGED_ACTION echoes (20-180ms Doze wake lag)
        // when hardware onKeyEvent ALREADY counted the physical press, without dropping genuine rapid taps!
        if (!fromScreenOffStream) {
            if (nowElapsed - lastHandledSecretTapTime < 65L) return
            lastHardwareSecretKeyTime = nowElapsed
        } else {
            if (tapTimestampElapsed == null &&
                (nowElapsed - lastHardwareSecretKeyTime < 185L || nowElapsed - lastHandledSecretTapTime < 65L)
            ) {
                return
            }
        }
        lastHandledSecretTapTime = nowElapsed

        handler.removeCallbacks(resetSecretTapRunnable)

        // When sharing Vol-Up on a dark screen with a silent companion volume listener (e.g. Tasbeeh),
        // require a fast intentional triple-click burst so steady single-tap counting never falsely triggers!
        val tightBurstRequired = !isRecordingNow && !isInteractiveNow && externalAudioActive && silentVolumeInterceptorDetected
        val maxIntervalMs = if (tightBurstRequired) VOL_UP_INTERCEPTOR_MAX_INTERVAL_MS else VOL_UP_MAX_INTERVAL_MS
        val maxTotalWindowMs = if (tightBurstRequired) VOL_UP_INTERCEPTOR_TOTAL_WINDOW_MS else VOL_UP_TOTAL_WINDOW_MS

        // Consecutive timing: each press within maxIntervalMs
        // and the entire 3-press sequence within maxTotalWindowMs
        if (volUpTripleCount > 0 &&
            (nowElapsed - lastVolUpTapTime > maxIntervalMs ||
             nowElapsed - firstVolUpTapTime > maxTotalWindowMs)) {
            Log.d(TAG, "Vol-Up interval exceeded (${nowElapsed - lastVolUpTapTime}ms > ${maxIntervalMs}ms) -> restarting count")
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
        }

        if (volUpTripleCount == 0) {
            firstVolUpTapTime = nowElapsed
            secretTapSequenceStartTime = nowElapsed
        }
        volUpTripleCount += steps.coerceIn(1, 3)
        lastVolUpTapTime = nowElapsed

        Log.w(TAG, "Vol-Up fast tap #$volUpTripleCount (steps=+$steps screenOff=$fromScreenOffStream tight=$tightBurstRequired isRecording=$isRecordingNow)")

        if (volUpTripleCount >= 3) {
            Log.w(TAG, "Vol-Up fast tap #3 reached — TOGGLING SECRET CAMERA!")
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            volumeChordDetector.cancelPendingWithoutClearingConsumed()
            toggleSecretCameraRecording()
            // Restore saved screen-off volume silently if screen is still dark and no other audio track is active
            if (screenOffSavedMusicVol >= 0 && am != null && !externalAudioActive) {
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val targetVol = if (maxVol > 4 && screenOffSavedMusicVol >= maxVol - 1) maxVol - 3 else screenOffSavedMusicVol
                lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                try { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol.coerceAtLeast(1), 0) } catch (_: Exception) {}
            }
            if (isRecordingNow) {
                releaseScreenOffWakeLock()
            } else {
                acquireScreenOffWakeLock(4000L)
            }
        } else {
            acquireScreenOffWakeLock(3000L)
            // Auto-reset if the next press doesn't arrive within interval
            handler.postDelayed(resetSecretTapRunnable, maxIntervalMs)
        }
    }

    // ── MediaSession + VolumeProvider: ONLY active when screen is completely OFF ──
    // Routes hardware Volume Up presses directly to handleSecretVolumeUpSteps while screen is dark.
    // Immediately stopped when screen turns ON so the volume slider is 100% native when screen is on.
    private fun startMediaSessionVolumeControl() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == true) return
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
        if (am != null && isExternalMusicPlaying(am) && !isSecretCameraCurrentlyRecording()) return
        mediaSession?.let { existing ->
            try {
                val freshState = android.media.session.PlaybackState.Builder()
                    .setActions(
                        android.media.session.PlaybackState.ACTION_PLAY or
                            android.media.session.PlaybackState.ACTION_PAUSE or
                            android.media.session.PlaybackState.ACTION_PLAY_PAUSE
                    )
                    .setState(
                        android.media.session.PlaybackState.STATE_PLAYING,
                        0L,
                        1.0f,
                        SystemClock.elapsedRealtime()
                    )
                    .build()
                existing.setPlaybackState(freshState)
                existing.isActive = true
            } catch (_: Exception) {}
            return
        }
        try {
            val session = android.media.session.MediaSession(this, "FashaScreenOffSession").apply {
                @Suppress("DEPRECATION")
                setFlags(
                    android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                )
                setCallback(object : android.media.session.MediaSession.Callback() {
                    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                        val ke = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        }
                        if (ke?.action == KeyEvent.ACTION_DOWN && ke.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                            handler.postAtFrontOfQueue {
                                handleSecretVolumeUpSteps(1, fromScreenOffStream = true)
                            }
                            return true
                        }
                        return super.onMediaButtonEvent(mediaButtonIntent)
                    }
                }, handler)
                val state = android.media.session.PlaybackState.Builder()
                    .setActions(
                        android.media.session.PlaybackState.ACTION_PLAY or
                            android.media.session.PlaybackState.ACTION_PAUSE or
                            android.media.session.PlaybackState.ACTION_PLAY_PAUSE
                    )
                    .setState(
                        android.media.session.PlaybackState.STATE_PLAYING,
                        0L,
                        1.0f,
                        SystemClock.elapsedRealtime()
                    )
                    .build()
                setPlaybackState(state)
                setPlaybackToRemote(object : android.media.VolumeProvider(
                    android.media.VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50
                ) {
                    override fun onAdjustVolume(direction: Int) {
                        Log.w(TAG, "MediaSession VolumeProvider.onAdjustVolume: direction=$direction")
                        setCurrentVolume(50)
                        if (direction > 0) { // Volume UP
                            handler.postAtFrontOfQueue {
                                handleSecretVolumeUpSteps(1, fromScreenOffStream = true)
                            }
                        } else if (direction < 0) { // Volume DOWN -> preserve native volume step
                            try {
                                val mgr = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
                                mgr?.adjustSuggestedStreamVolume(
                                    AudioManager.ADJUST_LOWER,
                                    AudioManager.USE_DEFAULT_STREAM_TYPE,
                                    0
                                )
                            } catch (_: Exception) {}
                        }
                    }
                })
                isActive = true
            }
            mediaSession = session
            Log.w(TAG, "MediaSession VolumeProvider (STATE_PLAYING) started for screen-off detection")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaSession", e)
        }
    }

    private fun stopMediaSessionVolumeControl() {
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Exception) {}
        mediaSession = null
    }


    private fun hasEnoughStorageForSecretCamera(): Boolean {
        return try {
            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            dir.mkdirs()
            android.os.StatFs(dir.absolutePath).availableBytes >= 50L * 1024L * 1024L
        } catch (_: Exception) {
            true
        }
    }

    private fun toggleSecretCameraRecording() {
        val now = SystemClock.elapsedRealtime()
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        val isScreenOffOrLocked = !(pm?.isInteractive ?: true) || (km?.isKeyguardLocked == true)

        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
        val willRecord = !isSecretCameraCurrentlyRecording()
        // Prevent open/close bounce from accidental 4th/5th extra Vol-Up clicks right after Tap #3!
        if (!willRecord && (now - lastCameraStartRequestTime < 1800L)) {
            Log.w(TAG, "Ignoring extra Vol-Up taps during camera startup grace (${now - lastCameraStartRequestTime}ms)")
            return
        }
        if (willRecord && (now - lastCameraToggleTime < 1000L)) {
            Log.w(TAG, "Camera restart cooldown active (${now - lastCameraToggleTime}ms) — ignoring duplicate signal")
            return
        }
        if (willRecord && !isScreenOffOrLocked) {
            Log.w(TAG, "Blocked starting secret recording: device is ON and UNLOCKED!")
            return
        }
        val isLockscreenInteractive = (pm?.isInteractive == true) && (km?.isKeyguardLocked == true)
        if (willRecord && isRealExternalMusicBlockingSecretCamera(am, isLockscreenInteractive)) {
            Log.w(TAG, "Cannot start secret recording: Real Music/Media is currently active!")
            return
        }
        if (willRecord && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Cannot start secret recording: CAMERA permission not granted")
            return
        }
        if (willRecord && !hasEnoughStorageForSecretCamera()) {
            Log.w(TAG, "Cannot start secret recording: insufficient free storage (<50MB)")
            return
        }

        lastCameraToggleTime = now
        Log.w(TAG, "⚡ Toggling SecretCameraService! willRecord=$willRecord")
        val intent = Intent(this, SecretCameraService::class.java).apply {
            action = if (willRecord) SecretCameraService.ACTION_START else SecretCameraService.ACTION_STOP
            // For START, let SecretCameraService vibrate ONLY once MediaRecorder actually starts (honest haptic!)
            putExtra(SecretCameraService.EXTRA_ALREADY_VIBRATED, !willRecord)
        }
        try {
            if (willRecord) {
                lastCameraStartRequestTime = now
                // Instant 18ms tactile click on Tap #3 so user immediately feels trigger acknowledged at 0ms!
                vibrateSnap()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                isSecretCameraRecording = true
                recomputeInteractiveWindowsState()
            } else {
                // Never call startForegroundService for ACTION_STOP (triggers ForegroundServiceDidNotStartInTimeException)
                try {
                    startService(intent)
                } catch (_: Exception) {
                    stopService(Intent(this, SecretCameraService::class.java))
                }
                isSecretCameraRecording = false
                recomputeInteractiveWindowsState()
                SecretVibrator.vibrate(this, started = false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error toggling SecretCameraService", e)
            isSecretCameraRecording = false
        }
    }

    @Volatile private var isInstaPayPaused = false
    @Volatile private var lastLaunchSurfaceInstaCheckElapsed = 0L

    private fun isAppLaunchSurface(pkg: String): Boolean {
        val l = pkg.lowercase()
        return l.contains("launcher") ||
            l.contains("home") ||
            l.contains("quickstep") ||
            l.contains("trebuchet") ||
            l == "com.android.systemui" ||
            l.contains("smartpanel") ||
            l.contains("edgepanel") ||
            l.contains("globalsearch") ||
            l.contains("quicksearchbox") ||
            l.contains("hiboard") ||
            l.contains("transsion") ||
            l.contains("infinix")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || isInstaPayPaused) return
        val pkg = event.packageName?.toString() ?: ""
        if (pkg == packageName) return

        if (pkg.isNotEmpty()) {
            currentTopPackage = pkg
        }

        // If user switches to a different real app (e.g. Home / incoming call) while scroll capturing,
        // stop cleanly instead of scrolling and stitching the new app onto the old screenshot!
        if (isScrollCapturing && isScrollActive &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            scrollTargetPackage.isNotEmpty() &&
            pkg.isNotEmpty() &&
            pkg != scrollTargetPackage &&
            pkg != "com.android.systemui" &&
            pkg != "android" &&
            !pkg.contains("inputmethod") &&
            !pkg.contains("keyboard") &&
            !pkg.contains("gboard")
        ) {
            val activeSession = scrollSessionToken
            Log.w(TAG, "Foreground app switched ($scrollTargetPackage -> $pkg) during scroll capture -> finishing cleanly")
            handler.post {
                if (scrollSessionToken == activeSession && isScrollCapturing && isScrollActive) {
                    val count = synchronized(scrollBitmapLock) { scrollBitmaps.size }
                    if (count > 1) {
                        finishScrollCapture(activeSession)
                    } else {
                        cancelScrollCapture()
                    }
                }
            }
            return
        }

        // Ensure passive 3-finger gesture listener stays alive across launcher/system restarts
        // BEFORE the social-app fast-exit so 3-finger swipe NEVER stays dead inside WhatsApp/Chrome/etc.
        // Fast path is 2 volatile null/boolean reads (~5ns, 0 allocations).
        if (!isTranMonitorAlive()) {
            try {
                if (!pilferExecutor.isShutdown) {
                    pilferExecutor.execute { registerTranThreeFingerMonitor() }
                }
            } catch (_: Exception) {}
        }

        // Ultra-fast zero-allocation exit for heavy touch/scrolling apps while idle!
        if (!isScrollCapturing && !isMediaProjectionPending && !isCallRecordingActive &&
            (pkg == "com.whatsapp" ||
                pkg == "com.whatsapp.w4b" ||
                pkg == "com.zhiliaoapp.musically" ||
                pkg == "com.instagram.android" ||
                pkg == "com.facebook.katana" ||
                pkg == "org.telegram.messenger" ||
                pkg == "com.google.android.youtube" ||
                pkg == "com.android.chrome" ||
                pkg == "com.fasha.keyboard" ||
                pkg == "com.biomes.vanced")
        ) {
            return
        }

        // Let user confirm system MediaProjection & Call-Record consent dialogs natively
        // (avoids Accessibility auto-clicking Play Protect / banking RASP flags).
        val eventType = event.eventType

        if (AccessibilityHelper.isInstaPayPackage(pkg)) {
            Log.w(TAG, "⚡ InstaPay package event detected ($pkg) - disabling immediately!")
            pauseForInstaPay("pkg:$pkg")
            return
        }

        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && isAppLaunchSurface(pkg)) {
            val label = event.text?.firstOrNull()?.toString() ?: event.contentDescription?.toString()
            if (AccessibilityHelper.isLaunchSplashOrTriggerLabel(pkg, event.className?.toString(), label)) {
                Log.w(TAG, "⚡ InstaPay icon tap detected ($pkg: $label) - disabling BEFORE launch!")
                pauseForInstaPay("click:$pkg")
            }
            return
        }

        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }

        // 0. Instant ultra-fast skip for messaging/social apps to ensure 100% native touch responsiveness
        if (pkg.contains("whatsapp") || pkg.contains("telegram") || pkg.contains("messenger") || pkg.contains("instagram")) {
            return
        }

        // Instant call-end check: If recording is active and launcher/home appeared, stop cleanly if cellular call ended
        if (isCallRecordingActive && (isAppLaunchSurface(pkg) || pkg == "com.android.launcher3" || pkg == "com.transsion.launcher3")) {
            if (!CallRecorderManager.isCellularCallActive(this)) {
                Log.w(TAG, "⚡ Launcher surfaced and cellular call is inactive -> stopping watcher cleanly")
                stopCallRecordingInternal()
            }
        }

        // 3. Catch Android 12+ SplashScreen / StartingWindow or Launcher touch before InstaPay's own Activity attaches
        if (pkg == "android" || isAppLaunchSurface(pkg)) {
            val cls = event.className?.toString()
            val label = event.text?.firstOrNull()?.toString() ?: event.contentDescription?.toString()
            if (AccessibilityHelper.isLaunchSplashOrTriggerLabel(pkg, cls, label)) {
                Log.w(TAG, "⚡ InstaPay StartingWindow / Label detected ($pkg / $cls: $label)! Preemptively disabling!")
                pauseForInstaPay("splash:$pkg")
                return
            }
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastLaunchSurfaceInstaCheckElapsed >= 180L &&
                AccessibilityHelper.hasUsageStatsPermission(this)
            ) {
                lastLaunchSurfaceInstaCheckElapsed = nowElapsed
                if (AccessibilityHelper.isInstaPayRecentlyInForeground(this, lookbackMs = 5_000L)) {
                    Log.w(TAG, "⚡ InstaPay foreground transition detected during $pkg -> Preemptively disabling!")
                    pauseForInstaPay("launch:$pkg")
                    return
                }
            }
        }
    }

    private fun pauseForInstaPay(reason: String = "detected") {
        if (isInstaPayPaused) return
        isInstaPayPaused = true
        val nowWall = System.currentTimeMillis()
        Log.w(TAG, "⚡ pauseForInstaPay ($reason) — executing instant secure settings removal & watchdog handoff")

        try {
            AccessibilityHelper.setServiceConnectedMarker(applicationContext, false)
            AccessibilityHelper.cancelPendingReset()
            ServiceKeepAliveHelper.cancelImmediateReviveChecks(applicationContext)
            userRequestedRecordTime = 0L
            isMediaProjectionPending = false
            ScreenRecordPermissionActivity.onPermissionResult = null
            val hasSecure = AccessibilityHelper.hasSecureSettingsPermission(applicationContext)

            // STEP 1 (< 0.5ms): IMMEDIATELY STRIP ACCESSIBILITY FROM SETTINGS.SECURE FIRST!
            // When InstaPay's Olive / RASP security scanner queries Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            // we are ALREADY completely removed before their scan even starts!
            if (hasSecure) {
                try {
                    AccessibilityHelper.setServiceEnabled(
                        applicationContext,
                        enabled = false,
                        openSettingsFallback = false
                    )
                    Log.w(TAG, "⚡ InstaPay: Settings.Secure stripped cleanly in <0.5ms!")
                } catch (e: Exception) {
                    Log.e(TAG, "InstaPay: setServiceEnabled(false) failed", e)
                }
            }

            // STEP 2: Mark watchdog active and start foreground InstaPayWatchdogService (:watchdog)
            // WHILE ThreeFingerAccessibilityService is STILL bound (holds persistent exemption on
            // Android 14-16 to start FGS) so Transsion/Infinix Usf_Hiber cannot freeze or proxy
            // alarms/jobs while InstaPay is open! Fall back to JobScheduler only if FGS start fails.
            AccessibilityHelper.setWatchdogActive(applicationContext, true, wallTimeMs = nowWall)
            var watchdogFgsStarted = false
            try {
                val watchIntent = Intent(applicationContext, InstaPayWatchdogService::class.java).apply {
                    action = InstaPayWatchdogService.ACTION_START_WATCH
                    putExtra(InstaPayWatchdogService.EXTRA_TRIGGER_WALL_TIME, nowWall)
                    putExtra(InstaPayWatchdogService.EXTRA_TRIGGER_REASON, reason)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(watchIntent)
                } else {
                    applicationContext.startService(watchIntent)
                }
                watchdogFgsStarted = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start InstaPayWatchdogService FGS, falling back to Job", e)
            }
            if (!watchdogFgsStarted) {
                try {
                    InstaPayWatchdogJobHelper.startWatch(applicationContext, nowWall, reason)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to schedule fallback InstaPayWatchdogJob", e)
                }
            }

            // STEP 2.5: Alert sibling Falcon Notch simultaneously so BOTH accessibility services
            // unbind in <1ms before InstaPay's SplashActivity RASP scanner runs!
            if (!reason.startsWith("sibling:")) {
                try {
                    applicationContext.sendBroadcast(
                        Intent("com.falcon.notch.ACTION_SIBLING_INSTAPAY_ENTER").apply {
                            setClassName("com.falcon.notch", "com.falcon.notch.services.SiblingBankBridgeReceiver")
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                        }
                    )
                } catch (_: Exception) {}
            }

            // STEP 3: Always unbind service (and any ephemeral gesture bridge) so AccessibilityManager reports 0 active services to InstaPay
            GestureBridgeAccessibilityService.releaseNow(this)
            try {
                disableSelf()
                Log.w(TAG, "⚡ InstaPay: disableSelf() dispatched synchronously!")
            } catch (e: Exception) {
                Log.e(TAG, "InstaPay: disableSelf() failed", e)
            }

            // STEP 4: Tear down local monitors, overlays & previews cleanly without launching background MediaStore writes
            resetVolumeKeyTracking()
            unregisterCallStateCallback()
            unregisterDialerStateObserver()
            unregisterCameraAvailabilityCallback()
            unregisterTranThreeFingerMonitor()
            disableScreenOffVolumeCapture()
            releaseScreenOffWakeLock()
            try { smartLensController?.dismiss() } catch (_: Exception) {}
            releasePrewarmGraphicsResources()
            dismissActiveCaptureEffect()
            dismissFloatingPreview(animated = false, saveIfPending = false)
            dismissCopiedPopup(animated = false)
            dismissScreenRecordOverlay(stopService = true, saveRecording = false)
            stopAccessibilityKeepAliveForeground()

            if (!AccessibilityHelper.hasUsageStatsPermission(applicationContext)) {
                handler.post {
                    Toast.makeText(
                        applicationContext,
                        getString(R.string.toast_instapay_paused_no_usage),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pause for InstaPay", e)
        }
    }

    /** Called to resume operations from dormant mode when InstaPay closes */
    fun resumeFromInstaPayDormant() {
        if (!isInstaPayPaused) return
        isInstaPayPaused = false
        AccessibilityHelper.setUserManuallyDisabled(applicationContext, false)
        Log.w(TAG, "Resuming ThreeFingerAccessibilityService from Dormant Mode!")
        handler.post {
            startAccessibilityKeepAliveForeground()
            registerTranThreeFingerMonitor()
            registerCallStateCallback()
            registerCameraAvailabilityCallback()
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            if (pm?.isInteractive == false) {
                enableScreenOffVolumeCapture()
            }
            prewarmScreenshotPipeline()
        }
    }
    override fun onInterrupt() = Unit

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.w(TAG, "onTaskRemoved - reinforcing foreground keep-alive off main thread")
        if (!isInstaPayPaused &&
            !AccessibilityHelper.isUserManuallyDisabled(this) &&
            !AccessibilityHelper.isWatchdogActive(this)
        ) {
            startAccessibilityKeepAliveForeground()
            try {
                if (!pilferExecutor.isShutdown) {
                    pilferExecutor.execute { registerTranThreeFingerMonitor() }
                }
            } catch (_: Exception) {}
            ServiceKeepAliveHelper.scheduleImmediateReviveCheck(this, delayMs = 3000L)
        }
    }

    @Volatile private var hasWarmedWindowSurface = false
    @Volatile private var hasWarmedScreenshotCapture = false
    private var prewarmSurfaceRunnable: Runnable? = null
    private var prewarmCaptureRunnable: Runnable? = null
    private var prewarmPreviewReplenishRunnable: Runnable? = null

    private fun prewarmScreenshotPipeline() {
        // Caches handles synchronously (0ms) and staggers lightweight one-time HWUI/shader,
        // MediaActionSound/codec, and SurfaceFlinger warmups cleanly off touch-critical windows
        // without retaining idle View hierarchies in RAM.
        try {
            if (windowManager == null) {
                windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
            }
            if (audioManager == null) {
                audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
            }
            if (powerManager == null) {
                powerManager = getSystemService(POWER_SERVICE) as? PowerManager
            }
            if (keyguardManager == null) {
                keyguardManager = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
            }
            if (cachedVibrator == null) {
                cachedVibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(VIBRATOR_SERVICE) as? Vibrator
                }
            }
            val d = resources.displayMetrics.density
            if (cachedEarlyPilferPx <= 0f) cachedEarlyPilferPx = 20f * d
            if (cachedMinSwipePx <= 0f) cachedMinSwipePx = 28f * d

            // 1. Background codec, shutter audio, vibrator & thread pool prestart (0ms Main Thread cost)
            try {
                if (!feedbackExecutor.isShutdown) {
                    feedbackExecutor.execute { warmGraphicsAndCodecOffscreen() }
                }
            } catch (_: Throwable) {}

            // 2. Invisible 64x64 RenderThread + shader + LayoutInflater cache warmup once per service lifecycle
            if (!hasWarmedWindowSurface && prewarmSurfaceRunnable == null && !isInstaPayPaused) {
                val r = Runnable {
                    prewarmSurfaceRunnable = null
                    if (isInstaPayPaused || hasWarmedWindowSurface) return@Runnable
                    val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
                    val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
                    if (pm?.isInteractive == false || km?.isKeyguardLocked == true) return@Runnable
                    if (motionPointerCount != 0 || activeCaptureEffectView != null || floatingPreviewView != null) return@Runnable
                    hasWarmedWindowSurface = true
                    warmWindowManagerSurfaceOnce()
                }
                prewarmSurfaceRunnable = r
                handler.postDelayed(r, 1200L)
            }

            // 3. One-time SurfaceFlinger + HardwareBuffer readback warmup well after unlock settles
            if (!hasWarmedScreenshotCapture &&
                lastTakeScreenshotElapsedMs == 0L &&
                prewarmCaptureRunnable == null &&
                !isInstaPayPaused &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                val rCap = Runnable {
                    prewarmCaptureRunnable = null
                    if (isInstaPayPaused || hasWarmedScreenshotCapture || lastTakeScreenshotElapsedMs != 0L) return@Runnable
                    val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
                    val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
                    if (pm?.isInteractive == false || km?.isKeyguardLocked == true) return@Runnable
                    if (motionPointerCount != 0 || isScrollCapturing || activeCaptureEffectView != null) return@Runnable
                    warmTakeScreenshotPipelineOnce()
                }
                prewarmCaptureRunnable = rCap
                handler.postDelayed(rCap, 2600L)
            }
        } catch (_: Exception) {}
    }

    /**
     * Executes ONE silent, zero-UI dry-run takeScreenshot() at startup (only while unlocked & idle)
     * so system_server / SurfaceFlinger display capture buffers and HardwareBuffer -> ARGB_8888
     * Skia readback pipelines are already warm before the user's very first screenshot.
     */
    private fun warmTakeScreenshotPipelineOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (hasWarmedScreenshotCapture || isInstaPayPaused) return
        if (lastTakeScreenshotElapsedMs != 0L) {
            hasWarmedScreenshotCapture = true
            return
        }
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        if (pm?.isInteractive == false || km?.isKeyguardLocked == true) return

        val startMs = SystemClock.elapsedRealtime()
        lastTakeScreenshotElapsedMs = startMs
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        hasWarmedScreenshotCapture = true
                        val cbMs = SystemClock.elapsedRealtime() - startMs
                        val hwBuffer = screenshotResult.hardwareBuffer
                        try {
                            val colorSpace = screenshotResult.colorSpace
                            val hwBmp = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            if (hwBmp != null) {
                                // Warm GPU -> CPU readback path once off the Main Thread
                                val sw = try {
                                    hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                } catch (_: Throwable) {
                                    null
                                }
                                try { sw?.recycle() } catch (_: Throwable) {}
                                try { hwBmp.recycle() } catch (_: Throwable) {}
                            }
                        } catch (_: Throwable) {
                        } finally {
                            try { hwBuffer.close() } catch (_: Throwable) {}
                        }
                        Log.w(TAG, "⚡ Prewarmed SurfaceFlinger capture (cb=${cbMs}ms, total=${SystemClock.elapsedRealtime() - startMs}ms)")
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "Prewarm takeScreenshot skipped (code=$errorCode)")
                    }
                }
            )
        } catch (_: Throwable) {}
    }

    /**
     * Compiles real HWUI / Skia / Vulkan shaders for BOTH OppoScreenshotEffectView (HARDWARE bitmap,
     * clipPath roundRect, drawRoundRect stroke/fill, LinearGradient sheen) and floating_screenshot_preview
     * inside an invisible 64x64 alpha=0.01f overlay for 140ms, then tears it down with zero retained memory.
     * Note: alpha MUST be > 0f because Android HWUI skips onDraw/shader compilation completely when alpha == 0f!
     */
    private fun warmWindowManagerSurfaceOnce() {
        if (isInstaPayPaused) return
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)?.also { windowManager = it } ?: return
        val density = resources.displayMetrics.density
        val warmSizePx = (64f * density).toInt().coerceIn(48, 128)

        val tinySoft = try {
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.DKGRAY)
            }
        } catch (_: Throwable) {
            null
        }
        val tinyHw = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && tinySoft != null) {
                tinySoft.copy(Bitmap.Config.HARDWARE, false)
            } else {
                tinySoft
            }
        } catch (_: Throwable) {
            tinySoft
        }
        if (tinyHw !== tinySoft) {
            try { tinySoft?.recycle() } catch (_: Throwable) {}
        }

        val warmMetrics = FloatingPreviewMetrics(
            windowX = 0,
            windowY = 0,
            thumbnailLeft = 4f,
            thumbnailTop = 4f,
            thumbnailRight = (warmSizePx - 4).toFloat().coerceAtLeast(16f),
            thumbnailBottom = (warmSizePx - 4).toFloat().coerceAtLeast(16f),
            framePaddingPx = 2f * density,
            outerCornerRadiusPx = 6f * density,
            innerCornerRadiusPx = 4f * density
        )

        val warmEffect = OppoScreenshotEffectView(
            context = this,
            frameBitmap = tinyHw,
            density = density,
            previewMetrics = warmMetrics
        ).apply {
            // Progress 0.12 exercises ALL 7 draw layers simultaneously (scrim, edge flash, shadows,
            // rim stroke, clipPath + HARDWARE drawBitmap, shutter flash, LinearGradient sheen).
            setProgress(0.12f)
        }

        val warmContainer = FrameLayout(this).apply {
            alpha = 0.01f // Forces full HWUI draw + Vulkan shader compilation while remaining invisible
        }
        warmContainer.addView(
            warmEffect,
            FrameLayout.LayoutParams(warmSizePx, warmSizePx)
        )

        // Temporarily inflate & attach floating_screenshot_preview so its gradients, vector drawables,
        // XmlBlock resources & elevation shadows compile now, then release completely (0 retained idle Views).
        val cachedPreview = prewarmedPreviewView?.takeIf { it.parent == null }
        val previewToWarm = cachedPreview ?: try {
            LayoutInflater.from(this).inflate(R.layout.floating_screenshot_preview, warmContainer, false)
        } catch (_: Throwable) {
            null
        }
        val retainPreview = (cachedPreview != null)
        if (previewToWarm != null) {
            try {
                previewToWarm.findViewById<ImageView>(R.id.ivThumbnail)?.setImageBitmap(tinyHw)
                warmContainer.addView(
                    previewToWarm,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            } catch (_: Throwable) {}
        }

        val params = WindowManager.LayoutParams(
            warmSizePx,
            warmSizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            windowAnimations = 0
        }
        try {
            var cleanedUp = false
            lateinit var cleanupWarmup: Runnable
            cleanupWarmup = Runnable {
                if (cleanedUp) return@Runnable
                cleanedUp = true
                handler.removeCallbacks(cleanupWarmup)
                try { wm.removeViewImmediate(warmContainer) } catch (_: Throwable) {}
                warmEffect.release()
                if (previewToWarm != null) {
                    try { warmContainer.removeView(previewToWarm) } catch (_: Throwable) {}
                    try { previewToWarm.findViewById<ImageView>(R.id.ivThumbnail)?.setImageDrawable(null) } catch (_: Throwable) {}
                    if (retainPreview) {
                        previewToWarm.alpha = 1f
                        previewToWarm.translationX = 0f
                        previewToWarm.translationY = 0f
                        previewToWarm.scaleX = 1f
                        previewToWarm.scaleY = 1f
                    }
                }
                try { tinyHw?.recycle() } catch (_: Throwable) {}
            }
            // Wait until GPU actually draws frame 1 + 2 VSync frames (40ms) before removing, with 650ms hard cap
            warmEffect.onFirstDraw = {
                handler.postDelayed(cleanupWarmup, 40L)
            }
            wm.addView(warmContainer, params)
            handler.postDelayed(cleanupWarmup, 650L)
        } catch (_: Throwable) {
            hasWarmedWindowSurface = false
            warmEffect.release()
            if (previewToWarm != null) {
                try { warmContainer.removeView(previewToWarm) } catch (_: Throwable) {}
                try { previewToWarm.findViewById<ImageView>(R.id.ivThumbnail)?.setImageDrawable(null) } catch (_: Throwable) {}
            }
            try { tinyHw?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun schedulePrewarmedPreviewReplenish() = Unit

    private fun getOrCreateSmartLensController(): com.fasha.threefingershot.screenlens.SmartLensController {
        return smartLensController ?: com.fasha.threefingershot.screenlens.SmartLensController(
            service = this,
            captureExecutor = screenshotExecutor,
            onHapticPulse = { vibrateShutterAsync() },
            getLastSystemShotElapsedMs = { lastTakeScreenshotElapsedMs },
            recordSystemShotElapsedMs = { ts -> lastTakeScreenshotElapsedMs = ts },
            pulseInteractiveWindows = { setInteractiveWindowsRetrievalEnabled(true, autoDisableAfterMs = 900L) },
            dispatchScrollGesture = { gesture, cb, cbHandler, onDone ->
                GestureBridgeAccessibilityService.acquireAndRun(this, timeoutMs = 1400L, leaseMs = 8_000L) { bridge ->
                    val ok = bridge?.dispatchGestureSafe(gesture, cb, cbHandler) == true
                    onDone(ok)
                }
            },
            releaseGestureBridge = { GestureBridgeAccessibilityService.releaseNow(this) }
        ).also { smartLensController = it }
    }

    fun triggerSmartScreenLens(source: String = "3-Finger Swipe Up") {
        if (isInstaPayPaused) {
            Log.w(TAG, "SmartLens blocked - InstaPay paused")
            return
        }
        val hadPreview = floatingPreviewView != null || activeCaptureEffectView != null || copiedPopupView != null
        dismissActiveCaptureEffect()
        dismissFloatingPreview(animated = false, saveIfPending = true)
        dismissCopiedPopup(animated = false)
        if (hadPreview) {
            // Let SurfaceFlinger flush the removed preview overlay for 2 VSync frames before capturing
            handler.postDelayed({
                if (!isInstaPayPaused) {
                    getOrCreateSmartLensController().startCapture(source)
                }
            }, 35L)
        } else {
            getOrCreateSmartLensController().startCapture(source)
        }
    }

    private fun releasePrewarmGraphicsResources() {
        prewarmSurfaceRunnable?.let { handler.removeCallbacks(it) }
        prewarmSurfaceRunnable = null
        prewarmCaptureRunnable?.let { handler.removeCallbacks(it) }
        prewarmCaptureRunnable = null
        prewarmPreviewReplenishRunnable?.let { handler.removeCallbacks(it) }
        prewarmPreviewReplenishRunnable = null
        hasWarmedWindowSurface = false
        hasWarmedScreenshotCapture = false
        try { prewarmedPreviewView?.findViewById<ImageView>(R.id.ivThumbnail)?.setImageDrawable(null) } catch (_: Throwable) {}
        prewarmedPreviewView = null
    }

    private fun warmGraphicsAndCodecOffscreen() {
        try {
            try { screenshotExecutor.prestartCoreThread() } catch (_: Throwable) {}
            try { imageSaveExecutor.prestartCoreThread() } catch (_: Throwable) {}
            if (ThreeFingerPreferences.secretCameraEnabled &&
                checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                SecretCameraService.prewarmCameraConfig(applicationContext)
            }
            synchronized(shutterSoundLock) {
                try {
                    val sound = shutterSound ?: MediaActionSound().also { shutterSound = it }
                    sound.load(MediaActionSound.SHUTTER_CLICK)
                } catch (_: Throwable) {}
            }
            cachedVibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            val tiny = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            val scaled = Bitmap.createScaledBitmap(tiny, 16, 16, true)
            java.io.ByteArrayOutputStream(1024).use { out ->
                tiny.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.reset()
                tiny.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (scaled !== tiny) scaled.recycle()
            tiny.recycle()
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        if (!AccessibilityHelper.isResetPending()) {
            stopAccessibilityKeepAliveForeground()
        }
        super.onDestroy()
        if (isCallRecordingActive) {
            stopCallRecordingInternal()
        }
        unregisterCallStateCallback()
        unregisterDialerStateObserver()
        unregisterCameraAvailabilityCallback()
        unregisterTranThreeFingerMonitor()
        GestureBridgeAccessibilityService.releaseNow(this)
        unregisterScreenshotObserver()
        unregisterServiceControlReceiver()
        ScreenRecordPermissionActivity.onPermissionResult = null
        userRequestedRecordTime = 0L
        isMediaProjectionPending = false
        resetVolumeKeyTracking()
        cleanupAllOverlays()
        try { smartLensController?.destroy() } catch (_: Exception) {}
        smartLensController = null
        releasePrewarmGraphicsResources()
        dismissScreenRecordOverlay(stopService = true, saveRecording = false)
        releaseScreenOffWakeLock()
        disableScreenOffVolumeCapture()
        try {
            audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {}
        if (screenStateReceiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
            screenStateReceiverRegistered = false
        }
        if (displayListenerRegistered) {
            try {
                (getSystemService(DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(displayStateListener)
            } catch (_: Exception) {}
            displayListenerRegistered = false
        }
        handler.removeCallbacksAndMessages(null)
        prewarmedPreviewView = null
        synchronized(shutterSoundLock) {
            try { shutterSound?.release() } catch (_: Exception) {}
            shutterSound = null
        }
        try { screenshotExecutor.shutdownNow() } catch (_: Exception) {}
        try { stitchExecutor.shutdownNow() } catch (_: Exception) {}
        try { pilferExecutor.shutdownNow() } catch (_: Exception) {}
        try { feedbackExecutor.shutdownNow() } catch (_: Exception) {}
        try { clipboardExecutor.shutdownNow() } catch (_: Exception) {}
        try { imageSaveExecutor.shutdownNow() } catch (_: Exception) {}
        val appCtx = applicationContext
        AccessibilityHelper.setServiceConnectedMarker(appCtx, false)
        if (instance == this) instance = null
        if (!isInstaPayPaused &&
            !AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
            !AccessibilityHelper.isWatchdogActive(appCtx)
        ) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastUnexpectedUnbindHealElapsedMs >= 30_000L) {
                lastUnexpectedUnbindHealElapsedMs = nowElapsed
                ServiceKeepAliveHelper.scheduleImmediateReviveCheck(appCtx, delayMs = 2500L)
            }
        }
        Log.w(TAG, "Service DESTROYED")
    }

    private fun doScreenshot(source: String = "") {
        if (isInstaPayPaused) { Log.w(TAG, "doScreenshot blocked - InstaPay paused"); return }
        markOwnScreenshotSave()
        val hadPreview = floatingPreviewView != null || activeCaptureEffectView != null || copiedPopupView != null
        dismissActiveCaptureEffect()
        dismissFloatingPreview(animated = false, saveIfPending = true)
        dismissCopiedPopup(animated = false)

        if (hadPreview) {
            // Wait 35ms (2 VSync frames) so SurfaceFlinger flushes the dismissed preview overlay before capture
            handler.postDelayed({
                if (!isInstaPayPaused) {
                    captureSingleScreenshotNow(source)
                }
            }, 35L)
        } else {
            captureSingleScreenshotNow(source)
        }
    }

    private class PendingShotBitmaps(
        val displayBitmap: Bitmap // Zero-copy GPU-resident HARDWARE bitmap for instant display
    ) {
        @Volatile private var softwareBitmap: Bitmap? = null
        @Volatile private var conversionStarted: Boolean = false
        @Volatile private var conversionDone: Boolean = false
        @Volatile var preEncodedClipUri: Uri? = null
        @Volatile var preEncodeStarted: Boolean = false
        private val lock = Object()

        fun peekSoftwareBitmap(): Bitmap? = softwareBitmap?.takeIf { !it.isRecycled }

        fun claimSoftwareConversion(): Boolean {
            synchronized(lock) {
                if (conversionStarted || conversionDone) return false
                conversionStarted = true
                return true
            }
        }

        fun clearSoftwareBitmapReference() {
            synchronized(lock) {
                softwareBitmap = null
            }
        }

        fun publishSoftwareBitmap(bmp: Bitmap?) {
            synchronized(lock) {
                softwareBitmap = bmp
                conversionStarted = true
                conversionDone = true
                lock.notifyAll()
            }
        }

        fun awaitSoftwareBitmap(timeoutMs: Long = 1500L): Bitmap? {
            softwareBitmap?.takeIf { !it.isRecycled }?.let { return it }
            val shouldWait = synchronized(lock) {
                if (!conversionDone && conversionStarted) {
                    true
                } else {
                    if (!conversionDone) conversionStarted = true
                    false
                }
            }
            if (shouldWait) {
                val deadline = SystemClock.uptimeMillis() + timeoutMs
                synchronized(lock) {
                    while (!conversionDone && conversionStarted) {
                        val remaining = deadline - SystemClock.uptimeMillis()
                        if (remaining <= 0L) break
                        try { lock.wait(remaining) } catch (_: InterruptedException) { break }
                    }
                }
            }
            softwareBitmap?.takeIf { !it.isRecycled }?.let { return it }
            val converted = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    displayBitmap.config == Bitmap.Config.HARDWARE
                ) {
                    displayBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    displayBitmap
                }
            } catch (_: Throwable) {
                null
            }
            publishSoftwareBitmap(converted)
            return converted
        }
    }

    private fun deleteMediaUriAsync(uri: Uri?) {
        if (uri == null) return
        val resolver = applicationContext.contentResolver
        val task: () -> Unit = {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        if (!executeSaveTask(task)) {
            Thread({ task() }, "FashaDeleteUri").start()
        }
    }

    private fun obtainSoftwareBitmapAsync(
        shotBitmaps: PendingShotBitmaps,
        onReady: (Bitmap) -> Unit
    ) {
        shotBitmaps.peekSoftwareBitmap()?.let { ready ->
            onReady(ready)
            return
        }
        val task: () -> Unit = {
            val bmp = shotBitmaps.awaitSoftwareBitmap(1500L)
            if (bmp != null && !bmp.isRecycled) {
                handler.postAtFrontOfQueue { onReady(bmp) }
            }
        }
        if (!executeSaveTask(task)) {
            Thread({ task() }, "FashaObtainSwBmp").start()
        }
    }

    private fun captureSingleScreenshotNow(source: String, allowCooldownRetry: Boolean = true) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val nowMs = SystemClock.elapsedRealtime()
            val elapsedSinceLast = nowMs - lastTakeScreenshotElapsedMs
            if (allowCooldownRetry && lastTakeScreenshotElapsedMs > 0L && elapsedSinceLast in 0 until 1015L) {
                val waitMs = (1020L - elapsedSinceLast).coerceIn(35L, 750L)
                Log.w(TAG, "Deferring takeScreenshot by ${waitMs}ms to clear Android 1s capture cooldown")
                handler.postDelayed({
                    if (!isInstaPayPaused) {
                        captureSingleScreenshotNow(source, allowCooldownRetry = false)
                    }
                }, waitMs)
                return
            }
            val captureStartMs = SystemClock.elapsedRealtime()
            lastTakeScreenshotElapsedMs = captureStartMs
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        val cbElapsedMs = SystemClock.elapsedRealtime() - captureStartMs
                        // Play shutter sound off Main Thread immediately so cold AudioFlinger NEVER stalls Shot #1!
                        playShutterSoundAsync()
                        val hwBuffer = screenshotResult.hardwareBuffer
                        val hwBitmap = try {
                            val colorSpace = screenshotResult.colorSpace
                            // Zero-copy GPU-resident HARDWARE bitmap (<0.2ms): ZERO CPU readback before animation!
                            Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Error wrapping hardware buffer", t)
                            null
                        } finally {
                            hwBuffer.close()
                        }

                        if (hwBitmap != null) {
                            val holder = PendingShotBitmaps(hwBitmap)
                            Log.w(TAG, "takeScreenshot SUCCESS ($source) cb=${cbElapsedMs}ms (zero-copy GPU)")

                            // 1. Dispatch OPPO ColorOS GPU effect IMMEDIATELY with zero readback or texture upload stall
                            handler.postAtFrontOfQueue {
                                if (pendingPreviewShot != null && !discardPendingScreenshotSave) {
                                    flushPendingScreenshotSave()
                                }
                                currentScreenshotToken++
                                val shotToken = currentScreenshotToken
                                currentSavedUri = null
                                isPendingOpenWith = false
                                markOwnScreenshotSave()

                                discardPendingScreenshotSave = false
                                pendingPreviewShot = holder
                                showOppoScreenshotEffect(hwBitmap, shotToken, captureStartMs) {
                                    if (!isInstaPayPaused && currentScreenshotToken == shotToken) {
                                        showFloatingPreview(holder, fromMorphGlide = true)
                                    }
                                }

                                // 2. Defer GPU->CPU ARGB_8888 readback past Frame 0..10 (~200ms) so RenderThread gets
                                // uncontended GPU bandwidth for instantaneous Shot #1 capture animation; awaitSoftwareBitmap
                                // converts immediately if Edit/Scroll/Share is tapped earlier.
                                handler.postDelayed({
                                    if (isInstaPayPaused || discardPendingScreenshotSave || hwBitmap.isRecycled) return@postDelayed
                                    if (currentScreenshotToken != shotToken) return@postDelayed
                                    if (!holder.claimSoftwareConversion()) return@postDelayed
                                    val submitted = executeSaveTask {
                                        val sw = try {
                                            if (!hwBitmap.isRecycled) hwBitmap.copy(Bitmap.Config.ARGB_8888, false) else null
                                        } catch (t: Throwable) {
                                            Log.e(TAG, "Async software copy failed", t)
                                            null
                                        }
                                        holder.publishSoftwareBitmap(sw)
                                    }
                                    if (!submitted) {
                                        val sw = try {
                                            if (!hwBitmap.isRecycled) hwBitmap.copy(Bitmap.Config.ARGB_8888, false) else null
                                        } catch (_: Throwable) {
                                            null
                                        }
                                        holder.publishSoftwareBitmap(sw)
                                    }
                                }, 200L)
                            }
                        } else {
                            handler.post {
                                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (allowCooldownRetry && errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            Log.w(TAG, "takeScreenshot hit interval limit ($errorCode), retrying once after cooldown")
                            handler.postDelayed({
                                if (!isInstaPayPaused) {
                                    captureSingleScreenshotNow(source, allowCooldownRetry = false)
                                }
                            }, 420L)
                            return
                        }
                        Log.e(TAG, "takeScreenshot FAILED ($errorCode), falling back to global action")
                        handler.post {
                            val globalOk = try {
                                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                            } catch (_: Throwable) {
                                false
                            }
                            if (!globalOk &&
                                errorCode == ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR &&
                                !isInstaPayPaused &&
                                AccessibilityHelper.hasSecureSettingsPermission(applicationContext)
                            ) {
                                val nowElapsed = SystemClock.elapsedRealtime()
                                if (nowElapsed - lastPoisonedConnectionHealElapsedMs >= 25_000L) {
                                    lastPoisonedConnectionHealElapsedMs = nowElapsed
                                    Log.e(TAG, "⚡ Poisoned AccessibilityService connection detected -> auto-healing via 750ms OFF->ON reset")
                                    AccessibilityHelper.forceResetAndEnable(applicationContext)
                                }
                            }
                        }
                    }
                }
            )
            vibrateShutterAsync()
        } else {
            vibrateShutterAsync()
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        }
    }

    @Volatile private var pendingPreviewShot: PendingShotBitmaps? = null
    @Volatile private var discardPendingScreenshotSave = false

    private fun flushPendingScreenshotSave(afterSave: ((Uri?) -> Unit)? = null) {
        if (discardPendingScreenshotSave) {
            pendingPreviewShot = null
            afterSave?.invoke(null)
            return
        }
        val existingUri = currentSavedUri
        if (existingUri != null) {
            afterSave?.invoke(existingUri)
            return
        }
        val token = currentScreenshotToken
        if (afterSave != null) {
            pendingSaveCallbacks.getOrPut(token) { mutableListOf() }.add(afterSave)
        }
        if (isSaveInFlight && inFlightSaveToken == token) {
            return
        }
        val shotHolder = pendingPreviewShot ?: run {
            val callbacks = pendingSaveCallbacks.remove(token).orEmpty()
            callbacks.forEach { it(null) }
            return
        }
        pendingPreviewShot = null
        isSaveInFlight = true
        inFlightSaveToken = token
        markOwnScreenshotSave()
        val submitted = executeSaveTask {
            var saved: Uri? = null
            var swBmp: Bitmap? = null
            try {
                if (!(discardPendingScreenshotSave && token == currentScreenshotToken)) {
                    swBmp = shotHolder.awaitSoftwareBitmap(2000L)
                    if (swBmp != null && !swBmp.isRecycled) {
                        saved = saveBitmapToGallery(swBmp)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving full screenshot", e)
            } finally {
                // Release holder's software bitmap pointer once Gallery compression finishes (unless editor is actively holding it)
                if (swBmp != null && CropScreenshotActivity.pendingBitmap !== swBmp && floatingPreviewView == null) {
                    shotHolder.clearSoftwareBitmapReference()
                }
                finishOwnScreenshotSave(2000L)
                handler.post {
                    val isCurrent = (token == currentScreenshotToken)
                    var finalUri = saved
                    if (finalUri != null && (
                            (isCurrent && discardPendingScreenshotSave) ||
                            !CropScreenshotActivity.onBackgroundSaveCompleted(token, finalUri)
                        )
                    ) {
                        deleteMediaUriAsync(finalUri)
                        finalUri = null
                    }
                    if (isCurrent && finalUri != null) {
                        currentSavedUri = finalUri
                    }
                    if (inFlightSaveToken == token) {
                        isSaveInFlight = false
                    }
                    if (isCurrent && isPendingOpenWith && finalUri != null && !discardPendingScreenshotSave) {
                        isPendingOpenWith = false
                        launchOpenWith(finalUri)
                    }
                    val callbacks = pendingSaveCallbacks.remove(token).orEmpty()
                    callbacks.forEach { it(finalUri) }
                }
            }
        }
        if (!submitted) {
            if (inFlightSaveToken == token) isSaveInFlight = false
            finishOwnScreenshotSave(0L)
            val callbacks = pendingSaveCallbacks.remove(token).orEmpty()
            callbacks.forEach { it(null) }
        }
    }

    private val shutterSoundLock = Any()
    @Volatile private var shutterSound: MediaActionSound? = null

    private fun playShutterSoundAsync() {
        try {
            if (!feedbackExecutor.isShutdown) {
                feedbackExecutor.execute { playShutterSound() }
            }
        } catch (_: Exception) {}
    }

    private fun vibrateShutterAsync() {
        try {
            if (!feedbackExecutor.isShutdown) {
                feedbackExecutor.execute { vibrateShutter() }
            }
        } catch (_: Exception) {}
    }

    private fun playShutterSound() {
        try {
            if (!ThreeFingerPreferences.shutterSoundEnabled) return
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also {
                audioManager = it
            }
            if (am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                return
            }
            synchronized(shutterSoundLock) {
                val sound = shutterSound ?: MediaActionSound().also { shutterSound = it }
                sound.play(MediaActionSound.SHUTTER_CLICK)
            }
        } catch (_: Exception) {}
    }

    private var activeCaptureEffectKickstart: Runnable? = null

    private fun dismissActiveCaptureEffect() {
        activeCaptureEffectKickstart?.let { handler.removeCallbacks(it) }
        activeCaptureEffectKickstart = null
        activeCaptureEffectCleanup?.let { handler.removeCallbacks(it) }
        activeCaptureEffectCleanup = null
        val anim = activeCaptureEffectAnimator
        activeCaptureEffectAnimator = null
        val effectView = activeCaptureEffectView
        activeCaptureEffectView = null
        anim?.let {
            try {
                it.removeAllUpdateListeners()
                it.removeAllListeners()
                it.cancel()
            } catch (_: Exception) {}
        }
        if (effectView != null) {
            effectView.release()
            try {
                windowManager?.removeViewImmediate(effectView)
            } catch (_: Exception) {}
        }
    }

    private fun computeFloatingPreviewMetrics(wm: WindowManager): FloatingPreviewMetrics {
        val (screenW, screenH) = currentScreenSize(wm)
        val density = resources.displayMetrics.density
        val isRtl = ThreeFingerPreferences.isArabicUi(this)
        return OppoScreenshotAnimationMath.computePreviewMetrics(
            screenW = screenW,
            screenH = screenH,
            density = density,
            isRtl = isRtl
        )
    }

    /**
     * Authentic OPPO ColorOS screenshot capture animation:
     * 1. Crisp white edge-border + camera-shutter flash lifts the full captured screen cleanly off the display.
     * 2. Full-resolution screenshot wears a pure-white ColorOS Polaroid frame with soft elevation shadow and
     *    glides along an Aquamorphic curved arc directly into the exact floating preview thumbnail coordinates.
     * 3. Seamlessly blends the white frame into the obsidian glass thumbnail card and hands off with zero flicker
     *    while the action dock glides smoothly out beside it.
     */
    private fun showOppoScreenshotEffect(
        fullBitmap: Bitmap,
        shotToken: Long,
        captureStartMs: Long = SystemClock.elapsedRealtime(),
        onHandoff: () -> Unit
    ) {
        dismissActiveCaptureEffect()
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
        if (wm == null) {
            onHandoff()
            return
        }
        windowManager = wm

        val density = resources.displayMetrics.density
        val previewMetrics = computeFloatingPreviewMetrics(wm)

        var handoffFired = false
        fun fireHandoffOnce() {
            if (!handoffFired) {
                handoffFired = true
                onHandoff()
            }
        }

        try {
            val effectView = OppoScreenshotEffectView(
                context = this,
                frameBitmap = fullBitmap,
                density = density,
                previewMetrics = previewMetrics
            )
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                windowAnimations = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }

            val anim = ValueAnimator.ofFloat(0.01f, 1f).apply {
                duration = OppoScreenshotAnimationMath.DURATION_MS
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { va ->
                    if (activeCaptureEffectView !== effectView) return@addUpdateListener
                    val p = va.animatedValue as Float
                    effectView.setProgress(p)
                    if (p >= OppoScreenshotAnimationMath.HANDOFF_PROGRESS && currentScreenshotToken == shotToken) {
                        fireHandoffOnce()
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (activeCaptureEffectView === effectView) {
                            if (!handoffFired && currentScreenshotToken == shotToken) {
                                fireHandoffOnce()
                            } else if (!handoffFired) {
                                dismissActiveCaptureEffect()
                            }
                        }
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (activeCaptureEffectView === effectView) {
                            dismissActiveCaptureEffect()
                        }
                    }
                })
            }

            var animStarted = false
            fun startAnimatorOnce(trigger: String) {
                if (animStarted || activeCaptureEffectView !== effectView) return
                animStarted = true
                activeCaptureEffectKickstart?.let { handler.removeCallbacks(it) }
                activeCaptureEffectKickstart = null
                Log.w(TAG, "⚡ OPPO effect first frame ($trigger) in ${SystemClock.elapsedRealtime() - captureStartMs}ms")
                anim.start()
            }

            // Sync animator start with actual Frame 0 draw so animation is NEVER skipped or clipped
            effectView.onFirstDraw = { startAnimatorOnce("onFirstDraw") }

            wm.addView(effectView, params)
            activeCaptureEffectView = effectView
            activeCaptureEffectAnimator = anim

            val kickstart = Runnable { startAnimatorOnce("kickstart") }
            activeCaptureEffectKickstart = kickstart
            handler.postDelayed(kickstart, 90L)

            val fallbackCleanup = Runnable {
                if (activeCaptureEffectView === effectView) {
                    if (currentScreenshotToken == shotToken) fireHandoffOnce()
                    dismissActiveCaptureEffect()
                }
            }
            activeCaptureEffectCleanup = fallbackCleanup
            handler.postDelayed(fallbackCleanup, OppoScreenshotAnimationMath.FALLBACK_CLEANUP_DELAY_MS + 90L)
        } catch (e: Exception) {
            Log.w(TAG, "OPPO screenshot effect fallback: ${e.message}")
            dismissActiveCaptureEffect()
            fireHandoffOnce()
        }
    }

    private fun vibrateSnap() {
        try {
            val vib = cachedVibrator ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            })?.also { cachedVibrator = it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vib?.vibrate(
                    VibrationEffect.createOneShot(24L, VibrationEffect.DEFAULT_AMPLITUDE),
                    android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH)
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(24L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(24L)
            }
        } catch (_: Exception) {}
    }

    private fun vibrateShutter() {
        vibrateSnap()
    }

    /**
     * Shows preview thumbnail in the vertical middle on the left edge.
     * Features:
     * - Instant appearance (ÙÙŠ Ù„Ø­Ø¸ØªÙ‡Ø§)
     * - Smooth slide/fade in and out
     * - Stays for 5 seconds
     * - Swipe left or swipe up to dismiss with a smooth, premium fling
     * - Tapping thumbnail opens "Open with" chooser with Gallery prominently listed
     * - Tapping Edit opens crop & edit screen
     * - Tapping Share opens share sheet
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun showFloatingPreview(
        shotBitmaps: PendingShotBitmaps,
        fromMorphGlide: Boolean = false
    ) {
        dismissFloatingPreview(animated = false, saveIfPending = false)

        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager) ?: return
        windowManager = wm

        try {
            val cached = prewarmedPreviewView
            prewarmedPreviewView = null
            val view = if (cached != null && cached.parent == null) {
                cached
            } else {
                LayoutInflater.from(this).inflate(R.layout.floating_screenshot_preview, null)
            }

            val ivThumbnail = view.findViewById<ImageView>(R.id.ivThumbnail)
            val thumbnailFrame = view.findViewById<View>(R.id.thumbnailFrame)
            val actionsDock = view.findViewById<View>(R.id.actionsDock)
            val btnShare = view.findViewById<View>(R.id.btnShare)
            val btnEditCrop = view.findViewById<View>(R.id.btnEditCrop)

            // Reset state cleanly in case prewarmedPreviewView is reused
            btnShare.isClickable = true
            btnEditCrop.isClickable = true
            ivThumbnail.isClickable = true
            btnShare.scaleX = 1f; btnShare.scaleY = 1f
            btnEditCrop.scaleX = 1f; btnEditCrop.scaleY = 1f

            // Display GPU-resident hardware bitmap directly — zero scaling, zero upload!
            ivThumbnail.setImageBitmap(shotBitmaps.displayBitmap)

            // Click on Edit icon button - non-blocking launch, keeps original safe in Gallery if user cancels editor!
            btnEditCrop.setOnClickListener {
                val editToken = currentScreenshotToken
                isPendingOpenWith = false
                if (!discardPendingScreenshotSave) {
                    flushPendingScreenshotSave()
                }
                dismissFloatingPreview(animated = false, saveIfPending = false)
                obtainSoftwareBitmapAsync(shotBitmaps) { sw ->
                    openCropEditor(sw, saveToken = editToken)
                }
            }

            // Click on Scroll Screenshot icon button (parent FrameLayout handles click + ripple)
            val btnScrollShot = view.findViewById<View>(R.id.btnScrollShot)
            btnScrollShot?.setOnClickListener {
                Log.w(TAG, "btnScrollShot clicked - discarding initial screenshot")
                vibrate()
                discardPendingScreenshotSave = true
                pendingPreviewShot = null
                isPendingOpenWith = false
                dismissFloatingPreview(animated = false, saveIfPending = false)
                deleteMediaUriAsync(currentSavedUri)
                currentSavedUri = null
                obtainSoftwareBitmapAsync(shotBitmaps) { sw ->
                    startScrollCapture(sw)
                }
            }

            // Click on Screen Record icon button (parent FrameLayout handles click + ripple)
            val btnScreenRecord = view.findViewById<View>(R.id.btnScreenRecord)
            btnScreenRecord?.setOnClickListener {
                Log.w(TAG, "btnScreenRecord clicked - opening region screen recorder WITHOUT saving screenshot")
                vibrate()
                discardPendingScreenshotSave = true
                pendingPreviewShot = null
                isPendingOpenWith = false
                dismissFloatingPreview(animated = false, saveIfPending = false)
                deleteMediaUriAsync(currentSavedUri)
                currentSavedUri = null
                startScreenRecordRegionSelect()
            }

            // Click on Share icon button
            btnShare.setOnClickListener {
                dismissFloatingPreview(animated = true, saveIfPending = false)
                shareScreenshot(shotBitmaps)
            }

            // Click on Thumbnail opens Gallery
            ivThumbnail.setOnClickListener {
                handleThumbnailClick()
                dismissFloatingPreview(animated = true, saveIfPending = false)
            }

            val density = resources.displayMetrics.density
            val previewMetrics = computeFloatingPreviewMetrics(wm)
            val isRtl = ThreeFingerPreferences.isArabicUi(this)
            view.layoutDirection = if (isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR

            val badgeFullscreen = view.findViewById<View>(R.id.badgeFullscreen)

            // Position: Always LEFT gravity matching OppoScreenshotEffectView (0.0px drift in both Arabic & English!)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or (if (isRtl) Gravity.RIGHT else Gravity.LEFT)
                x = previewMetrics.windowX
                y = previewMetrics.windowTop
                windowAnimations = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }

            btnScrollShot?.isClickable = true
            btnScreenRecord?.isClickable = true
            btnScrollShot?.scaleX = 1f; btnScrollShot?.scaleY = 1f
            btnScreenRecord?.scaleX = 1f; btnScreenRecord?.scaleY = 1f

            // Atomic zero-refresh landing handoff: thumbnail mounts at 100% opacity in the exact landed slot
            // (zero double-exposure alpha pulse!), and effectView detaches on the exact VSync floatingPreviewView draws!
            view.animate().cancel()
            thumbnailFrame?.animate()?.cancel()
            badgeFullscreen?.animate()?.cancel()
            actionsDock?.animate()?.cancel()
            view.rotation = 0f
            view.translationY = 0f
            if (fromMorphGlide) {
                view.alpha = 1f
                view.scaleX = 1f
                view.scaleY = 1f
                view.translationX = 0f
                thumbnailFrame?.let { tf ->
                    tf.alpha = 1f
                    tf.scaleX = 1f
                    tf.scaleY = 1f
                }
                badgeFullscreen?.alpha = 0f
                actionsDock?.let { dock ->
                    dock.alpha = 0f
                    dock.translationX = (if (isRtl) 20f else -20f) * density
                    dock.scaleX = 0.92f
                    dock.scaleY = 0.92f
                }
            } else {
                view.alpha = 0f
                view.scaleX = 0.88f
                view.scaleY = 0.88f
                view.translationX = (if (isRtl) 16f else -16f) * density
                thumbnailFrame?.let { tf ->
                    tf.alpha = 1f
                    tf.scaleX = 1f
                    tf.scaleY = 1f
                }
                badgeFullscreen?.alpha = 1f
                actionsDock?.let { dock ->
                    dock.alpha = 1f
                    dock.translationX = 0f
                    dock.scaleX = 1f
                    dock.scaleY = 1f
                }
            }

            wm.addView(view, params)
            floatingPreviewView = view

            if (fromMorphGlide) {
                // Swap out effectView only AFTER floatingPreviewView's first GPU frame is committed & composited
                val handoffToken = currentScreenshotToken
                var effectReleased = false
                val releaseEffectAfterPresent = Runnable {
                    if (!effectReleased) {
                        effectReleased = true
                        if (currentScreenshotToken == handoffToken && floatingPreviewView === view) {
                            dismissActiveCaptureEffect()
                        }
                    }
                }
                view.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (view.viewTreeObserver.isAlive) {
                            view.viewTreeObserver.removeOnPreDrawListener(this)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && view.viewTreeObserver.isAlive) {
                            view.viewTreeObserver.registerFrameCommitCallback {
                                view.postOnAnimation(releaseEffectAfterPresent)
                            }
                        }
                        handler.postDelayed(releaseEffectAfterPresent, 64L)
                        return true
                    }
                })
                badgeFullscreen?.animate()
                    ?.alpha(1f)
                    ?.setDuration(140L)
                    ?.setInterpolator(DecelerateInterpolator(1.6f))
                    ?.start()
                actionsDock?.animate()
                    ?.alpha(1f)
                    ?.translationX(0f)
                    ?.scaleX(1f)
                    ?.scaleY(1f)
                    ?.setDuration(180L)
                    ?.setStartDelay(10L)
                    ?.setInterpolator(DecelerateInterpolator(2.3f))
                    ?.start()
            } else {
                view.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationX(0f)
                    .setDuration(90L)
                    .setInterpolator(DecelerateInterpolator(2.0f))
                    .start()
            }

            // ── IN-PLACE PROGRESSIVE DISSOLVE UNDER FINGER + HOLD ON THUMBNAIL TO COPY ──
            var downTime = 0L
            var startRawX = 0f
            var startRawY = 0f
            var isDragging = false
            var dismissedThisTouch = false
            var longPressTriggered = false
            val touchSlop = 4f * density
            val thumbnailDragSlop = 10f * density
            val longPressHoldMs = 260L
            val preEncodeLeadMs = 115L
            val fullFadeDistance = 50f * density
            val releaseDismissThreshold = 15f * density
            val flickMinDistance = 8f * density
            val flickSpeedPxPerSec = 220f * density
            var preEncodeClipRunnable: Runnable? = null

            fun cancelPendingLongPress() {
                preEncodeClipRunnable?.let {
                    handler.removeCallbacks(it)
                    preEncodeClipRunnable = null
                }
                previewLongPressCopyRunnable?.let {
                    handler.removeCallbacks(it)
                    previewLongPressCopyRunnable = null
                }
            }

            fun restoreThumbnailScale() {
                thumbnailFrame?.let { tf ->
                    if (tf.scaleX != 1f || tf.scaleY != 1f) {
                        tf.animate().cancel()
                        tf.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator(2.0f))
                            .start()
                    }
                }
            }

            fun triggerInPlaceFadeOut(curDx: Float, curDy: Float) {
                if (dismissedThisTouch) return
                dismissedThisTouch = true
                cancelPendingLongPress()
                dismissPreviewRunnable?.let { handler.removeCallbacks(it) }
                btnShare.isClickable = false
                btnEditCrop.isClickable = false
                btnScrollShot?.isClickable = false
                btnScreenRecord?.isClickable = false
                ivThumbnail.isClickable = false

                // Immediately make window pass-through so underlying app receives touches with 0ms wait
                try {
                    params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    wm.updateViewLayout(view, params)
                } catch (_: Exception) {}

                val subtleX = (curDx * 0.18f).coerceIn(-12f * density, 12f * density)
                val subtleY = (curDy * 0.12f).coerceIn(-8f * density, 8f * density)
                val remainingAlpha = view.alpha.coerceIn(0f, 1f)
                val animDuration = (remainingAlpha * 75f).toLong().coerceIn(25L, 75L)

                view.animate().cancel()
                view.animate()
                    .alpha(0f)
                    .scaleX(0.68f)
                    .scaleY(0.68f)
                    .rotation(0f)
                    .translationX(subtleX)
                    .translationY(subtleY)
                    .setDuration(animDuration)
                    .setInterpolator(DecelerateInterpolator(1.8f))
                    .withEndAction {
                        dismissFloatingPreview(animated = false)
                    }
                    .start()
            }

            val swipeTouchListener = View.OnTouchListener { v, event ->
                val isActionBtn = (v === btnShare || v === btnEditCrop || v === btnScrollShot || v === btnScreenRecord)
                val isThumbnailTarget = (v === ivThumbnail || v.id == R.id.thumbnailFrame)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val now = SystemClock.uptimeMillis()
                        downTime = now
                        startRawX = event.rawX
                        startRawY = event.rawY
                        isDragging = false
                        dismissedThisTouch = false
                        longPressTriggered = false
                        cancelPendingLongPress()
                        recyclePreviewVelocityTracker()
                        activePreviewVelocityTracker = android.view.VelocityTracker.obtain().also { vt ->
                            vt.addMovement(event)
                        }
                        dismissPreviewRunnable?.let { handler.removeCallbacks(it) }
                        if (activeCaptureEffectView != null) {
                            dismissActiveCaptureEffect()
                        }
                        thumbnailFrame?.let { tf ->
                            if (tf.alpha < 1f) {
                                tf.animate().cancel()
                                tf.alpha = 1f
                            }
                        }
                        actionsDock?.let { dock ->
                            if (dock.alpha < 1f || dock.translationX != 0f || dock.scaleX != 1f) {
                                dock.animate().cancel()
                                dock.alpha = 1f
                                dock.translationX = 0f
                                dock.scaleX = 1f
                                dock.scaleY = 1f
                            }
                        }
                        if (view.alpha < 1f || view.scaleX != 1f || view.translationX != 0f || view.translationY != 0f) {
                            view.animate().cancel()
                            view.translationX = 0f
                            view.translationY = 0f
                            view.rotation = 0f
                            view.alpha = 1f
                            view.scaleX = 1f
                            view.scaleY = 1f
                        }
                        if (isActionBtn) {
                            v.isPressed = true
                            v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(60L).start()
                        } else if (isThumbnailTarget) {
                            // Subtle press-in while holding on the screenshot thumbnail
                            thumbnailFrame?.animate()?.cancel()
                            thumbnailFrame?.animate()
                                ?.scaleX(0.95f)
                                ?.scaleY(0.95f)
                                ?.setDuration(110L)
                                ?.setInterpolator(DecelerateInterpolator(1.8f))
                                ?.start()

                            // Speculatively pre-encode fast JPEG92 at 115ms of steady hold (after normal tap window),
                            // so by 260ms when long-press confirms, the URI is ALREADY on disk (<1ms instant clipboard set!).
                            val preEncodeTask = Runnable {
                                preEncodeClipRunnable = null
                                if (floatingPreviewView !== view || dismissedThisTouch || isDragging) return@Runnable
                                preEncodeShotForClipboard(shotBitmaps)
                            }
                            preEncodeClipRunnable = preEncodeTask
                            handler.postDelayed(preEncodeTask, preEncodeLeadMs)

                            val holdCopyTask = Runnable {
                                previewLongPressCopyRunnable = null
                                if (floatingPreviewView !== view || dismissedThisTouch || isDragging) return@Runnable
                                longPressTriggered = true
                                vibrateCopyConfirmAsync()

                                // Satisfying confirmation pop on the thumbnail
                                thumbnailFrame?.let { tf ->
                                    tf.animate().cancel()
                                    tf.animate()
                                        .scaleX(1.06f)
                                        .scaleY(1.06f)
                                        .setDuration(65L)
                                        .setInterpolator(DecelerateInterpolator(2.0f))
                                        .withEndAction {
                                            tf.animate()
                                                .scaleX(1f)
                                                .scaleY(1f)
                                                .setDuration(75L)
                                                .start()
                                        }
                                        .start()
                                }

                                copyScreenshotToClipboard(shotBitmaps)

                                // Dismiss preview swiftly right after the tactile confirmation beat so user can paste immediately
                                dismissPreviewRunnable?.let { handler.removeCallbacks(it) }
                                dismissPreviewRunnable = Runnable {
                                    dismissFloatingPreview(animated = true, saveIfPending = true)
                                }
                                handler.postDelayed(dismissPreviewRunnable!!, 95L)
                            }
                            previewLongPressCopyRunnable = holdCopyTask
                            handler.postDelayed(holdCopyTask, longPressHoldMs)
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dismissedThisTouch || longPressTriggered) return@OnTouchListener true
                        activePreviewVelocityTracker?.addMovement(event)
                        val dx = event.rawX - startRawX
                        val dy = event.rawY - startRawY
                        val distance = sqrt(dx * dx + dy * dy)
                        val activeSlop = if (isThumbnailTarget) thumbnailDragSlop else touchSlop

                        if (!isDragging && distance > activeSlop) {
                            isDragging = true
                            cancelPendingLongPress()
                            restoreThumbnailScale()
                            if (isActionBtn) {
                                v.isPressed = false
                                v.animate().scaleX(1f).scaleY(1f).setDuration(60L).start()
                            }
                        }
                        if (isDragging) {
                            // Dissolve & shrink progressively 100% -> 0% right under the finger without wandering down the screen
                            val effectiveDist = (distance - activeSlop).coerceAtLeast(0f)
                            val progress = (effectiveDist / fullFadeDistance).coerceIn(0f, 1f)
                            view.translationX = (dx * 0.16f).coerceIn(-10f * density, 10f * density)
                            view.translationY = (dy * 0.10f).coerceIn(-7f * density, 7f * density)
                            view.rotation = 0f
                            view.alpha = (1f - progress).coerceIn(0f, 1f)
                            val s = 1f - (progress * 0.30f)
                            view.scaleX = s
                            view.scaleY = s

                            if (progress >= 0.96f) {
                                recyclePreviewVelocityTracker()
                                dismissedThisTouch = true
                                dismissPreviewRunnable?.let { handler.removeCallbacks(it) }
                                dismissFloatingPreview(animated = false)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cancelPendingLongPress()
                        if (isActionBtn) {
                            v.isPressed = false
                            v.animate().scaleX(1f).scaleY(1f).setDuration(75L).start()
                        } else if (isThumbnailTarget && !longPressTriggered) {
                            restoreThumbnailScale()
                        }
                        if (dismissedThisTouch || longPressTriggered) {
                            recyclePreviewVelocityTracker()
                            return@OnTouchListener true
                        }
                        var vx = 0f
                        var vy = 0f
                        activePreviewVelocityTracker?.let { vt ->
                            try {
                                vt.addMovement(event)
                                vt.computeCurrentVelocity(1000)
                                vx = vt.xVelocity
                                vy = vt.yVelocity
                            } catch (_: Exception) {}
                        }
                        recyclePreviewVelocityTracker()

                        val duration = SystemClock.uptimeMillis() - downTime
                        val dx = event.rawX - startRawX
                        val dy = event.rawY - startRawY
                        val distance = sqrt(dx * dx + dy * dy)
                        val speed = sqrt(vx * vx + vy * vy)
                        val isFastFlick = distance >= flickMinDistance && speed >= flickSpeedPxPerSec

                        if (isDragging && (distance >= releaseDismissThreshold || isFastFlick)) {
                            triggerInPlaceFadeOut(dx, dy)
                        } else if (!isDragging && event.actionMasked == MotionEvent.ACTION_UP && duration < 500L && distance < (12f * density)) {
                            if (isActionBtn) {
                                v.performClick()
                            } else if (isThumbnailTarget) {
                                ivThumbnail.performClick()
                            }
                        } else {
                            // Smooth snap-back to full opacity in place
                            view.animate().cancel()
                            view.animate()
                                .translationX(0f)
                                .translationY(0f)
                                .rotation(0f)
                                .alpha(1f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(80L)
                                .setInterpolator(DecelerateInterpolator(2.0f))
                                .start()

                            val previewStayMs = ThreeFingerPreferences.previewDurationMs.coerceIn(2000L, 6000L)
                            dismissPreviewRunnable = Runnable { dismissFloatingPreview(animated = true) }
                            handler.postDelayed(dismissPreviewRunnable!!, previewStayMs)
                        }
                        true
                    }
                    else -> false
                }
            }
            view.setOnTouchListener(swipeTouchListener)
            ivThumbnail.setOnTouchListener(swipeTouchListener)
            thumbnailFrame?.setOnTouchListener(swipeTouchListener)
            actionsDock?.setOnTouchListener(swipeTouchListener)
            btnShare.setOnTouchListener(swipeTouchListener)
            btnEditCrop.setOnTouchListener(swipeTouchListener)
            btnScrollShot?.setOnTouchListener(swipeTouchListener)
            btnScreenRecord?.setOnTouchListener(swipeTouchListener)

            // Auto dismiss after user-configured duration (default 4 seconds)
            val previewStayMs = ThreeFingerPreferences.previewDurationMs.coerceIn(2000L, 6000L)
            dismissPreviewRunnable = Runnable {
                dismissFloatingPreview(animated = true)
            }
            handler.postDelayed(dismissPreviewRunnable!!, previewStayMs)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to display floating screenshot preview", e)
        }
    }

    private fun recyclePreviewVelocityTracker() {
        val vt = activePreviewVelocityTracker ?: return
        activePreviewVelocityTracker = null
        try { vt.recycle() } catch (_: Exception) {}
    }

    private fun dismissFloatingPreview(animated: Boolean = true, saveIfPending: Boolean = true) {
        previewLongPressCopyRunnable?.let {
            handler.removeCallbacks(it)
            previewLongPressCopyRunnable = null
        }
        dismissPreviewRunnable?.let {
            handler.removeCallbacks(it)
            dismissPreviewRunnable = null
        }
        recyclePreviewVelocityTracker()
        if (saveIfPending && !discardPendingScreenshotSave) {
            flushPendingScreenshotSave()
        }
        val view = floatingPreviewView ?: return
        floatingPreviewView = null
        fun detachTouchListeners(v: View) {
            try {
                v.setOnTouchListener(null)
                v.findViewById<View>(R.id.ivThumbnail)?.setOnTouchListener(null)
                v.findViewById<View>(R.id.thumbnailFrame)?.setOnTouchListener(null)
                v.findViewById<View>(R.id.actionsDock)?.setOnTouchListener(null)
                v.findViewById<View>(R.id.btnShare)?.setOnTouchListener(null)
                v.findViewById<View>(R.id.btnEditCrop)?.setOnTouchListener(null)
                v.findViewById<View>(R.id.btnScrollShot)?.setOnTouchListener(null)
                v.findViewById<View>(R.id.btnScreenRecord)?.setOnTouchListener(null)
            } catch (_: Exception) {}
        }
        fun cleanPreviewViewReferences(v: View) {
            try {
                detachTouchListeners(v)
                v.findViewById<ImageView>(R.id.ivThumbnail)?.apply {
                    setImageDrawable(null)
                    setOnClickListener(null)
                }
                v.findViewById<View>(R.id.btnShare)?.setOnClickListener(null)
                v.findViewById<View>(R.id.btnEditCrop)?.setOnClickListener(null)
                v.findViewById<View>(R.id.btnScrollShot)?.setOnClickListener(null)
                v.findViewById<View>(R.id.btnScreenRecord)?.setOnClickListener(null)
            } catch (_: Exception) {}
            if (floatingPreviewView == null && prewarmedPreviewView == null && !isInstaPayPaused) {
                schedulePrewarmedPreviewReplenish()
            }
        }
        // Detach touch listeners BEFORE updateViewLayout(FLAG_NOT_TOUCHABLE) / removeViewImmediate
        // so synthetic ACTION_CANCEL never touches a recycled VelocityTracker!
        detachTouchListeners(view)
        if (animated && view.isAttachedToWindow) {
            view.findViewById<View>(R.id.btnShare)?.isClickable = false
            view.findViewById<View>(R.id.btnEditCrop)?.isClickable = false
            view.findViewById<View>(R.id.btnScrollShot)?.isClickable = false
            view.findViewById<View>(R.id.btnScreenRecord)?.isClickable = false
            view.findViewById<View>(R.id.ivThumbnail)?.isClickable = false
            try {
                val lp = view.layoutParams as? WindowManager.LayoutParams
                if (lp != null) {
                    lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    windowManager?.updateViewLayout(view, lp)
                }
            } catch (_: Exception) {}
            val forceRemove = Runnable {
                try { windowManager?.removeViewImmediate(view) } catch (_: Exception) {}
                cleanPreviewViewReferences(view)
            }
            handler.postDelayed(forceRemove, 260L)
            val exitSlideX = -130f * resources.displayMetrics.density
            view.animate().cancel()
            view.animate()
                .alpha(0f)
                .translationX(exitSlideX)
                .scaleX(0.92f)
                .scaleY(0.92f)
                .rotation(0f)
                .translationY(0f)
                .setDuration(210L)
                .setInterpolator(AccelerateInterpolator(1.5f))
                .withEndAction {
                    handler.removeCallbacks(forceRemove)
                    forceRemove.run()
                }
                .start()
        } else {
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: Exception) {}
            cleanPreviewViewReferences(view)
        }
    }

    private fun vibrateCopyConfirmAsync() {
        try {
            if (!feedbackExecutor.isShutdown) {
                feedbackExecutor.execute { vibrateCopyConfirm() }
            }
        } catch (_: Exception) {}
    }

    private fun vibrateCopyConfirm() {
        try {
            val vib = cachedVibrator ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            })?.also { cachedVibrator = it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Crisp double-tick haptic so user immediately feels hold-to-copy confirmed
                val effect = VibrationEffect.createWaveform(
                    longArrayOf(0L, 18L, 38L, 26L),
                    intArrayOf(0, 175, 0, 235),
                    -1
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    vib?.vibrate(
                        effect,
                        android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH)
                    )
                } else {
                    vib?.vibrate(effect)
                }
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(32L)
            }
        } catch (_: Exception) {}
    }

    private fun writeFastClipboardShotJpeg(swBitmap: Bitmap): Pair<Uri?, String?> {
        val shareDir = File(cacheDir, "shared").apply { mkdirs() }
        val clipFile = File(shareDir, "clip_shot_${System.currentTimeMillis()}.jpg")
        val ok = java.io.BufferedOutputStream(FileOutputStream(clipFile), 65536).use { out ->
            val compressed = swBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            out.flush()
            compressed
        }
        if (!ok) {
            try { clipFile.delete() } catch (_: Exception) {}
            return Pair(null, null)
        }
        val uri = FileProvider.getUriForFile(
            this@ThreeFingerAccessibilityService,
            "${packageName}.fileprovider",
            clipFile
        )
        return Pair(uri, clipFile.name)
    }

    private fun pruneOldClipShotsAsync(keepFileName: String?) {
        executeSaveTask {
            try {
                val shareDir = File(cacheDir, "shared")
                if (!shareDir.exists()) return@executeSaveTask
                shareDir.listFiles { _, name ->
                    name.startsWith("clip_shot_") && name != keepFileName
                }?.sortedByDescending { it.lastModified() }
                    ?.drop(1)
                    ?.forEach { old -> try { old.delete() } catch (_: Exception) {} }
            } catch (_: Exception) {}
        }
    }

    private fun preEncodeShotForClipboard(shotBitmaps: PendingShotBitmaps) {
        if (shotBitmaps.preEncodeStarted || shotBitmaps.preEncodedClipUri != null) return
        val readyBmp = shotBitmaps.peekSoftwareBitmap() ?: return
        shotBitmaps.preEncodeStarted = true
        executeClipboardTask {
            try {
                if (shotBitmaps.preEncodedClipUri != null || readyBmp.isRecycled) return@executeClipboardTask
                val (uri, fileName) = writeFastClipboardShotJpeg(readyBmp)
                if (uri != null) {
                    shotBitmaps.preEncodedClipUri = uri
                    pruneOldClipShotsAsync(fileName)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun commitClipboardUriAndShowPopup(uri: Uri?, previewBitmap: Bitmap?) {
        if (uri == null) {
            showCopiedScreenshotPopup(
                previewBitmap = null,
                messageResId = R.string.popup_screenshot_copy_failed,
                isSuccess = false
            )
            return
        }
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            if (cm == null) {
                showCopiedScreenshotPopup(null, R.string.popup_screenshot_copy_failed, isSuccess = false)
                return
            }
            val clip = ClipData.newUri(contentResolver, "Screenshot", uri)
            cm.setPrimaryClip(clip)
            val mime = if (clip.description.mimeTypeCount > 0) clip.description.getMimeType(0) else "unknown"
            Log.w(TAG, "📋 Screenshot copied to clipboard: uri=$uri mime=$mime")
            // Android 13+ (API 33+) shows the system clipboard preview popup automatically on setPrimaryClip;
            // only display our custom floating popup on Android <= 12 so the user NEVER sees 2 popups at once!
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                showCopiedScreenshotPopup(
                    previewBitmap = previewBitmap,
                    messageResId = R.string.popup_screenshot_copied,
                    isSuccess = true
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "ClipboardManager.setPrimaryClip failed", t)
            showCopiedScreenshotPopup(null, R.string.popup_screenshot_copy_failed, isSuccess = false)
        }
    }

    /**
     * Copies the captured screenshot as a high-speed SIMD JPEG92 content:// URI via FileProvider
     * into the system ClipboardManager (<1ms if speculatively pre-encoded during hold, ~14ms otherwise).
     */
    private fun copyScreenshotToClipboard(shotBitmaps: PendingShotBitmaps) {
        // Instant <1ms fast path when speculative pre-encode finished during the hold gesture!
        val readyUri = shotBitmaps.preEncodedClipUri
        if (readyUri != null) {
            commitClipboardUriAndShowPopup(readyUri, shotBitmaps.displayBitmap)
            return
        }

        val submitted = executeClipboardTask {
            var copiedUri: Uri? = shotBitmaps.preEncodedClipUri
            var keepName: String? = null
            if (copiedUri == null) {
                try {
                    val swBitmap = shotBitmaps.awaitSoftwareBitmap(1500L)
                    if (swBitmap != null && !swBitmap.isRecycled) {
                        val (uri, fname) = writeFastClipboardShotJpeg(swBitmap)
                        copiedUri = uri
                        keepName = fname
                        if (uri != null) shotBitmaps.preEncodedClipUri = uri
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed preparing screenshot for clipboard", t)
                }
            }

            val finalUri = copiedUri
            val finalKeep = keepName
            handler.postAtFrontOfQueue {
                commitClipboardUriAndShowPopup(finalUri, shotBitmaps.displayBitmap)
                if (finalKeep != null) pruneOldClipShotsAsync(finalKeep)
            }
        }
        if (!submitted) {
            showCopiedScreenshotPopup(null, R.string.popup_screenshot_copy_failed, isSuccess = false)
        }
    }

    private fun showCopiedScreenshotPopup(
        previewBitmap: Bitmap?,
        messageResId: Int = R.string.popup_screenshot_copied,
        isSuccess: Boolean = true
    ) {
        dismissCopiedPopup(animated = false)
        if (isInstaPayPaused) return
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager) ?: return
        windowManager = wm

        try {
            val popupView = LayoutInflater.from(this).inflate(R.layout.floating_copied_popup, null)
            val ivThumb = popupView.findViewById<ImageView>(R.id.ivCopiedThumb)
            val ivBadge = popupView.findViewById<ImageView>(R.id.ivCopiedBadge)
            val tvMessage = popupView.findViewById<TextView>(R.id.tvCopiedMessage)

            tvMessage.setText(messageResId)
            if (isSuccess && previewBitmap != null && !previewBitmap.isRecycled) {
                ivThumb.visibility = View.VISIBLE
                ivThumb.setImageBitmap(previewBitmap)
                ivBadge.visibility = View.VISIBLE
            } else {
                ivThumb.visibility = View.GONE
                ivBadge.visibility = if (isSuccess) View.VISIBLE else View.GONE
            }

            val density = resources.displayMetrics.density
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = getBottomNavBarInsetPx(wm) + (38f * density).toInt()
                windowAnimations = 0
            }

            popupView.alpha = 0f
            popupView.translationY = 22f * density
            popupView.scaleX = 0.90f
            popupView.scaleY = 0.90f

            wm.addView(popupView, params)
            copiedPopupView = popupView

            popupView.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(175L)
                .setInterpolator(DecelerateInterpolator(2.2f))
                .start()

            val hideTask = Runnable {
                dismissCopiedPopup(animated = true)
            }
            dismissCopiedPopupRunnable = hideTask
            handler.postDelayed(hideTask, 1700L)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed showing copied screenshot popup", t)
        }
    }

    private fun dismissCopiedPopup(animated: Boolean = true) {
        dismissCopiedPopupRunnable?.let {
            handler.removeCallbacks(it)
            dismissCopiedPopupRunnable = null
        }
        val view = copiedPopupView ?: return
        copiedPopupView = null
        fun cleanupView(v: View) {
            try { v.findViewById<ImageView>(R.id.ivCopiedThumb)?.setImageDrawable(null) } catch (_: Exception) {}
        }
        if (animated && view.isAttachedToWindow) {
            val density = resources.displayMetrics.density
            val forceRemove = Runnable {
                try { windowManager?.removeViewImmediate(view) } catch (_: Exception) {}
                cleanupView(view)
            }
            handler.postDelayed(forceRemove, 240L)
            view.animate().cancel()
            view.animate()
                .alpha(0f)
                .translationY(14f * density)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(180L)
                .setInterpolator(AccelerateInterpolator(1.5f))
                .withEndAction {
                    handler.removeCallbacks(forceRemove)
                    forceRemove.run()
                }
                .start()
        } else {
            try { windowManager?.removeViewImmediate(view) } catch (_: Exception) {}
            cleanupView(view)
        }
    }

    private fun handleThumbnailClick() {
        val uri = currentSavedUri
        if (uri != null) {
            launchOpenWith(uri)
        } else {
            isPendingOpenWith = true
            flushPendingScreenshotSave()
        }
    }

    /**
     * Opens "Open with" chooser with Gallery guaranteed as an option
     */
    private fun launchOpenWith(uri: Uri) {
        // Specific intent for device gallery (temporary scoped read grant via ClipData + FLAG_GRANT_READ_URI_PERMISSION)
        val galleryIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/*")
            setPackage("com.gallery20")
            clipData = ClipData.newRawUri("screenshot", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        // Generic view intent
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/*")
            clipData = ClipData.newRawUri("screenshot", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        // Create "Open with" chooser with Gallery prominently added
        val chooser = Intent.createChooser(viewIntent, getString(R.string.chooser_open_with)).apply {
            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(galleryIntent))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        try {
            startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start chooser", e)
            try {
                startActivity(viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                try {
                    startActivity(galleryIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
            }
        }
    }

    private fun launchShareUriIntent(uri: Uri, mimeType: String): Boolean {
        return try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(shareIntent, getString(R.string.chooser_share_screenshot)).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(chooser)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share via uri=$uri", e)
            false
        }
    }

    private fun shareTempJpegFallback(shotBitmaps: PendingShotBitmaps) {
        executeSaveTask {
            try {
                val bitmap = shotBitmaps.awaitSoftwareBitmap(1500L) ?: return@executeSaveTask
                val shareDir = File(cacheDir, "shared").apply { mkdirs() }
                val tempFile = File(shareDir, "shared_temp_${System.currentTimeMillis()}.jpg")
                shareDir.listFiles { _, name -> name.startsWith("shared_temp_") && name != tempFile.name }?.forEach {
                    try { it.delete() } catch (_: Exception) {}
                }
                val compressed = FileOutputStream(tempFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                if (!compressed) {
                    try { tempFile.delete() } catch (_: Exception) {}
                    return@executeSaveTask
                }
                val tempUri = FileProvider.getUriForFile(
                    this@ThreeFingerAccessibilityService,
                    "${packageName}.fileprovider",
                    tempFile
                )
                handler.post {
                    launchShareUriIntent(tempUri, "image/jpeg")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed sharing temp JPEG fallback", e)
            }
        }
    }

    private fun shareScreenshot(shotBitmaps: PendingShotBitmaps) {
        val uri = currentSavedUri
        if (uri != null) {
            if (launchShareUriIntent(uri, "image/jpeg")) return
        }

        if (pendingPreviewShot != null || isSaveInFlight) {
            flushPendingScreenshotSave { savedUri ->
                if (savedUri == null || !launchShareUriIntent(savedUri, "image/jpeg")) {
                    shareTempJpegFallback(shotBitmaps)
                }
            }
            return
        }

        shareTempJpegFallback(shotBitmaps)
    }

    private fun openCropEditor(bitmap: Bitmap, saveToken: Long = 0L) {
        CropScreenshotActivity.pendingBitmap = bitmap
        CropScreenshotActivity.pendingReplaceUri = currentSavedUri
        CropScreenshotActivity.pendingSaveToken = saveToken

        val intent = Intent(this, CropScreenshotActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start CropScreenshotActivity", e)
            if (CropScreenshotActivity.pendingBitmap === bitmap) {
                CropScreenshotActivity.pendingBitmap = null
                CropScreenshotActivity.pendingReplaceUri = null
            }
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap): Uri? {
        val filename = "Screenshot_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Screenshots")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null

        try {
            val ok = contentResolver.openOutputStream(uri)?.use { stream ->
                val compressed = bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
                stream.flush()
                compressed
            } ?: throw java.io.IOException("Failed to open MediaStore output stream")

            if (!ok) {
                throw java.io.IOException("Bitmap.compress returned false")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            return uri
        } catch (t: Throwable) {
            try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            throw t
        }
    }

    private fun vibrate() {
        vibrateSnap()
    }

    // â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•
    // CONVEYOR BELT AUTO-SCROLL SCREENSHOT (Ø³ÙŠØ± Ù…ØªØ­Ø±Ùƒ Ù…Ø³ØªÙ…Ø±)
    // â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•

    @Volatile private var isScrollActive = false
    @Volatile private var isScrollGestureInFlight = false
    @Volatile private var scrollGestureSettledElapsedMs = 0L
    @Volatile private var scrollBarRemovedElapsedMs = 0L
    @Volatile private var scrollBarSafeTopPx = 0
    @Volatile private var scrollTargetPackage: String = ""
    private var consecutiveIdenticalFrames = 0
    private var scrollMismatchRetries = 0
    // Fraction of screen height the conveyor swipe travels; auto-tuned from measured scroll deltas.
    @Volatile private var conveyorSwipeFrac = 0.30f
    private var scrollRateLimitRetries = 0
    private var estimatedScrollHeight = 0
    private var conveyorSegmentIndex = 0
    private var activeConveyorStroke: GestureDescription.StrokeDescription? = null
    @Volatile private var isFrameCaptureInFlight = false
    private val scrollBitmapLock = Any()
    // Cached per-frame scroll deltas & safeBarTop measured live during capture so stitchBitmaps skips O(N) re-matching!
    private val scrollFrameDeltas = mutableListOf<Int>()
    private val scrollFrameBarCaps = mutableListOf<Int>()

    // 4-zone invisible touch shield: blocks accidental human taps across >98% of the screen while
    // leaving a permanently open 12px (~4dp) vertical gesture channel at x = midX so synthetic
    // scroll swipes NEVER race with WindowManager/SurfaceFlinger FLAG_NOT_TOUCHABLE relayout!
    private val scrollTouchShieldViews = mutableListOf<View>()
    private var lastShieldPulseElapsedMs = 0L

    @SuppressLint("ClickableViewAccessibility")
    private fun addScrollTouchBlockers(wm: WindowManager, screenW: Int, screenH: Int) {
        removeScrollTouchBlockers()
        if (screenW < 64 || screenH < 240) return
        val midX = screenW / 2
        val slitHalfW = 6
        val slitLeft = (midX - slitHalfW).coerceAtLeast(0)
        val slitRight = (midX + slitHalfW).coerceAtMost(screenW)
        val slitTop = (screenH * 0.14f).toInt().coerceIn(0, screenH - 16)
        val slitBot = minOf((screenH * 0.78f).toInt(), effectiveScrollBarSafeTopPx(screenH) - 8)
            .coerceIn(slitTop + 16, screenH)

        val swallowTouch = View.OnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastShieldPulseElapsedMs > 280L) {
                    lastShieldPulseElapsedMs = now
                    captureBottomBarView?.let { bar ->
                        bar.animate().cancel()
                        bar.animate().scaleX(1.06f).scaleY(1.06f).setDuration(80L)
                            .withEndAction {
                                bar.animate().scaleX(1f).scaleY(1f).setDuration(100L).start()
                            }.start()
                    }
                }
            }
            true
        }

        fun mountShield(x: Int, y: Int, w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            val shield = View(this).apply {
                background = null
                setOnTouchListener(swallowTouch)
            }
            val lp = WindowManager.LayoutParams(
                w,
                h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                this.x = x
                this.y = y
                windowAnimations = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }
            try {
                wm.addView(shield, lp)
                scrollTouchShieldViews.add(shield)
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding scroll touch shield: ${e.message}")
            }
        }

        // Mounted BEFORE captureBottomBarView so the Stop & X pill always has higher Z-order!
        // Notice there is NO 5th window over [slitLeft..slitRight, slitTop..slitBot]: the narrow 12px
        // channel is always pass-through so synthetic scroll gestures can NEVER be swallowed by our own shield.
        mountShield(0, 0, screenW, slitTop)
        mountShield(0, slitBot, screenW, screenH - slitBot)
        mountShield(0, slitTop, slitLeft, slitBot - slitTop)
        mountShield(slitRight, slitTop, screenW - slitRight, slitBot - slitTop)
    }

    private fun removeScrollTouchBlockers() {
        if (scrollTouchShieldViews.isEmpty()) return
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
        val snapshot = ArrayList(scrollTouchShieldViews)
        scrollTouchShieldViews.clear()
        for (v in snapshot) {
            try {
                wm?.removeViewImmediate(v)
            } catch (_: Exception) {
                try { wm?.removeView(v) } catch (_: Exception) {}
            }
        }
    }

    private fun startScrollCapture(initialBitmap: Bitmap) {
        if (isScrollCapturing) return
        resetVolumeKeyTracking()
        val session = ++scrollSessionToken
        isScrollCapturing = true
        isScrollActive = true
        recomputeInteractiveWindowsState()
        // Pre-warm on-demand GestureBridge during the 120ms bar settle window so step #1 fires with 0ms wait!
        GestureBridgeAccessibilityService.acquireAndRun(this, timeoutMs = 1500L, leaseMs = 15_000L) {}
        isScrollGestureInFlight = false
        scrollGestureSettledElapsedMs = SystemClock.elapsedRealtime()
        scrollBarRemovedElapsedMs = 0L
        scrollTargetPackage = currentTopPackage
        consecutiveIdenticalFrames = 0
        scrollMismatchRetries = 0
        conveyorSwipeFrac = 0.30f
        scrollRateLimitRetries = 0
        estimatedScrollHeight = initialBitmap.height
        conveyorFailureCount = 0
        conveyorSegmentIndex = 0
        activeConveyorStroke = null
        isFrameCaptureInFlight = false
        synchronized(scrollBitmapLock) {
            scrollBitmaps.clear()
            scrollBitmaps.add(initialBitmap)
            scrollFrameDeltas.clear()
            scrollFrameDeltas.add(0)
            scrollFrameBarCaps.clear()
            scrollFrameBarCaps.add(0)
        }

        val density = resources.displayMetrics.density
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager) ?: run {
            cancelScrollCapture()
            return
        }
        windowManager = wm
        try {
            val (screenW, screenH) = currentScreenSize(wm)
            val navInsetPx = getBottomNavBarInsetPx(wm)
            // Conservative upper bound above the Stop/X bar + elevation shadow until exact layout coordinates arrive
            scrollBarSafeTopPx = (screenH - navInsetPx - (112 * density).toInt())
                .coerceIn((screenH * 0.62f).toInt(), (screenH * 0.84f).toInt())

            // 1. Mount invisible 5-zone touch shield FIRST so all screen taps are blocked while Stop/X stays clickable on top!
            addScrollTouchBlockers(wm, screenW, screenH)

            // 2. Mount floating Stop & Cancel pill ABOVE the touch shield
            val themedContext = ContextThemeWrapper(this, R.style.Theme_ThreeFingerShot)
            val inflater = LayoutInflater.from(themedContext)
            val bottomBar = inflater.inflate(R.layout.layout_scroll_capture_bar, null)
            val btnScrollStop = bottomBar.findViewById<View>(R.id.btnScrollStop)
            val btnScrollCancel = bottomBar.findViewById<View>(R.id.btnScrollCancel)
            btnScrollStop.setOnClickListener { v ->
                if (!v.isEnabled || scrollSessionToken != session) return@setOnClickListener
                Log.w(TAG, "STOP clicked by user!")
                vibrate()
                v.isEnabled = false
                btnScrollCancel.isEnabled = false
                isScrollActive = false
                isScrollCapturing = false
                hideAndRemoveScrollBottomBar()
                finishScrollCapture(session)
            }

            btnScrollCancel.setOnClickListener { v ->
                if (!v.isEnabled || scrollSessionToken != session) return@setOnClickListener
                Log.w(TAG, "Cancel clicked by user!")
                vibrate()
                v.isEnabled = false
                btnScrollStop.isEnabled = false
                hideAndRemoveScrollBottomBar()
                cancelScrollCapture()
            }

            val barParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = navInsetPx + (18 * density).toInt()
                windowAnimations = 0
            }

            wm.addView(bottomBar, barParams)
            captureBottomBarView = bottomBar
            bottomBar.viewTreeObserver.addOnGlobalLayoutListener(
                object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                    override fun onGlobalLayout() {
                        if (bottomBar.viewTreeObserver.isAlive) {
                            bottomBar.viewTreeObserver.removeOnGlobalLayoutListener(this)
                        }
                        if (captureBottomBarView !== bottomBar) return
                        val loc = IntArray(2)
                        bottomBar.getLocationOnScreen(loc)
                        if (loc[1] > screenH / 2) {
                            // Subtract 22dp margin to clear the pill's 12dp elevation shadow halo completely!
                            val exactSafeTop = (loc[1] - (22 * density).toInt())
                                .coerceIn((screenH * 0.55f).toInt(), (screenH * 0.85f).toInt())
                            if (exactSafeTop < scrollBarSafeTopPx) {
                                scrollBarSafeTopPx = exactSafeTop
                            }
                            Log.d(TAG, "Measured scroll Stop bar top=${loc[1]}px -> scrollBarSafeTopPx=$scrollBarSafeTopPx")
                        }
                    }
                }
            )

            // Start the continuous conveyor scroll loop after 120ms
            handler.postDelayed({
                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                    performConveyorStep(session)
                }
            }, 120L)

        } catch (e: Exception) {
            Log.e(TAG, "Error starting scroll capture", e)
            cancelScrollCapture()
        }
    }

    /**
     * Human-like slow, calm, steady downward glide
     * Performs a discrete gentle swipe, then lifts touch so Android NEVER stretches into overscroll.
     */
    private fun handleConveyorTransientFailure(reason: String, session: Long) {
        if (scrollSessionToken != session) return
        conveyorFailureCount++
        Log.w(TAG, "Conveyor step transient failure ($reason) count=$conveyorFailureCount/8")
        if (conveyorFailureCount >= 8) {
            isScrollCapturing = false
            isScrollActive = false
            handler.post {
                if (scrollSessionToken != session) return@post
                val count = synchronized(scrollBitmapLock) { scrollBitmaps.size }
                if (count > 1) {
                    finishScrollCapture(session)
                } else {
                    cancelScrollCapture()
                }
            }
            return
        }
        if (isScrollCapturing && isScrollActive) {
            handler.postDelayed({ performConveyorStep(session) }, 60L)
        }
    }

    private fun performConveyorStep(session: Long) {
        if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) return

        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
        val (screenWInt, screenHInt) = if (wm != null) {
            currentScreenSize(wm)
        } else {
            Pair(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        }
        val midX = (screenWInt / 2).toFloat()
        val screenH = screenHInt.toFloat()

        // Controlled zero-fling drag (~30-34% screen height) followed by an 85ms hold-brake before finger lift
        // so RecyclerView/ScrollView VelocityTracker reads ~0 px/s on ACTION_UP (ZERO inertia coasting or row-skipping!).
        // If a previous step appeared static, shift startY upward (0.70 -> 0.56) to clear sticky bottom bars/ads
        // while staying strictly inside the open vertical gesture channel!
        val barSafeTop = effectiveScrollBarSafeTopPx(screenHInt).toFloat()
        val staticAttempt = consecutiveIdenticalFrames
        val frac = if (staticAttempt >= 1) {
            conveyorSwipeFrac.coerceIn(0.24f, 0.34f)
        } else {
            conveyorSwipeFrac.coerceIn(0.20f, 0.36f)
        }
        val startY = if (staticAttempt >= 1) {
            minOf(screenH * 0.56f, barSafeTop - 40f)
        } else {
            minOf(screenH * 0.70f, barSafeTop - 36f)
        }.coerceAtLeast(screenH * 0.36f)
        val endY = (startY - screenH * frac).coerceAtLeast(screenH * 0.18f)
        val dragDurationMs = 310L
        val brakeDurationMs = 85L

        val dragPath = Path().apply {
            moveTo(midX, startY)
            lineTo(midX, endY)
        }

        val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDurationMs, true)
        val dragGesture = GestureDescription.Builder().addStroke(dragStroke).build()

        // The narrow 12px center gesture channel is permanently pass-through (no overlay window over midX),
        // so synthetic scroll gestures dispatch immediately with ZERO WindowManager/SurfaceFlinger race!
        isScrollGestureInFlight = true

        fun finishGestureLock() {
            isScrollGestureInFlight = false
            scrollGestureSettledElapsedMs = SystemClock.elapsedRealtime()
        }

        GestureBridgeAccessibilityService.acquireAndRun(this, timeoutMs = 1500L, leaseMs = 15_000L) { bridge ->
            if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) {
                finishGestureLock()
                return@acquireAndRun
            }
            if (bridge == null) {
                // Graceful fallback when WRITE_SECURE_SETTINGS isn't granted: try accessibility scroll forward
                val scrolledByNode = performFallbackAccessibilityScroll()
                finishGestureLock()
                if (scrolledByNode) {
                    handler.postDelayed({
                        if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                            captureConveyorFrame(session)
                        }
                    }, 220L)
                } else if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                    handleConveyorTransientFailure("gesture_bridge_unavailable", session)
                }
                return@acquireAndRun
            }

            val dispatched = bridge.dispatchGestureSafe(dragGesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    // Always dispatch the 85ms stationary lift stroke so the virtual finger lifts cleanly with 0 fling velocity!
                    val brakePath = Path().apply {
                        moveTo(midX, endY)
                        lineTo(midX, (endY - 1f).coerceAtLeast(1f))
                    }
                    val lifted = try {
                        val brakeStroke = dragStroke.continueStroke(brakePath, 0L, brakeDurationMs, false)
                        val brakeGesture = GestureDescription.Builder().addStroke(brakeStroke).build()
                        GestureBridgeAccessibilityService.instance?.dispatchGestureSafe(
                            brakeGesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gd: GestureDescription?) {
                                    finishGestureLock()
                                    if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) return
                                    // Allow 125ms after stationary lift so any bottom EdgeEffect stretch completely relaxes
                                    handler.postDelayed({
                                        if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                            captureConveyorFrame(session)
                                        }
                                    }, 125L)
                                }

                                override fun onCancelled(gd: GestureDescription?) {
                                    finishGestureLock()
                                    if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                        handler.postDelayed({
                                            if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                                captureConveyorFrame(session)
                                            }
                                        }, 180L)
                                    }
                                }
                            },
                            null
                        ) == true
                    } catch (_: Throwable) {
                        false
                    }
                    if (!lifted) {
                        finishGestureLock()
                        if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                            handler.postDelayed({
                                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                    captureConveyorFrame(session)
                                }
                            }, 180L)
                        }
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    finishGestureLock()
                    if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                        handleConveyorTransientFailure("gesture_cancelled", session)
                    }
                }
            }, null)

            if (!dispatched) {
                finishGestureLock()
                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                    handleConveyorTransientFailure("gesture_not_dispatched", session)
                }
            }
        }
    }

    /** Fallback for devices without WRITE_SECURE_SETTINGS: scrolls largest visible scrollable container. */
    private fun performFallbackAccessibilityScroll(): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var bestNode: AccessibilityNodeInfo? = null
            var bestArea = 0L
            val rect = Rect()
            var visited = 0
            while (stack.isNotEmpty() && visited < 400) {
                val n = stack.removeLast()
                visited++
                if (!n.isVisibleToUser) continue
                if (n.isScrollable) {
                    n.getBoundsInScreen(rect)
                    val area = rect.width().toLong() * rect.height().toLong()
                    if (area > bestArea) {
                        bestArea = area
                        bestNode = n
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { stack.add(it) }
                }
            }
            bestNode?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun preferredScrollFrameConfig(): Bitmap.Config {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        val availHeap = rt.maxMemory() - used
        val frameCount = synchronized(scrollBitmapLock) { scrollBitmaps.size }
        // Use 32-bit ARGB_8888 for band-free dark-mode gradients on shorter scrolls with >= 72 MB headroom,
        // stepping down to RGB_565 on long multi-page scrolls so 40-50 full frames never approach OOM.
        return if (frameCount < 14 && availHeap >= 72L * 1024L * 1024L) {
            Bitmap.Config.ARGB_8888
        } else {
            Bitmap.Config.RGB_565
        }
    }

    private fun captureConveyorFrame(session: Long) {
        if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return
        }
        if (isFrameCaptureInFlight) return

        // Respect Android 11-16's 1000ms takeScreenshot() interval WITHOUT issuing extra blind scrolls!
        val elapsedSinceLastShot = SystemClock.elapsedRealtime() - lastTakeScreenshotElapsedMs
        val minIntervalMs = 1050L
        if (elapsedSinceLastShot in 0 until minIntervalMs) {
            val waitMs = (minIntervalMs - elapsedSinceLastShot).coerceAtLeast(35L)
            handler.postDelayed({ captureConveyorFrame(session) }, waitMs)
            return
        }

        isFrameCaptureInFlight = true
        lastTakeScreenshotElapsedMs = SystemClock.elapsedRealtime()

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            screenshotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshotResult: ScreenshotResult) {
                    try {
                        conveyorFailureCount = 0
                        scrollRateLimitRetries = 0
                        val hwBuffer = screenshotResult.hardwareBuffer
                        val copy = try {
                            val colorSpace = screenshotResult.colorSpace
                            val fullBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            val targetCfg = preferredScrollFrameConfig()
                            val c = fullBitmap?.copy(targetCfg, false)
                                ?: fullBitmap?.copy(Bitmap.Config.RGB_565, false)
                            fullBitmap?.recycle()
                            c
                        } catch (t: Throwable) {
                            Log.e(TAG, "Error copying conveyor frame buffer", t)
                            null
                        } finally {
                            hwBuffer.close()
                        }

                        if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) {
                            copy?.recycle()
                            return
                        }

                        if (copy != null) {
                            // Snapshot lastBmp & run heavy pixel diff OUTSIDE scrollBitmapLock so Stop/Cancel never stalls Main Thread!
                            val lastBmp = synchronized(scrollBitmapLock) {
                                scrollBitmaps.lastOrNull()?.takeIf { !it.isRecycled }
                            }
                            val barCap = effectiveScrollBarSafeTopPx(copy.height)
                            val (scrollDelta, nearlyIdentical) = try {
                                if (lastBmp != null && !lastBmp.isRecycled) {
                                    val delta = findScrollAmount(lastBmp, copy, barCap)
                                    val same = delta in 0..15 || isFrameNearlyIdentical(lastBmp, copy, barCap)
                                    delta to same
                                } else {
                                    100 to false
                                }
                            } catch (_: Throwable) {
                                copy.recycle()
                                return
                            }

                            // delta < 0 && not identical => matcher could not align frames (animated / lazy-loading
                            // content). That is NOT the bottom of the page: retry the capture without scrolling.
                            val matchFailed = scrollDelta < 0 && !nearlyIdentical
                            var reachedBottom = false
                            var reachedMaxPages = false
                            var staleSession = false
                            var retryCaptureSameSpot = false
                            var nextStepDelayMs = 35L
                            synchronized(scrollBitmapLock) {
                                if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) {
                                    staleSession = true
                                } else if (lastBmp != null && nearlyIdentical) {
                                    consecutiveIdenticalFrames++
                                    copy.recycle()
                                    // Require 2 consecutive static frames (retry #2 shifts startY up to 0.56f to clear
                                    // sticky bottom bars/ads) so bottom detection is fast AND accurate!
                                    if (consecutiveIdenticalFrames >= 2) {
                                        reachedBottom = true
                                    } else {
                                        nextStepDelayMs = 140L
                                    }
                                } else if (lastBmp != null && matchFailed) {
                                    copy.recycle()
                                    scrollMismatchRetries++
                                    if (scrollMismatchRetries == 2) {
                                        conveyorSwipeFrac = (conveyorSwipeFrac * 0.78f).coerceAtLeast(0.18f)
                                    }
                                    if (scrollMismatchRetries > 3) {
                                        reachedBottom = true
                                    } else {
                                        retryCaptureSameSpot = true
                                    }
                                } else {
                                    consecutiveIdenticalFrames = 0
                                    scrollMismatchRetries = 0
                                    scrollBitmaps.add(copy)
                                    scrollFrameDeltas.add(scrollDelta)
                                    scrollFrameBarCaps.add(barCap)
                                    estimatedScrollHeight += scrollDelta.coerceAtLeast(0)
                                    // Self-calibrating swipe length: aim for ~31% of screen height of clean zero-fling scroll
                                    if (scrollDelta > 40) {
                                        val ratio = (0.31f * copy.height / scrollDelta).coerceIn(0.86f, 1.15f)
                                        conveyorSwipeFrac = (conveyorSwipeFrac * ratio).coerceIn(0.20f, 0.36f)
                                    }
                                    if (scrollBitmaps.size >= 50 || estimatedScrollHeight >= 24_000) {
                                        reachedMaxPages = true
                                    }
                                }
                            }
                            if (staleSession) {
                                if (!copy.isRecycled) try { copy.recycle() } catch (_: Exception) {}
                                return
                            }
                            if (retryCaptureSameSpot) {
                                Log.w(TAG, "Scroll match failed (retry $scrollMismatchRetries/3) -> re-capturing same spot")
                                handler.postDelayed({
                                    if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                        captureConveyorFrame(session)
                                    }
                                }, if (scrollMismatchRetries == 1) 350L else 450L)
                                return
                            }
                            if (reachedBottom) {
                                Log.w(TAG, "Captured $consecutiveIdenticalFrames consecutive static frames (scrollDelta=$scrollDelta, mismatch=$scrollMismatchRetries) -> Reached bottom of page!")
                                isScrollActive = false
                                isScrollCapturing = false
                                // Defer Toast until AFTER captureCleanFinalScrollFrame so the Toast pill is NEVER photographed into the image!
                                handler.post {
                                    if (scrollSessionToken != session) return@post
                                    finishScrollCapture(session, R.string.toast_scroll_reached_end)
                                }
                                return
                            }
                            if (reachedMaxPages) {
                                isScrollActive = false
                                isScrollCapturing = false
                                handler.post {
                                    if (scrollSessionToken == session) {
                                        finishScrollCapture(session, R.string.toast_scroll_max_length)
                                    }
                                }
                                return
                            }

                            // Frame captured and accepted (or confirming static bottom) -> dispatch next gentle step!
                            handler.postDelayed({
                                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                    performConveyorStep(session)
                                }
                            }, nextStepDelayMs)
                        }
                    } finally {
                        isFrameCaptureInFlight = false
                    }
                }

                override fun onFailure(errorCode: Int) {
                    isFrameCaptureInFlight = false
                    Log.d(TAG, "captureConveyorFrame transient skip (errorCode=$errorCode)")
                    if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                        handler.post {
                            if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && scrollRateLimitRetries < 4) {
                                scrollRateLimitRetries++
                                // Rate-limited: retry capture ONLY without scrolling again so frame overlap stays intact!
                                handler.postDelayed({ captureConveyorFrame(session) }, 500L)
                            } else {
                                handleConveyorTransientFailure("takeScreenshot_error_$errorCode", session)
                            }
                        }
                    }
                }
            }
        )
    }

    private fun effectiveScrollBarSafeTopPx(frameHeight: Int): Int {
        val fallback = (frameHeight * 0.78f).toInt()
        val measured = scrollBarSafeTopPx
        return if (measured in (frameHeight / 2) until frameHeight) {
            minOf(measured, (frameHeight * 0.85f).toInt())
        } else {
            fallback
        }
    }

    private fun isFrameNearlyIdentical(b1: Bitmap, b2: Bitmap, maxBottomPx: Int = b1.height): Boolean {
        if (b1.width != b2.width || b1.height != b2.height) return false
        val width = b1.width
        val height = b1.height

        // Include left icons/avatars (4%..94% width) and stay strictly above Stop/Cancel bar!
        val sampleL = (width * 0.04f).toInt()
        val sampleW = (width * 0.90f).toInt().coerceAtMost(width - sampleL).coerceAtLeast(8)
        val topMargin = (height * 0.25f).toInt()
        val bottomMargin = minOf((height * 0.72f).toInt(), maxBottomPx - 8).coerceAtLeast(topMargin + 64)
        val bandCount = 6
        val bandSpan = ((bottomMargin - topMargin) / bandCount).coerceAtLeast(16)

        val row1 = IntArray(sampleW)
        val row2 = IntArray(sampleW)

        var bestOverall = Long.MAX_VALUE
        var bestWorstBand = Long.MAX_VALUE
        for (dy in -4..4 step 2) {
            var totalDiff = 0L
            var totalSamples = 0
            var worstBandAvg = 0L
            for (b in 0 until bandCount) {
                val bStart = topMargin + b * bandSpan
                val bEnd = if (b == bandCount - 1) bottomMargin else (bStart + bandSpan)
                var bandDiff = 0L
                var bandSamples = 0
                for (y in bStart until bEnd step 6) {
                    val y2 = y + dy
                    if (y2 in 0 until height) {
                        b1.getPixels(row1, 0, sampleW, sampleL, y, sampleW, 1)
                        b2.getPixels(row2, 0, sampleW, sampleL, y2, sampleW, 1)
                        for (x in 0 until sampleW step 6) {
                            val p1 = row1[x]
                            val p2 = row2[x]
                            bandDiff += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                                abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                                abs((p1 and 0xFF) - (p2 and 0xFF))
                            bandSamples++
                        }
                    }
                }
                val bAvg = bandDiff / bandSamples.coerceAtLeast(1)
                if (bAvg > worstBandAvg) worstBandAvg = bAvg
                totalDiff += bandDiff
                totalSamples += bandSamples
            }
            val avg = totalDiff / totalSamples.coerceAtLeast(1)
            if (avg < bestOverall) {
                bestOverall = avg
                bestWorstBand = worstBandAvg
            }
        }
        return bestOverall < 12L && bestWorstBand < 22L
    }

    private fun hideAndRemoveScrollBottomBar() {
        val bar = captureBottomBarView ?: return
        captureBottomBarView = null
        scrollBarRemovedElapsedMs = SystemClock.elapsedRealtime()
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
        try {
            bar.animate().cancel()
            bar.visibility = View.GONE
            bar.alpha = 0f
            val lp = bar.layoutParams as? WindowManager.LayoutParams
            if (lp != null && wm != null) {
                lp.alpha = 0f
                lp.width = 0
                lp.height = 0
                lp.windowAnimations = 0
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                try { wm.updateViewLayout(bar, lp) } catch (_: Exception) {}
            }
            wm?.removeViewImmediate(bar)
        } catch (_: Exception) {
            try { wm?.removeView(bar) } catch (_: Exception) {}
        }
    }

    /**
     * Waits until:
     * 1. Any in-flight drag/brake gesture has finished + settled (>=160ms),
     * 2. Any in-flight conveyor frame capture has finished,
     * 3. SurfaceFlinger has completely flushed the removed Stop/X bar (>=340ms), AND
     * 4. Android 11-16's 1000ms takeScreenshot cooldown has cleared (>=1100ms)
     * BEFORE taking the single clean bar-free bottom frame.
     */
    private fun scheduleCleanFinalCaptureWhenReady(
        session: Long,
        completionToastResId: Int,
        waitAttempts: Int = 0
    ) {
        if (scrollSessionToken != session) return
        if ((isScrollGestureInFlight || isFrameCaptureInFlight) && waitAttempts < 30) {
            handler.postDelayed(
                { scheduleCleanFinalCaptureWhenReady(session, completionToastResId, waitAttempts + 1) },
                60L
            )
            return
        }
        val now = SystemClock.elapsedRealtime()
        val gestureWait = if (scrollGestureSettledElapsedMs > 0L) {
            (110L - (now - scrollGestureSettledElapsedMs)).coerceAtLeast(0L)
        } else 0L
        val barFlushWait = if (scrollBarRemovedElapsedMs > 0L) {
            (220L - (now - scrollBarRemovedElapsedMs)).coerceAtLeast(0L)
        } else 220L
        val rateLimitWait = (1020L - (now - lastTakeScreenshotElapsedMs)).coerceAtLeast(0L)
        val remainingWait = maxOf(gestureWait, barFlushWait, rateLimitWait).coerceAtMost(1100L)

        if (remainingWait > 0L && waitAttempts < 35) {
            handler.postDelayed(
                { scheduleCleanFinalCaptureWhenReady(session, completionToastResId, waitAttempts + 1) },
                remainingWait
            )
            return
        }
        captureCleanFinalScrollFrame(retriesLeft = 5, session = session, completionToastResId = completionToastResId)
    }

    private fun captureCleanFinalScrollFrame(
        retriesLeft: Int,
        session: Long,
        completionToastResId: Int = 0
    ) {
        if (scrollSessionToken != session) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            processAndStitchFrames(session, completionToastResId, cleanFinalFrame = null)
            return
        }
        lastTakeScreenshotElapsedMs = SystemClock.elapsedRealtime()
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            screenshotExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshotResult: ScreenshotResult) {
                    val hwBuffer = screenshotResult.hardwareBuffer
                    val cleanCopy = try {
                        val colorSpace = screenshotResult.colorSpace
                        val cleanBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        val targetCfg = preferredScrollFrameConfig()
                        val copy = cleanBitmap?.copy(targetCfg, false)
                            ?: cleanBitmap?.copy(Bitmap.Config.RGB_565, false)
                        cleanBitmap?.recycle()
                        copy
                    } catch (t: Throwable) {
                        Log.e(TAG, "Error processing clean final frame buffer", t)
                        null
                    } finally {
                        hwBuffer.close()
                    }

                    if (scrollSessionToken != session) {
                        cleanCopy?.recycle()
                        return
                    }

                    if (cleanCopy != null) {
                        Log.w(TAG, "Clean bar-free final frame captured (${cleanCopy.width}x${cleanCopy.height})")
                        processAndStitchFrames(session, completionToastResId, cleanFinalFrame = cleanCopy)
                    } else if (retriesLeft > 0) {
                        handler.postDelayed(
                            { captureCleanFinalScrollFrame(retriesLeft - 1, session, completionToastResId) },
                            300L
                        )
                    } else {
                        processAndStitchFrames(session, completionToastResId, cleanFinalFrame = null)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (scrollSessionToken != session) return
                    Log.e(TAG, "Clean final frame capture failed ($errorCode), retriesLeft=$retriesLeft")
                    if (retriesLeft > 0) {
                        val retryDelay = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 650L else 300L
                        handler.postDelayed(
                            { captureCleanFinalScrollFrame(retriesLeft - 1, session, completionToastResId) },
                            retryDelay
                        )
                    } else {
                        processAndStitchFrames(session, completionToastResId, cleanFinalFrame = null)
                    }
                }
            }
        )
    }

    private fun finishScrollCapture(
        session: Long = scrollSessionToken,
        completionToastResId: Int = 0
    ) {
        if (scrollSessionToken != session) return
        val frameCount = synchronized(scrollBitmapLock) { scrollBitmaps.size }
        if (!isScrollCapturing && frameCount == 0 && captureBottomBarView == null) {
            removeScrollTouchBlockers()
            return
        }
        isScrollCapturing = false
        isScrollActive = false
        GestureBridgeAccessibilityService.releaseNow(this)
        recomputeInteractiveWindowsState()
        conveyorFailureCount = 0
        scrollRateLimitRetries = 0
        activeConveyorStroke = null
        conveyorSegmentIndex = 0
        scrollTargetPackage = ""

        hideAndRemoveScrollBottomBar()

        if (frameCount == 0) {
            removeScrollTouchBlockers()
            return
        }

        // If only initial frame exists, it was captured BEFORE the Stop/X bar ever appeared -> 100% clean!
        if (frameCount <= 1) {
            removeScrollTouchBlockers()
            vibrateShutter()
            processAndStitchFrames(session, completionToastResId, cleanFinalFrame = null)
            return
        }

        vibrateShutter()

        // Keep touch blockers locked until clean final frame is captured so user cannot accidentally tap
        // anything on screen during the brief bar-flush & gesture-settle window!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scheduleCleanFinalCaptureWhenReady(session, completionToastResId)
        } else {
            removeScrollTouchBlockers()
            processAndStitchFrames(session, completionToastResId, cleanFinalFrame = null)
        }
    }

    private fun processAndStitchFrames(
        session: Long,
        completionToastResId: Int = 0,
        cleanFinalFrame: Bitmap? = null
    ) {
        if (scrollSessionToken != session) {
            cleanFinalFrame?.let { if (!it.isRecycled) try { it.recycle() } catch (_: Exception) {} }
            handler.post { removeScrollTouchBlockers() }
            return
        }
        handler.post {
            removeScrollTouchBlockers()
            if (completionToastResId != 0) {
                Toast.makeText(this@ThreeFingerAccessibilityService, getString(completionToastResId), Toast.LENGTH_SHORT).show()
            }
        }
        val safetyWatchdog = Runnable {
            Log.w(TAG, "Safety watchdog: Releasing scroll touch blockers")
            removeScrollTouchBlockers()
        }
        handler.postDelayed(safetyWatchdog, 5000L)

        val frames: ArrayList<Bitmap>
        val cachedDeltas: IntArray
        val cachedBarCaps: IntArray
        synchronized(scrollBitmapLock) {
            frames = ArrayList(scrollBitmaps)
            cachedDeltas = scrollFrameDeltas.toIntArray()
            cachedBarCaps = scrollFrameBarCaps.toIntArray()
            scrollBitmaps.clear()
            scrollFrameDeltas.clear()
            scrollFrameBarCaps.clear()
        }
        if (frames.isEmpty()) {
            cleanFinalFrame?.let { if (!it.isRecycled) try { it.recycle() } catch (_: Exception) {} }
            handler.removeCallbacks(safetyWatchdog)
            handler.post { removeScrollTouchBlockers() }
            return
        }

        val barSafeTopSnapshot = effectiveScrollBarSafeTopPx(frames[0].height)

        val stitchTask = Runnable {
            var stitched: Bitmap? = null
            try {
                if (scrollSessionToken != session) return@Runnable
                val stitchStartMs = SystemClock.elapsedRealtime()
                stitched = stitchBitmaps(frames, cleanFinalFrame, barSafeTopSnapshot, cachedDeltas, cachedBarCaps)
                Log.w(TAG, "Stitch pipeline finished in ${SystemClock.elapsedRealtime() - stitchStartMs}ms for ${frames.size} frames")
                val finalBmp = stitched
                handler.postAtFrontOfQueue {
                    handler.removeCallbacks(safetyWatchdog)
                    removeScrollTouchBlockers()
                    if (scrollSessionToken != session) {
                        try { finalBmp.recycle() } catch (_: Exception) {}
                        return@postAtFrontOfQueue
                    }
                    currentScreenshotToken++
                    val token = currentScreenshotToken
                    currentSavedUri = null
                    // Open editor IMMEDIATELY without waiting for disk JPEG compression!
                    openCropEditor(finalBmp, saveToken = token)

                    // Save full stitched screenshot to Gallery simultaneously in parallel
                    markOwnScreenshotSave()
                    executeSaveTask {
                        var savedUri: Uri? = null
                        try {
                            if (!finalBmp.isRecycled) {
                                savedUri = saveBitmapToGallery(finalBmp)
                            }
                            if (savedUri != null) {
                                val kept = CropScreenshotActivity.onBackgroundSaveCompleted(token, savedUri)
                                if (!kept) {
                                    try { contentResolver.delete(savedUri, null, null) } catch (_: Exception) {}
                                } else {
                                    handler.post {
                                        if (currentScreenshotToken == token) {
                                            currentSavedUri = savedUri
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error auto-saving stitched scroll screenshot", e)
                        } finally {
                            finishOwnScreenshotSave(2000L)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error stitching scroll screenshots", t)
                val fallback = if (scrollSessionToken == session && frames.isNotEmpty()) {
                    try { frames[0].copy(Bitmap.Config.ARGB_8888, true) } catch (_: Throwable) { null }
                } else null
                handler.postAtFrontOfQueue {
                    handler.removeCallbacks(safetyWatchdog)
                    removeScrollTouchBlockers()
                    if (scrollSessionToken == session) {
                        fallback?.let { openCropEditor(it) }
                    } else {
                        try { fallback?.recycle() } catch (_: Exception) {}
                    }
                }
            } finally {
                // Free memory by recycling individual scrolled frame bitmaps EXCEPT the one passed to editor
                for (f in frames) {
                    if (f !== stitched && !f.isRecycled) {
                        try { f.recycle() } catch (_: Exception) {}
                    }
                }
                if (cleanFinalFrame != null && cleanFinalFrame !== stitched && !cleanFinalFrame.isRecycled) {
                    try { cleanFinalFrame.recycle() } catch (_: Exception) {}
                }
            }
        }
        try {
            stitchExecutor.execute(stitchTask)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "stitchExecutor rejected task (service shutting down): ${e.message}")
            handler.removeCallbacks(safetyWatchdog)
            for (f in frames) { try { f.recycle() } catch (_: Exception) {} }
            if (cleanFinalFrame != null && !cleanFinalFrame.isRecycled) {
                try { cleanFinalFrame.recycle() } catch (_: Exception) {}
            }
        }
    }

    private fun cancelScrollCapture() {
        scrollSessionToken++
        isScrollCapturing = false
        isScrollActive = false
        isScrollGestureInFlight = false
        conveyorFailureCount = 0
        isFrameCaptureInFlight = false
        activeConveyorStroke = null
        conveyorSegmentIndex = 0
        scrollTargetPackage = ""
        removeScrollTouchBlockers()
        GestureBridgeAccessibilityService.releaseNow(this)
        recomputeInteractiveWindowsState()
        captureBottomBarView?.let { v ->
            try { windowManager?.removeViewImmediate(v) } catch (_: Exception) {}
            captureBottomBarView = null
        }
        synchronized(scrollBitmapLock) {
            for (bmp in scrollBitmaps) {
                if (!bmp.isRecycled) {
                    try { bmp.recycle() } catch (_: Exception) {}
                }
            }
            scrollBitmaps.clear()
            scrollFrameDeltas.clear()
            scrollFrameBarCaps.clear()
        }
        Toast.makeText(this, getString(R.string.toast_scroll_cancelled), Toast.LENGTH_SHORT).show()
    }

    /**
     * Multi-row, icon-inclusive, full-support & wallpaper-invariant scroll detector.
     * Delegates pure pixel math to [ScrollStitchMath] with strict Stop-bar bottom exclusion.
     */
    private fun findScrollAmount(topBmp: Bitmap, bottomBmp: Bitmap, maxBottomPx: Int = topBmp.height): Int {
        if (topBmp.width != bottomBmp.width || topBmp.height != bottomBmp.height) return 0
        val win = ScrollStitchMath.computeScrollWindow(topBmp.width, topBmp.height, maxBottomPx) ?: return 0

        val topStrip = IntArray(win.stripH * win.sampleW)
        val bottomStrip = IntArray(win.stripH * win.sampleW)
        topBmp.getPixels(topStrip, 0, win.sampleW, win.sampleL, win.minY, win.sampleW, win.stripH)
        bottomBmp.getPixels(bottomStrip, 0, win.sampleW, win.sampleL, win.minY, win.sampleW, win.stripH)

        val primary = ScrollStitchMath.findScrollAmountFromStrips(topStrip, bottomStrip, win)
        if (primary >= 0) return primary

        // Fallback compact-block pass for larger jumps (42%..52% screen height, e.g. WebViews / snap lists)
        val largeWin = ScrollStitchMath.computeLargeJumpWindow(topBmp.width, topBmp.height, maxBottomPx) ?: return -1
        val topLarge = IntArray(largeWin.stripH * largeWin.sampleW)
        val bottomLarge = IntArray(largeWin.stripH * largeWin.sampleW)
        topBmp.getPixels(topLarge, 0, largeWin.sampleW, largeWin.sampleL, largeWin.minY, largeWin.sampleW, largeWin.stripH)
        bottomBmp.getPixels(bottomLarge, 0, largeWin.sampleW, largeWin.sampleL, largeWin.minY, largeWin.sampleW, largeWin.stripH)
        return ScrollStitchMath.findScrollAmountFromStrips(topLarge, bottomLarge, largeWin, maxAcceptScore = 6200L)
    }

    /**
     * Picks the optimal horizontal seam Y in [topBmp] (matching row Y - scrollS in [botBmp])
     * that cuts cleanly through empty background between rows (minimal clutter) with minimal cross-frame mismatch.
     */
    private fun findBestPairSeamY(
        topBmp: Bitmap,
        botBmp: Bitmap,
        scrollS: Int,
        minSeamY: Int,
        maxSeamY: Int
    ): Int {
        val width = topBmp.width
        val height = topBmp.height
        val safeMin = minSeamY.coerceIn(scrollS + 8, (height - 8).coerceAtLeast(scrollS + 8))
        val safeMax = maxSeamY.coerceIn(safeMin, (height - 8).coerceAtLeast(safeMin))
        if (safeMax <= safeMin) return safeMin.coerceIn(1, height - 1)

        val startX = (width * 0.04f).toInt()
        val sampleW = (width * 0.90f).toInt().coerceAtMost(width - startX).coerceAtLeast(8)
        val bandH = safeMax - safeMin + 1

        val topBand = IntArray(bandH * sampleW)
        val botBand = IntArray(bandH * sampleW)
        topBmp.getPixels(topBand, 0, sampleW, startX, safeMin, sampleW, bandH)
        botBmp.getPixels(botBand, 0, sampleW, startX, safeMin - scrollS, sampleW, bandH)

        return ScrollStitchMath.findBestPairSeamFromBands(topBand, botBand, sampleW, safeMin, safeMax)
    }

    /**
     * Stitches captured frames into ONE continuous seamless long screenshot using per-pair whitespace seams.
     * Guarantees 0% Stop/Cancel bar leakage:
     * 1. Intermediate frames never contribute any pixel at or below [barSafeTopPx].
     * 2. [cleanFinalFrame] (captured AFTER Stop/X bar removal + SurfaceFlinger flush) replaces the dirty
     *    bottom frame IN-PLACE when at the same scroll position (preserving exact proven alignment) or
     *    appends cleanly if scrolled further.
     * 3. Even if [cleanFinalFrame] was unavailable/unmatched, the bottom slice is mathematically clamped
     *    to [barSafeTopPx] so the Stop/X bar can NEVER appear in any stitched screenshot.
     */
    private fun stitchBitmaps(
        rawFrames: List<Bitmap>,
        cleanFinalFrame: Bitmap? = null,
        barSafeTopPx: Int = (rawFrames[0].height * 0.78f).toInt(),
        cachedDeltas: IntArray? = null,
        cachedBarCaps: IntArray? = null
    ): Bitmap {
        val width = rawFrames[0].width
        val height = rawFrames[0].height
        val safeBarTop = barSafeTopPx.coerceIn((height * 0.55f).toInt(), (height * 0.85f).toInt())
        if (rawFrames.size <= 1 && cleanFinalFrame == null) {
            return rawFrames[0].copy(Bitmap.Config.ARGB_8888, true)
        }

        val maxStep = ScrollStitchMath.maxSupportedScrollPx(width, height, safeBarTop)

        val frames = mutableListOf<Bitmap>()
        val scrollAmounts = mutableListOf<Int>()
        frames.add(rawFrames[0]) // Captured BEFORE Stop/X bar ever appeared -> always 100% clean

        var reusedCachedCount = 0
        for (i in 1 until rawFrames.size) {
            val candidate = rawFrames[i]
            val canReuseCached = cachedDeltas != null && cachedBarCaps != null &&
                i < cachedDeltas.size && i < cachedBarCaps.size &&
                frames.last() === rawFrames[i - 1] &&
                cachedBarCaps[i] == safeBarTop &&
                cachedDeltas[i] > 16
            val s = if (canReuseCached) {
                reusedCachedCount++
                cachedDeltas!![i]
            } else {
                findScrollAmount(frames.last(), candidate, safeBarTop)
            }
            if (s < 0) {
                Log.w(TAG, "Frame $i: scroll match failed -> skipped")
            } else if (s <= 16) {
                Log.w(TAG, "Deduplicating frame $i: scroll amount $s px <= 16px")
            } else {
                frames.add(candidate)
                scrollAmounts.add(s.coerceIn(17, maxStep))
            }
        }

        // Integrate the bar-free cleanFinalFrame cleanly: check ~3ms identity FIRST before running heavy strip scan!
        var lastFrameIsClean = (frames.size == 1)
        if (cleanFinalFrame != null && cleanFinalFrame.width == width && cleanFinalFrame.height == height) {
            val identicalFast = isFrameNearlyIdentical(frames.last(), cleanFinalFrame, safeBarTop)
            val s = if (identicalFast) 0 else findScrollAmount(frames.last(), cleanFinalFrame, safeBarTop)
            if (identicalFast || s in 0..16) {
                if (frames.size == 1) {
                    // Both rawFrames[0] and cleanFinalFrame are clean at the same spot
                    lastFrameIsClean = true
                } else {
                    // IN-PLACE SWAP: keeps proven scrollAmounts.last() AND eliminates 100% of the Stop/X bar!
                    frames[frames.lastIndex] = cleanFinalFrame
                    lastFrameIsClean = true
                    Log.w(TAG, "Swapped final bottom frame IN-PLACE with clean bar-free frame (s=$s, fast=$identicalFast, cached=$reusedCachedCount/${rawFrames.size - 1})")
                }
            } else if (s > 16) {
                frames.add(cleanFinalFrame)
                scrollAmounts.add(s.coerceIn(17, maxStep))
                lastFrameIsClean = true
                Log.w(TAG, "Appended clean bar-free final frame (extra scroll=$s px)")
            } else if (frames.size >= 2) {
                // Fallback: compare cleanFinalFrame against frames[last - 1]
                val sPrev = findScrollAmount(frames[frames.lastIndex - 1], cleanFinalFrame, safeBarTop)
                if (sPrev > 16) {
                    frames[frames.lastIndex] = cleanFinalFrame
                    scrollAmounts[scrollAmounts.lastIndex] = sPrev.coerceIn(17, maxStep)
                    lastFrameIsClean = true
                    Log.w(TAG, "Aligned clean final frame against penultimate frame (sPrev=$sPrev px)")
                } else if (sPrev in 0..16) {
                    frames.removeAt(frames.lastIndex)
                    scrollAmounts.removeAt(scrollAmounts.lastIndex)
                    if (frames.size > 1) {
                        frames[frames.lastIndex] = cleanFinalFrame
                    }
                    lastFrameIsClean = true
                } else {
                    Log.w(TAG, "Clean final frame could not match (s=$s, sPrev=$sPrev) -> clamping output above Stop bar")
                }
            }
        }

        if (frames.size <= 1) return frames[0].copy(Bitmap.Config.ARGB_8888, true)

        // Cap number of frames so height never exceeds 26,000px; track cleanliness accurately if trimmed!
        val maxStitchedHeight = 26_000
        while (frames.size > 2 && (height + scrollAmounts.sum()) > maxStitchedHeight) {
            frames.removeAt(frames.lastIndex)
            scrollAmounts.removeAt(scrollAmounts.lastIndex)
            lastFrameIsClean = (frames.size == 1)
        }

        Log.w(TAG, "Scroll amounts (verified bar-safe pass): $scrollAmounts, lastFrameIsClean=$lastFrameIsClean, safeBarTop=$safeBarTop")

        // Compute optimal whitespace seam Y for EACH adjacent pair (frames[k] -> frames[k + 1]),
        // staying strictly ABOVE safeBarTop so NO intermediate frame ever contributes any bar pixel!
        val pairCount = frames.size - 1
        val seamYs = IntArray(pairCount)
        val topStickyGuard = (height * 0.22f).toInt()
        val botStickyGuard = minOf((height * 0.75f).toInt(), safeBarTop - 8)
            .coerceAtLeast(topStickyGuard + 64)
        var prevSrcTop = 0

        for (k in 0 until pairCount) {
            val s = scrollAmounts[k]
            val minFromHeader = (s + topStickyGuard).coerceAtMost(botStickyGuard - 24)
            val minFromPrevSlice = (prevSrcTop + 48).coerceAtMost(botStickyGuard - 12)
            val minSeam = maxOf((height * 0.48f).toInt(), minFromHeader, minFromPrevSlice)
                .coerceIn(s + 16, (botStickyGuard - 8).coerceAtLeast(s + 16))
            val maxSeam = maxOf(minSeam + 12, botStickyGuard)
                .coerceAtMost(safeBarTop - 4)
                .coerceAtLeast(minSeam)

            val bestSeam = findBestPairSeamY(frames[k], frames[k + 1], s, minSeam, maxSeam)
            seamYs[k] = bestSeam
            prevSrcTop = (bestSeam - s).coerceAtLeast(0)
        }

        data class StitchSlice(val frameIdx: Int, val srcTop: Int, val srcBot: Int)
        val slices = ArrayList<StitchSlice>(frames.size)
        slices.add(StitchSlice(0, 0, seamYs[0]))
        for (k in 1 until pairCount) {
            val st = (seamYs[k - 1] - scrollAmounts[k - 1]).coerceIn(0, seamYs[k] - 1)
            slices.add(StitchSlice(k, st, seamYs[k]))
        }
        val finalTop = (seamYs[pairCount - 1] - scrollAmounts[pairCount - 1]).coerceIn(0, height - 1)
        // Iron-clad zero-bar guarantee: draw full bottom ONLY when final frame is verified bar-free!
        val finalBottomY = if (lastFrameIsClean) {
            height
        } else {
            safeBarTop.coerceIn((finalTop + 1).coerceAtMost(height), height)
        }
        slices.add(StitchSlice(pairCount, finalTop, finalBottomY))

        val totalHeight = slices.sumOf { (it.srcBot - it.srcTop).coerceAtLeast(0) }
            .coerceIn(height.coerceAtMost(finalBottomY), maxStitchedHeight)

        val rt = Runtime.getRuntime()
        val availHeap = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val preferArgb = width.toLong() * totalHeight.toLong() <= 11_000_000L && availHeap >= 64L * 1024L * 1024L
        val stitched = try {
            Bitmap.createBitmap(
                width,
                totalHeight,
                if (preferArgb) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            )
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "OOM creating stitched bitmap, falling back to RGB_565", e)
            try {
                Bitmap.createBitmap(width, totalHeight, Bitmap.Config.RGB_565)
            } catch (e2: OutOfMemoryError) {
                Log.e(TAG, "Fatal OOM, returning first frame", e2)
                return frames[0].copy(Bitmap.Config.ARGB_8888, true)
            }
        }
        val canvas = Canvas(stitched)
        val stitchPaint = android.graphics.Paint(
            android.graphics.Paint.DITHER_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG
        )

        var curY = 0
        for (sl in slices) {
            val h = (sl.srcBot - sl.srcTop).coerceAtMost(totalHeight - curY)
            if (h <= 0) continue
            canvas.drawBitmap(
                frames[sl.frameIdx],
                Rect(0, sl.srcTop, width, sl.srcTop + h),
                Rect(0, curY, width, curY + h),
                stitchPaint
            )
            curY += h
            if (curY >= totalHeight) break
        }

        Log.w(TAG, "Stitched complete: totalHeight=$totalHeight finalCurY=$curY cleanFinal=$lastFrameIsClean seams=${seamYs.toList()}")
        return stitched
    }



    @SuppressLint("MissingPermission")
    fun isDeviceInCall(): Boolean {
        if (isCallRecordingActive || isAnySimOffhook || isDialerInCallFlag) {
            return true
        }
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
        val mode = am?.mode ?: AudioManager.MODE_NORMAL
        if (mode == AudioManager.MODE_IN_CALL) {
            return true
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            val telecomInCall = try {
                val telecom = getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager
                telecom?.isInCall == true
            } catch (_: Throwable) {
                false
            }
            if (telecomInCall && mode != AudioManager.MODE_IN_COMMUNICATION) {
                return true
            }
        }
        return false
    }

    private var mediaProjectionWatcherRunnable: Runnable? = null

    fun startAutoConfirmMediaProjectionWatcher() {
        // Never programmatically click OS MediaProjection consent buttons (Play Protect / Tapjacking safety).
        isMediaProjectionPending = false
        recomputeInteractiveWindowsState()
    }

    private fun looksLikeMediaProjectionDialog(root: AccessibilityNodeInfo): Boolean {
        val cues = listOf(
            "Start recording", "Start casting", "Start now", "Share screen",
            "Entire screen", "A single app", "screen recording", "recording or casting",
            "بدء التسجيل", "مشاركة الشاشة", "الشاشة بأكملها", "كامل الشاشة", "تسجيل الشاشة"
        )
        for (cue in cues) {
            if (root.findAccessibilityNodeInfosByText(cue).isNotEmpty()) return true
        }
        return root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/screen_share_mode_spinner").isNotEmpty() ||
            root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/button_start").isNotEmpty()
    }

    fun autoConfirmMediaProjectionDialog(): Boolean {
        try {
            val allowedPkgs = setOf(
                "com.android.systemui",
                "android",
                "com.android.permissioncontroller",
                "com.google.android.permissioncontroller"
            )
            val candidateRoots = mutableListOf<AccessibilityNodeInfo>()
            rootInActiveWindow?.let { r ->
                if (r.packageName?.toString() in allowedPkgs) {
                    candidateRoots.add(r)
                }
            }
            if (candidateRoots.isEmpty()) {
                try {
                    for (w in windows) {
                        w.root?.let { r ->
                            if (r.packageName?.toString() in allowedPkgs && !candidateRoots.any { it == r }) {
                                candidateRoots.add(r)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            val projectionRoots = candidateRoots.filter { looksLikeMediaProjectionDialog(it) }
            if (projectionRoots.isEmpty()) return false

            // On Android 14+ (API 34+), ScreenRecordPermissionActivity already passes
            // MediaProjectionConfig.createConfigForDefaultDisplay(), so only select "Entire screen"
            // if a non-Spinner option is explicitly shown alongside "A single app" (avoid clicking Spinner itself!).
            for (root in projectionRoots) {
                val hasSingleAppChoice = root.findAccessibilityNodeInfosByText("A single app").isNotEmpty() ||
                    root.findAccessibilityNodeInfosByText("تطبيق واحد").isNotEmpty()
                if (!hasSingleAppChoice) continue
                val entireScreenNodes = root.findAccessibilityNodeInfosByText("Entire screen")
                    .ifEmpty { root.findAccessibilityNodeInfosByText("الشاشة بأكملها") }
                    .ifEmpty { root.findAccessibilityNodeInfosByText("كامل الشاشة") }
                for (node in entireScreenNodes) {
                    var target: AccessibilityNodeInfo? = node
                    while (target != null && !target.isClickable) {
                        target = target.parent
                    }
                    val targetCls = target?.className?.toString() ?: ""
                    if (target != null && !target.isSelected && !targetCls.contains("Spinner", ignoreCase = true)) {
                        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                }
            }

            // Click known positive IDs inside verified MediaProjection roots
            val confirmIds = listOf(
                "android:id/button1",
                "com.android.systemui:id/button_start",
                "com.android.systemui:id/btn_start"
            )
            for (root in projectionRoots) {
                for (id in confirmIds) {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (n in nodes) {
                        if (n.isEnabled) {
                            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                Log.w(TAG, "⚡ Auto-clicked MediaProjection button by ID: $id")
                                return true
                            } else if (n.parent?.isClickable == true && n.parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                Log.w(TAG, "⚡ Auto-clicked MediaProjection parent by ID: $id")
                                return true
                            }
                        }
                    }
                }
            }

            val confirmTexts = listOf(
                "Start now", "Start recording", "Share screen",
                "ابدأ الآن", "بدء التسجيل", "مشاركة الشاشة", "Start", "ابدأ"
            )
            for (root in projectionRoots) {
                for (text in confirmTexts) {
                    val nodes = root.findAccessibilityNodeInfosByText(text)
                    for (n in nodes) {
                        var target: AccessibilityNodeInfo? = n
                        while (target != null && !target.isClickable) {
                            target = target.parent
                        }
                        if (target != null && target.isEnabled) {
                            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                Log.w(TAG, "⚡ Auto-clicked MediaProjection button by text: $text")
                                return true
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in autoConfirmMediaProjectionDialog", e)
        }
        return false
    }

    // ===== 3-FINGER SWIPE DOWN DETECTOR via Zero-Allocation Passive TranGestureMonitor =====
    private val gestureStateLock = Any()
    @Volatile private var cachedMinSwipePx = 0f
    @Volatile private var cachedEarlyPilferPx = 0f
    @Volatile private var motionPointerCount = 0
    @Volatile private var parcelPointerCountOffset = -1
    private var motionStartY0 = 0f
    private var motionStartY1 = 0f
    private var motionStartY2 = 0f
    private var motionStartX0 = 0f
    private var motionStartX1 = 0f
    private var motionStartX2 = 0f
    private var motionId0 = -1
    private var motionId1 = -1
    private var motionId2 = -1
    private var motionStartTime = 0L
    private var motionFired = false
    private var motionPilfered = false
    private var motionMaxDownDeltaPx = 0f
    private var motionMaxUpDeltaPx = 0f
    private var motionSwipeDirection = 0 // +1 = DOWN (screenshot), -1 = UP (Smart Screen Lens)
    private var eventsAfterPilfer = 0
    // Snapshot preserved across ACTION_CANCEL reset so postPilferFallbackRunnable can actually fire!
    private var pendingFallbackDirection = 0
    private var pendingFallbackDownDeltaPx = 0f
    private var pendingFallbackUpDeltaPx = 0f
    @Volatile private var lastTranRegisterAttemptElapsed = 0L
    @Volatile private var tranRegisterFailureCount = 0
    @Volatile private var tranGestureBinder: android.os.Binder? = null
    @Volatile private var cachedInputBinder: android.os.IBinder? = null
    private var inputDeathRecipient: android.os.IBinder.DeathRecipient? = null
    @Volatile private var cachedTranCodesResolved = false
    @Volatile private var txRegisterTranGestureMonitor = -1
    @Volatile private var txUnregisterTranGestureMonitor = -1
    @Volatile private var txTranPilferPointers = -1

    private fun isTranssionDevice(): Boolean {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return brand.contains("infinix") ||
            brand.contains("tecno") ||
            brand.contains("itel") ||
            brand.contains("transsion")
    }

    private fun resolveTranTransactionCodes(): Boolean {
        if (cachedTranCodesResolved) {
            return txRegisterTranGestureMonitor > 0 &&
                txUnregisterTranGestureMonitor > 0 &&
                txTranPilferPointers > 0
        }
        var reg = -1
        var unreg = -1
        var pilfer = -1
        try {
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            fun readIntField(name: String): Int = try {
                val f = stubClass.getDeclaredField(name)
                f.isAccessible = true
                f.getInt(null)
            } catch (_: Throwable) { -1 }
            reg = readIntField("TRANSACTION_registerTranGestureMonitor")
            unreg = readIntField("TRANSACTION_unregisterTranGestureMonitor")
            pilfer = readIntField("TRANSACTION_tranPilferPointers")

            // Scan Stub static TRANSACTION_* fields safely (zero BlockedPrivateApi calls)
            if (reg <= 0 || unreg <= 0 || pilfer <= 0) {
                for (f in stubClass.declaredFields) {
                    val n = f.name
                    if (n.contains("TranGestureMonitor") || n.contains("TranPilfer") || n.contains("tranPilfer")) {
                        val v = try {
                            f.isAccessible = true
                            f.getInt(null)
                        } catch (_: Throwable) { -1 }
                        when {
                            n.contains("unregister", ignoreCase = true) && unreg <= 0 -> unreg = v
                            n.contains("register", ignoreCase = true) && reg <= 0 -> reg = v
                            n.contains("pilfer", ignoreCase = true) && pilfer <= 0 -> pilfer = v
                        }
                    }
                }
            }
        } catch (_: Throwable) {}

        // On Transsion/Infinix/Tecno/Itel Android 14-16 (API 34-36), hiddenapi blocks reflecting
        // IInputManager$Stub.TRANSACTION_* and IInputManager.declaredMethods for targetSdk 35,
        // so fall back to Transsion XOS's verified codes (86/87/88) on confirmed Transsion ROMs.
        if ((reg <= 0 || unreg <= 0 || pilfer <= 0) &&
            isTranssionDevice() && Build.VERSION.SDK_INT in 34..36
        ) {
            if (reg <= 0) reg = 86
            if (unreg <= 0) unreg = 87
            if (pilfer <= 0) pilfer = 88
        }
        txRegisterTranGestureMonitor = reg
        txUnregisterTranGestureMonitor = unreg
        txTranPilferPointers = pilfer
        cachedTranCodesResolved = true
        return reg > 0 && unreg > 0 && pilfer > 0
    }

    private fun isTranMonitorAlive(): Boolean {
        return tranGestureBinder != null && cachedInputBinder?.isBinderAlive == true
    }

    private val postPilferFallbackRunnable = Runnable {
        val minFallbackPx = 18f * resources.displayMetrics.density
        val firedDirection = synchronized(gestureStateLock) {
            val activePending = motionPilfered && !motionFired && eventsAfterPilfer == 0
            val snapPending = pendingFallbackDirection != 0
            val dir = if (activePending) motionSwipeDirection else pendingFallbackDirection
            val downPx = if (activePending) motionMaxDownDeltaPx else pendingFallbackDownDeltaPx
            val upPx = if (activePending) motionMaxUpDeltaPx else pendingFallbackUpDeltaPx
            pendingFallbackDirection = 0
            pendingFallbackDownDeltaPx = 0f
            pendingFallbackUpDeltaPx = 0f
            if ((activePending || snapPending) && !isInstaPayPaused) {
                val now = SystemClock.uptimeMillis()
                if (now - lastShotTime > COOLDOWN_MS) {
                    when {
                        dir >= 0 && downPx >= minFallbackPx -> {
                            motionFired = true
                            lastShotTime = now
                            1
                        }
                        dir < 0 && upPx >= minFallbackPx -> {
                            motionFired = true
                            lastShotTime = now
                            -1
                        }
                        else -> 0
                    }
                } else 0
            } else 0
        }
        if (firedDirection > 0) {
            doScreenshot("3-Finger Swipe")
        } else if (firedDirection < 0 && ThreeFingerPreferences.smartLensSwipeUpEnabled) {
            triggerSmartScreenLens("3-Finger Swipe Up")
        }
    }

    private fun getInputManagerBinder(): android.os.IBinder? {
        try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "input") as? android.os.IBinder
            if (binder != null) return binder
        } catch (_: Exception) {}
        try {
            val imgClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val getInstance = imgClass.getMethod("getInstance")
            val img = getInstance.invoke(null)
            if (img != null) {
                val mImField = imgClass.getDeclaredField("mIm")
                mImField.isAccessible = true
                val iim = mImField.get(img) as? android.os.IInterface
                val binder = iim?.asBinder()
                if (binder != null) return binder
            }
        } catch (_: Exception) {}
        try {
            val im = getSystemService(Context.INPUT_SERVICE) ?: return null
            val mImField = im.javaClass.getDeclaredField("mIm")
            mImField.isAccessible = true
            val iim = mImField.get(im) as? android.os.IInterface
            return iim?.asBinder()
        } catch (_: Exception) {}
        return null
    }

    /**
     * Self-calibrates the exact byte offset of `pointerCount` inside `Parcel.writeTypedObject(MotionEvent, 0)`
     * on this exact Android/OEM build by comparing synthetic 1-, 2-, and 3-pointer MotionEvents.
     * Enables a ~2-microsecond, ZERO-allocation fast-path in `onTransact(code == 1)` for 99.99% of touches
     * (1-finger / 2-finger), completely eliminating JNI MotionEvent allocations and GC pauses during scrolling!
     */
    private fun calibrateMotionEventParcelPointerCountOffset() {
        var ev1: MotionEvent? = null
        var ev2: MotionEvent? = null
        var ev3: MotionEvent? = null
        val p1 = android.os.Parcel.obtain()
        val p2 = android.os.Parcel.obtain()
        val p3 = android.os.Parcel.obtain()
        try {
            fun makeEvent(count: Int): MotionEvent {
                val props = Array(count) { i ->
                    MotionEvent.PointerProperties().apply {
                        id = i
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                }
                val coords = Array(count) { i ->
                    MotionEvent.PointerCoords().apply {
                        x = 100f + i * 20f
                        y = 200f
                        pressure = 1f
                        size = 1f
                    }
                }
                return MotionEvent.obtain(
                    1000L, 1010L, MotionEvent.ACTION_MOVE,
                    count, props, coords,
                    0, 0, 1f, 1f, 0, 0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
                )
            }
            ev1 = makeEvent(1)
            ev2 = makeEvent(2)
            ev3 = makeEvent(3)
            p1.writeTypedObject(ev1, 0)
            p2.writeTypedObject(ev2, 0)
            p3.writeTypedObject(ev3, 0)

            val minSize = minOf(p1.dataSize(), p2.dataSize(), p3.dataSize(), 64)
            var found = -1
            var pos = 4
            while (pos + 8 <= minSize) {
                p1.setDataPosition(pos)
                p2.setDataPosition(pos)
                p3.setDataPosition(pos)
                val v1 = p1.readInt()
                val v2 = p2.readInt()
                val v3 = p3.readInt()
                // Next int in AOSP MotionEvent::writeToParcel is sampleCount (always 1 for synthetic events)
                val s1 = p1.readInt()
                val s2 = p2.readInt()
                val s3 = p3.readInt()
                if (v1 == 1 && v2 == 2 && v3 == 3 && s1 == 1 && s2 == 1 && s3 == 1) {
                    found = pos
                    break
                }
                pos += 4
            }
            parcelPointerCountOffset = found
            Log.w(TAG, "Calibrated MotionEvent parcelPointerCountOffset=$found")
        } catch (t: Throwable) {
            parcelPointerCountOffset = -1
            Log.w(TAG, "MotionEvent parcel offset calibration skipped: ${t.message}")
        } finally {
            p1.recycle()
            p2.recycle()
            p3.recycle()
            try { ev1?.recycle() } catch (_: Throwable) {}
            try { ev2?.recycle() } catch (_: Throwable) {}
            try { ev3?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun registerTranThreeFingerMonitor() {
        if (isTranMonitorAlive()) return
        tranGestureBinder = null
        if (isInstaPayPaused) {
            Log.w(TAG, "Skipping TranThreeFingerMonitor register while InstaPay paused")
            return
        }
        if (!resolveTranTransactionCodes()) {
            Log.d(TAG, "TranGestureMonitor not supported on this device (${Build.MANUFACTURER})")
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        // Bounded backoff on repeated failures (15s normal, 60s after 3 failures — NEVER permanently stops retrying!)
        val backoffMs = if (tranRegisterFailureCount >= 3) 60_000L else 15_000L
        if (lastTranRegisterAttemptElapsed > 0L && nowElapsed - lastTranRegisterAttemptElapsed < backoffMs) {
            return
        }
        if (tranRegisterFailureCount >= 3) {
            tranRegisterFailureCount = 0
        }
        lastTranRegisterAttemptElapsed = nowElapsed
        try {
            val inputBinder = getInputManagerBinder() ?: run {
                tranRegisterFailureCount++
                return
            }
            val desc = "com.transsion.hardware.input.ITranGestureListener"
            val listenerBinder = object : android.os.Binder() {
                override fun onTransact(
                    code: Int,
                    data: android.os.Parcel,
                    reply: android.os.Parcel?,
                    flags: Int
                ): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(desc)
                        return true
                    }
                    if (code == 1) { // TRANSACTION_onTranGestureEvent
                        if ((flags and android.os.IBinder.FLAG_ONEWAY) == 0) {
                            reply?.writeNoException()
                        }
                        if (isInstaPayPaused) return true
                        try {
                            data.enforceInterface(desc)
                            // Ultra-fast ~2us ZERO-allocation path for 1-finger & 2-finger touches:
                            // reads pointerCount directly from the mmap'd Binder Parcel without creating
                            // or recycling a native C++/Java MotionEvent (eliminates 120-240Hz GC & CPU churn!).
                            val pcOffset = parcelPointerCountOffset
                            if (pcOffset >= 4 && motionPointerCount == 0) {
                                val basePos = data.dataPosition()
                                if (data.dataAvail() >= pcOffset + 4) {
                                    val nonNull = data.readInt()
                                    if (nonNull == 0) return true
                                    data.setDataPosition(basePos + pcOffset)
                                    val pointerCount = data.readInt()
                                    if (pointerCount != 3) {
                                        return true
                                    }
                                    data.setDataPosition(basePos)
                                }
                            }
                            val event = data.readTypedObject(MotionEvent.CREATOR)
                            if (event != null) {
                                try {
                                    if (event.pointerCount == 3) {
                                        handlePassiveMotionEvent(event)
                                    } else if (motionPointerCount != 0) {
                                        resetThreeFingerGestureState(
                                            preserveFallback = (event.actionMasked == MotionEvent.ACTION_CANCEL)
                                        )
                                    }
                                } finally {
                                    event.recycle()
                                }
                            }
                        } catch (_: Exception) {}
                        return true
                    }
                    if (code == 2) { // TRANSACTION_onNotifyGestureDetected
                        if ((flags and android.os.IBinder.FLAG_ONEWAY) == 0) {
                            reply?.writeNoException()
                        }
                        try {
                            data.enforceInterface(desc)
                            val event = data.readTypedObject(MotionEvent.CREATOR)
                            val gestureType = data.readInt()
                            event?.recycle()
                            // 67108867 (0x04000003) = TranGestureEventDispatcher.TRIPLE_TYPE_SLIDE_BOTTOM
                            if (gestureType == 67108867 && !isInstaPayPaused) {
                                val now = SystemClock.uptimeMillis()
                                if (now - lastShotTime > COOLDOWN_MS) {
                                    lastShotTime = now
                                    handler.postAtFrontOfQueue { doScreenshot("3-Finger Native Slide") }
                                }
                            }
                        } catch (_: Exception) {}
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }

            val data = android.os.Parcel.obtain()
            val reply = android.os.Parcel.obtain()
            try {
                data.writeInterfaceToken("android.hardware.input.IInputManager")
                data.writeStrongBinder(listenerBinder)
                val bundle = android.os.Bundle().apply {
                    putString("monitorName", "FashaThreeFinger")
                    putInt("pointerCount", 3)
                }
                data.writeTypedObject(bundle, 0)
                inputBinder.transact(txRegisterTranGestureMonitor, data, reply, 0)
                reply.readException()
                val oldInput = cachedInputBinder
                val oldRecipient = inputDeathRecipient
                if (oldInput != null && oldRecipient != null) {
                    try { oldInput.unlinkToDeath(oldRecipient, 0) } catch (_: Exception) {}
                }
                val deathRecipient = android.os.IBinder.DeathRecipient {
                    cachedInputBinder = null
                    tranGestureBinder = null
                    Log.w(TAG, "InputManager binder died -> cleared TranThreeFingerMonitor for clean re-registration")
                }
                try { inputBinder.linkToDeath(deathRecipient, 0) } catch (_: Exception) {}
                inputDeathRecipient = deathRecipient
                cachedInputBinder = inputBinder
                tranGestureBinder = listenerBinder
                tranRegisterFailureCount = 0
                Log.w(TAG, "✅ TranThreeFingerMonitor registered (pointerCount=3, tx=$txRegisterTranGestureMonitor)")
            } finally {
                reply.recycle()
                data.recycle()
            }
        } catch (e: Exception) {
            tranRegisterFailureCount++
            Log.e(TAG, "Error registering TranGestureMonitor (failure #$tranRegisterFailureCount)", e)
        }
    }

    private fun unregisterTranThreeFingerMonitor() {
        val listenerBinder = tranGestureBinder ?: return
        tranGestureBinder = null
        val oldInput = cachedInputBinder
        val oldRecipient = inputDeathRecipient
        if (oldInput != null && oldRecipient != null) {
            try { oldInput.unlinkToDeath(oldRecipient, 0) } catch (_: Exception) {}
        }
        inputDeathRecipient = null
        resetThreeFingerGestureState()
        if (txUnregisterTranGestureMonitor <= 0) return
        try {
            val inputBinder = oldInput?.takeIf { it.isBinderAlive } ?: getInputManagerBinder() ?: return
            val data = android.os.Parcel.obtain()
            val reply = android.os.Parcel.obtain()
            try {
                data.writeInterfaceToken("android.hardware.input.IInputManager")
                data.writeStrongBinder(listenerBinder)
                inputBinder.transact(txUnregisterTranGestureMonitor, data, reply, 0)
                reply.readException()
            } finally {
                reply.recycle()
                data.recycle()
            }
        } catch (_: Exception) {}
    }

    /**
     * Dispatches tranPilferPointers asynchronously off the incoming Binder thread so
     * InputManagerService can NEVER deadlock or stall touch dispatch during onTransact().
     */
    private fun pilferTranPointersAsync() {
        val listenerBinder = tranGestureBinder ?: return
        val txCode = txTranPilferPointers
        if (txCode <= 0) return
        try {
            if (!pilferExecutor.isShutdown) {
                pilferExecutor.execute {
                    pilferTranPointers(listenerBinder, txCode)
                }
            }
        } catch (_: Exception) {}
    }

    private fun pilferTranPointers(listenerBinder: android.os.Binder, txCode: Int) {
        try {
            val inputBinder = cachedInputBinder?.takeIf { it.isBinderAlive }
                ?: getInputManagerBinder()?.also { cachedInputBinder = it }
                ?: return
            val data = android.os.Parcel.obtain()
            val reply = android.os.Parcel.obtain()
            try {
                data.writeInterfaceToken("android.hardware.input.IInputManager")
                data.writeStrongBinder(listenerBinder)
                inputBinder.transact(txCode, data, reply, 0)
                reply.readException()
                Log.w(TAG, "⚡ pilferTranPointers executed async (scroll canceled in foreground app)")
            } finally {
                reply.recycle()
                data.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "pilferTranPointers failed: ${e.message}")
        }
    }

    private fun resetThreeFingerGestureState(preserveFallback: Boolean = false) {
        val cancelFallback = synchronized(gestureStateLock) {
            val keepFallback = preserveFallback && motionPilfered && eventsAfterPilfer == 0 && !motionFired
            if (keepFallback) {
                pendingFallbackDirection = motionSwipeDirection
                pendingFallbackDownDeltaPx = motionMaxDownDeltaPx
                pendingFallbackUpDeltaPx = motionMaxUpDeltaPx
            } else {
                pendingFallbackDirection = 0
                pendingFallbackDownDeltaPx = 0f
                pendingFallbackUpDeltaPx = 0f
            }
            motionPointerCount = 0
            motionStartTime = 0L
            motionFired = false
            motionPilfered = false
            motionMaxDownDeltaPx = 0f
            motionMaxUpDeltaPx = 0f
            motionSwipeDirection = 0
            eventsAfterPilfer = 0
            motionId0 = -1
            motionId1 = -1
            motionId2 = -1
            !keepFallback
        }
        if (cancelFallback) {
            handler.removeCallbacks(postPilferFallbackRunnable)
        }
    }

    private fun handlePassiveMotionEvent(event: MotionEvent) {
        if (isScrollCapturing || scrollTouchShieldViews.isNotEmpty()) return
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_UP ||
            action == MotionEvent.ACTION_CANCEL ||
            action == MotionEvent.ACTION_POINTER_UP ||
            event.pointerCount != 3
        ) {
            val preserveForCancel = (action == MotionEvent.ACTION_CANCEL)
            if (!preserveForCancel) {
                handler.removeCallbacks(postPilferFallbackRunnable)
            }
            resetThreeFingerGestureState(preserveFallback = preserveForCancel)
            return
        }

        val id0 = event.getPointerId(0)
        val id1 = event.getPointerId(1)
        val id2 = event.getPointerId(2)
        val x0 = event.getX(0)
        val y0 = event.getY(0)
        val x1 = event.getX(1)
        val y1 = event.getY(1)
        val x2 = event.getX(2)
        val y2 = event.getY(2)

        var shouldPilfer = false
        var shouldScheduleFallback = false
        var shouldCancelFallback = false
        var shouldFireScreenshot = false
        var shouldFireSmartLens = false

        synchronized(gestureStateLock) {
            if (motionPointerCount != 3 ||
                motionStartTime == 0L ||
                id0 != motionId0 ||
                id1 != motionId1 ||
                id2 != motionId2
            ) {
                motionPointerCount = 3
                motionId0 = id0
                motionId1 = id1
                motionId2 = id2
                motionStartX0 = x0
                motionStartY0 = y0
                motionStartX1 = x1
                motionStartY1 = y1
                motionStartX2 = x2
                motionStartY2 = y2
                motionStartTime = SystemClock.uptimeMillis()
                motionFired = false
                motionPilfered = false
                motionMaxDownDeltaPx = 0f
                motionMaxUpDeltaPx = 0f
                motionSwipeDirection = 0
                eventsAfterPilfer = 0
                pendingFallbackDirection = 0
                pendingFallbackDownDeltaPx = 0f
                pendingFallbackUpDeltaPx = 0f
                shouldCancelFallback = true
            } else if (!motionFired) {
                val now = SystemClock.uptimeMillis()
                val dt = now - motionStartTime
                if (dt > 700L) {
                    motionPointerCount = 0
                    motionStartTime = 0L
                    motionFired = false
                    motionPilfered = false
                    motionMaxDownDeltaPx = 0f
                    motionMaxUpDeltaPx = 0f
                    motionSwipeDirection = 0
                    eventsAfterPilfer = 0
                    pendingFallbackDirection = 0
                    pendingFallbackDownDeltaPx = 0f
                    pendingFallbackUpDeltaPx = 0f
                    motionId0 = -1
                    motionId1 = -1
                    motionId2 = -1
                    shouldCancelFallback = true
                } else {
                    if (motionPilfered) {
                        eventsAfterPilfer++
                        shouldCancelFallback = true
                    }

                    val dy0 = y0 - motionStartY0
                    val dy1 = y1 - motionStartY1
                    val dy2 = y2 - motionStartY2
                    val up0 = -dy0
                    val up1 = -dy1
                    val up2 = -dy2
                    val dx0 = abs(x0 - motionStartX0)
                    val dx1 = abs(x1 - motionStartX1)
                    val dx2 = abs(x2 - motionStartX2)
                    val minDownDelta = minOf(dy0, dy1, dy2)
                    if (minDownDelta > motionMaxDownDeltaPx) {
                        motionMaxDownDeltaPx = minDownDelta
                    }
                    val minUpDelta = minOf(up0, up1, up2)
                    if (minUpDelta > motionMaxUpDeltaPx) {
                        motionMaxUpDeltaPx = minUpDelta
                    }

                    val earlyPilferPx = if (cachedEarlyPilferPx > 0f) {
                        cachedEarlyPilferPx
                    } else {
                        (20f * resources.displayMetrics.density).also { cachedEarlyPilferPx = it }
                    }

                    // Stage 1A: Safe pointer pilfering for deliberate vertical 3-finger DOWN (20dp + strong vertical dominance)
                    if (!motionPilfered && !isInstaPayPaused &&
                        dy0 >= earlyPilferPx && dy1 >= earlyPilferPx && dy2 >= earlyPilferPx &&
                        dy0 > dx0 * 1.4f && dy1 > dx1 * 1.4f && dy2 > dx2 * 1.4f
                    ) {
                        motionPilfered = true
                        motionSwipeDirection = 1
                        eventsAfterPilfer = 0
                        shouldPilfer = true
                        shouldScheduleFallback = true
                    } else if (!motionPilfered && !isInstaPayPaused &&
                        ThreeFingerPreferences.smartLensSwipeUpEnabled &&
                        up0 >= earlyPilferPx && up1 >= earlyPilferPx && up2 >= earlyPilferPx &&
                        up0 > dx0 * 1.4f && up1 > dx1 * 1.4f && up2 > dx2 * 1.4f
                    ) {
                        // Stage 1B: Safe pointer pilfering for deliberate vertical 3-finger UP (Smart Screen Lens)
                        motionPilfered = true
                        motionSwipeDirection = -1
                        eventsAfterPilfer = 0
                        shouldPilfer = true
                        shouldScheduleFallback = true
                    }

                    val minSwipePx = if (cachedMinSwipePx > 0f) {
                        cachedMinSwipePx
                    } else {
                        (28f * resources.displayMetrics.density).also { cachedMinSwipePx = it }
                    }
                    // Stage 2A: Confirm 3-finger DOWNWARD swipe -> capture screenshot immediately
                    if (dy0 >= minSwipePx && dy1 >= minSwipePx && dy2 >= minSwipePx &&
                        dy0 > dx0 * 1.25f && dy1 > dx1 * 1.25f && dy2 > dx2 * 1.25f
                    ) {
                        shouldCancelFallback = true
                        shouldScheduleFallback = false
                        if (now - lastShotTime > COOLDOWN_MS && !isInstaPayPaused) {
                            if (!motionPilfered) {
                                motionPilfered = true
                                shouldPilfer = true
                            }
                            motionSwipeDirection = 1
                            motionFired = true
                            lastShotTime = now
                            shouldFireScreenshot = true
                        }
                    } else if (ThreeFingerPreferences.smartLensSwipeUpEnabled &&
                        up0 >= minSwipePx && up1 >= minSwipePx && up2 >= minSwipePx &&
                        up0 > dx0 * 1.25f && up1 > dx1 * 1.25f && up2 > dx2 * 1.25f
                    ) {
                        // Stage 2B: Confirm 3-finger UPWARD swipe -> launch Smart Screen Lens
                        shouldCancelFallback = true
                        shouldScheduleFallback = false
                        if (now - lastShotTime > COOLDOWN_MS && !isInstaPayPaused) {
                            if (!motionPilfered) {
                                motionPilfered = true
                                shouldPilfer = true
                            }
                            motionSwipeDirection = -1
                            motionFired = true
                            lastShotTime = now
                            shouldFireSmartLens = true
                        }
                    }
                }
            }
        }

        if (shouldCancelFallback) {
            handler.removeCallbacks(postPilferFallbackRunnable)
        }
        if (shouldPilfer) {
            pilferTranPointersAsync()
        }
        if (shouldScheduleFallback) {
            handler.removeCallbacks(postPilferFallbackRunnable)
            handler.postDelayed(postPilferFallbackRunnable, 95L)
        }
        if (shouldFireScreenshot) {
            handler.postAtFrontOfQueue {
                doScreenshot("3-Finger Swipe")
            }
        } else if (shouldFireSmartLens) {
            handler.postAtFrontOfQueue {
                triggerSmartScreenLens("3-Finger Swipe Up")
            }
        }
    }

    override fun onGesture(gestureEvent: AccessibilityGestureEvent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val gestureId = gestureEvent.gestureId
            Log.w(TAG, "Multi-finger gesture detected: $gestureId")
            if (gestureId == GESTURE_3_FINGER_SWIPE_UP && ThreeFingerPreferences.smartLensSwipeUpEnabled) {
                val now = SystemClock.uptimeMillis()
                if (now - lastShotTime > COOLDOWN_MS && !isInstaPayPaused) {
                    lastShotTime = now
                    triggerSmartScreenLens("3-Finger Up Gesture")
                    return true
                }
            } else if (gestureId == GESTURE_3_FINGER_SWIPE_DOWN ||
                gestureId == GESTURE_3_FINGER_SINGLE_TAP ||
                gestureId == GESTURE_3_FINGER_DOUBLE_TAP) {
                val now = SystemClock.uptimeMillis()
                if (now - lastShotTime > COOLDOWN_MS && !isInstaPayPaused) {
                    lastShotTime = now
                    vibrate()
                    doScreenshot("3-Finger Gesture ($gestureId)")
                    return true
                }
            }
        }
        return super.onGesture(gestureEvent)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    @Deprecated("Deprecated in Java", ReplaceWith("onGesture(gestureEvent)"))
    override fun onGesture(gestureId: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (gestureId == GESTURE_3_FINGER_SWIPE_UP && ThreeFingerPreferences.smartLensSwipeUpEnabled) {
                val now = SystemClock.uptimeMillis()
                if (now - lastShotTime > COOLDOWN_MS && !isInstaPayPaused) {
                    lastShotTime = now
                    triggerSmartScreenLens("3-Finger Up Gesture")
                    return true
                }
            } else if (gestureId == GESTURE_3_FINGER_SWIPE_DOWN ||
                gestureId == GESTURE_3_FINGER_SINGLE_TAP) {
                val now = SystemClock.uptimeMillis()
                if (now - lastShotTime > COOLDOWN_MS && !isInstaPayPaused) {
                    lastShotTime = now
                    vibrate()
                    doScreenshot("3-Finger Gesture ($gestureId)")
                    return true
                }
            }
        }
        return super.onGesture(gestureId)
    }

    // ════════════════════════════════════════════════════════════════
    // SILENT TWO-WAY CALL RECORDER ENGINE
    // ════════════════════════════════════════════════════════════════

    // ════════════════════════════════════════════════════════════════
    // HARDWARE-INTEGRATED TWO-WAY CALL RECORDING ENGINE (INFINIX / TRANSSION)
    // ════════════════════════════════════════════════════════════════

    private var callWatchRunnable: Runnable? = null
    private var callRecordRetryRunnable: Runnable? = null
    private var confirmDialogWatcherRunnable: Runnable? = null
    private var callRecordAttemptToken = 0L
    private var lastCallRecordToggleTime = 0L

    @Volatile
    private var isCallRecordingActive = false

    @Volatile
    private var userRequestedRecordTime = 0L

    private fun handleCallRecordAction() {
        val now = SystemClock.uptimeMillis()
        // If SmartCaller's confirmation card is already on screen, confirm it instead of opening a second card.
        if (isSmartCallerDialogPresent()) {
            userRequestedRecordTime = now
            Log.w(TAG, "⚡ SmartCaller record card already visible -> confirming directly")
            autoConfirmSmartCallerDialog()
            return
        }
        if ((confirmDialogWatcherRunnable != null || callRecordRetryRunnable != null) &&
            now - lastCallRecordToggleTime < 800L
        ) {
            Log.w(TAG, "Call record start already in progress — ignoring duplicate chord")
            return
        }
        if (now - lastCallRecordToggleTime < 550L) {
            Log.w(TAG, "Call record toggle debounced")
            return
        }
        lastCallRecordToggleTime = now

        // Ensure no stray secondary CallRecorderManager session runs concurrently
        if (CallRecorderManager.isCurrentlyRecording()) {
            CallRecorderManager.stopCallRecording(this)
        }

        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        callRecordRetryRunnable = null
        confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
        confirmDialogWatcherRunnable = null
        val token = ++callRecordAttemptToken

        // Single clean mechanism: Infinix SmartCaller native two-way call recorder
        userRequestedRecordTime = now
        setInteractiveWindowsRetrievalEnabled(true, autoDisableAfterMs = 3500L)
        Log.w(TAG, "📞 Triggering instant Infinix SmartCaller two-way call record (token=$token)")
        toggleInfinixRecordButton(attempt = 0, token = token, expandedMore = false)
    }

    private fun detectNodeRecordingActive(node: AccessibilityNodeInfo, text: String, desc: String): Boolean {
        val lowerText = text.trim().lowercase()
        val lowerDesc = desc.trim().lowercase()
        return node.isSelected ||
            node.isChecked ||
            Regex("""^\d{1,2}:\d{2}$""").matches(lowerText) ||
            lowerText.contains("stop") ||
            lowerText.contains("إيقاف") ||
            lowerDesc.contains("stop") ||
            lowerDesc.contains("إيقاف")
    }

    private fun onNativeSmartCallerRecordClicked(wasAlreadyRecording: Boolean, token: Long) {
        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        callRecordRetryRunnable = null
        isCallRecordingActive = !wasAlreadyRecording
        if (isCallRecordingActive) {
            secretHapticTick(2)
            startSmartCallerDialogWatcher(token, allowManualDialog = false)
            startCallEndWatcher()
            Log.w(TAG, "✅ Native SmartCaller two-way recording clicked -> watching for auto-confirm")
        } else {
            userRequestedRecordTime = 0L
            confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
            confirmDialogWatcherRunnable = null
            callWatchRunnable?.let { handler.removeCallbacks(it) }
            callWatchRunnable = null
            recomputeInteractiveWindowsState()
            secretHapticTick(1)
            Log.w(TAG, "⏹️ Native SmartCaller two-way recording STOPPED")
        }
    }

    /** Bounded 40ms watcher (max 36 checks ≈ 1.44s) strictly after explicit user Vol Up+Down chord. */
    private fun startSmartCallerDialogWatcher(token: Long, @Suppress("UNUSED_PARAMETER") allowManualDialog: Boolean = false) {
        if (userRequestedRecordTime == 0L) return
        confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
        var checks = 0
        val maxChecks = 36
        val watcher = object : Runnable {
            override fun run() {
                if (callRecordAttemptToken != token || userRequestedRecordTime == 0L || checks >= maxChecks) {
                    confirmDialogWatcherRunnable = null
                    if (checks >= maxChecks) {
                        userRequestedRecordTime = 0L
                        recomputeInteractiveWindowsState()
                    }
                    return
                }
                checks++
                if (autoConfirmSmartCallerDialog()) {
                    confirmDialogWatcherRunnable = null
                    return
                }
                handler.postDelayed(this, 40L)
            }
        }
        confirmDialogWatcherRunnable = watcher
        handler.postDelayed(watcher, 15L)
    }

    private fun scheduleRecordRetry(attempt: Int, token: Long, expandedMore: Boolean, delayMs: Long = 35L) {
        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            if (callRecordAttemptToken == token) {
                toggleInfinixRecordButton(attempt = attempt, token = token, expandedMore = expandedMore)
            }
        }
        callRecordRetryRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun collectSmartCallerCandidateRoots(
        eventSource: AccessibilityNodeInfo? = null,
        strictInCallOnly: Boolean = false
    ): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun addUnique(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val pkg = node.packageName?.toString()?.lowercase() ?: ""
            val allowed = if (strictInCallOnly) {
                pkg == "com.sh.smart.caller" || pkg.contains("incallui") || pkg == "com.android.phone"
            } else {
                pkg == "com.sh.smart.caller" ||
                    pkg.contains("incallui") ||
                    pkg.contains("dialer") ||
                    pkg == "com.android.phone" ||
                    pkg == "android" ||
                    pkg.contains("transsion") ||
                    pkg.isEmpty()
            }
            if (allowed && !result.any { it == node }) {
                result.add(node)
            }
        }

        addUnique(eventSource)
        try {
            // Check higher z-order / dialog windows before the underlying activity window.
            for (w in windows.asReversed()) {
                addUnique(w.root)
            }
        } catch (_: Exception) {}
        addUnique(rootInActiveWindow)
        return result
    }

    private fun toggleInfinixRecordButton(
        attempt: Int = 0,
        token: Long = callRecordAttemptToken,
        expandedMore: Boolean = false
    ): Boolean {
        if (token != callRecordAttemptToken) return false
        try {
            // Never click the InCall record button again if a disclaimer card is already showing.
            if (isSmartCallerDialogPresent()) {
                autoConfirmSmartCallerDialog()
                return true
            }

            val inCallRoots = collectSmartCallerCandidateRoots(strictInCallOnly = true)

            if (inCallRoots.isEmpty()) {
                if (attempt >= 5) {
                    userRequestedRecordTime = 0L
                    recomputeInteractiveWindowsState()
                    Log.w(TAG, "InCall UI did not surface after $attempt attempts — aborting cleanly")
                    return false
                }
                if (attempt == 0) {
                    Log.w(TAG, "InCall UI not visible -> bringing to front via TelecomManager.showInCallScreen")
                    try {
                        val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                        @Suppress("DEPRECATION")
                        tm?.showInCallScreen(false)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Error showing in-call screen", t)
                    }
                }
                scheduleRecordRetry(attempt + 1, token, expandedMore)
                return true
            }

            // 1. Direct primary IDs for Infinix / Transsion InCall UI
            val primaryRecordIds = listOf(
                "com.sh.smart.caller:id/record_button",
                "com.sh.smart.caller:id/voice_recording_button",
                "com.sh.smart.caller:id/voice_recording_button_flip",
                "com.sh.smart.caller:id/tv_recorder",
                "com.sh.smart.caller:id/record_icon",
                "record_button",
                "voice_recording_button",
                "tv_recorder",
                "record_icon"
            )

            for (root in inCallRoots) {
                for (id in primaryRecordIds) {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (!node.isVisibleToUser) continue
                        val text = node.text?.toString() ?: ""
                        val desc = node.contentDescription?.toString() ?: ""
                        val wasRec = detectNodeRecordingActive(node, text, desc)
                        if (performSafeClick(node)) {
                            Log.w(TAG, "Clicked native record button by primary ID: $id (text='$text', wasRec=$wasRec)")
                            onNativeSmartCallerRecordClicked(wasRec, token)
                            return true
                        }
                    }
                }

                // 2. Slot IDs (including SmartCaller OSCheckableLabeledButton grid slots) only when clearly labeled Record / Stop / Timer
                val slotIds = listOf(
                    "com.sh.smart.caller:id/incall_sixth_button",
                    "com.sh.smart.caller:id/incall_fifth_button",
                    "com.sh.smart.caller:id/incall_fourth_button",
                    "com.sh.smart.caller:id/incall_third_button",
                    "com.sh.smart.caller:id/incall_first_button",
                    "com.sh.smart.caller:id/one_button",
                    "com.sh.smart.caller:id/four_a_button",
                    "com.sh.smart.caller:id/eight_button"
                )
                for (id in slotIds) {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (!node.isVisibleToUser) continue
                        val text = node.text?.toString() ?: ""
                        val desc = node.contentDescription?.toString() ?: ""
                        val combined = "$text $desc".lowercase()
                        val isTimer = isCallRecordingActive && Regex("""^\d{1,2}:\d{2}$""").matches(text.trim())
                        if (!isTimer &&
                            !combined.contains("record") &&
                            !combined.contains("تسجيل") &&
                            !combined.contains("إيقاف") &&
                            !combined.contains("stop")
                        ) {
                            continue
                        }
                        val wasRec = detectNodeRecordingActive(node, text, desc)
                        if (performSafeClick(node)) {
                            Log.w(TAG, "Clicked native slot button: $id (text='$text', wasRec=$wasRec)")
                            onNativeSmartCallerRecordClicked(wasRec, token)
                            return true
                        }
                    }
                }

                // 3. Concise visible-node search inside SmartCaller only
                if (findAndClickRecordNode(root, attempt, token, expandedMore)) {
                    return true
                }
            }

            if (attempt < 5) {
                scheduleRecordRetry(attempt + 1, token, expandedMore)
                return true
            }
            userRequestedRecordTime = 0L
            recomputeInteractiveWindowsState()
            Log.w(TAG, "SmartCaller record button not found after retries")
        } catch (t: Throwable) {
            Log.e(TAG, "Error clicking native record button", t)
            userRequestedRecordTime = 0L
            recomputeInteractiveWindowsState()
        }
        return false
    }

    private fun findAndClickRecordNode(
        root: AccessibilityNodeInfo,
        attempt: Int,
        token: Long,
        expandedMore: Boolean
    ): Boolean {
        val stack = mutableListOf<AccessibilityNodeInfo>()
        stack.add(root)
        var moreNode: AccessibilityNodeInfo? = null

        while (stack.isNotEmpty()) {
            val node = stack.removeAt(stack.size - 1)
            if (!node.isVisibleToUser) continue

            val text = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            val viewId = node.viewIdResourceName?.lowercase() ?: ""
            val lowerText = text.lowercase()
            val lowerDesc = desc.lowercase()

            val isDisclaimer = lowerText.contains("laws") || lowerText.contains("stored locally") ||
                               lowerText.contains("إذن") || lowerText.contains("محلي") || lowerText.contains("امتثال") ||
                               lowerText.contains("قوانين")
            val isDialogButton = viewId.contains("btn_positive") || viewId.contains("positive_button") ||
                                 viewId.endsWith("button1") || viewId.contains("mbtnok")

            if (!isDisclaimer && !isDialogButton && text.length <= 28 && desc.length <= 28) {
                val isTimerWhileRec = isCallRecordingActive && Regex("""^\d{1,2}:\d{2}$""").matches(lowerText)
                val matchesRecord = isTimerWhileRec ||
                    lowerText == "record" || lowerText == "recording" ||
                    lowerText == "تسجيل" || lowerText == "جاري التسجيل" ||
                    lowerDesc == "record" || lowerDesc == "recording" ||
                    lowerDesc == "تسجيل" ||
                    ((lowerText.contains("record") || lowerDesc.contains("record") ||
                        lowerText.contains("تسجيل") || lowerDesc.contains("تسجيل")) &&
                        !lowerText.contains("auto") && !lowerText.contains("تلقائي"))

                if (matchesRecord) {
                    val wasRec = detectNodeRecordingActive(node, text, desc)
                    if (performSafeClick(node)) {
                        Log.w(TAG, "Clicked native record node: text='$text', desc='$desc', id='$viewId', wasRec=$wasRec")
                        onNativeSmartCallerRecordClicked(wasRec, token)
                        return true
                    }
                }
            }

            if (!expandedMore &&
                (lowerText == "more" || lowerText == "المزيد" || lowerDesc == "more" ||
                    lowerDesc == "المزيد" || lowerDesc == "arrow_up2" ||
                    viewId.contains("more_button") || viewId.contains("gird_more"))
            ) {
                if (moreNode == null && (node.isClickable || node.parent?.isClickable == true)) {
                    moreNode = node
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    stack.add(child)
                }
            }
        }

        if (!expandedMore && moreNode != null) {
            Log.w(TAG, "⚡ 'Record' hidden in secondary sheet; expanding 'More' once...")
            if (performSafeClick(moreNode)) {
                scheduleRecordRetry(attempt + 1, token, expandedMore = true, delayMs = 45L)
                return true
            }
        }

        return false
    }

    private fun performSafeClick(node: AccessibilityNodeInfo): Boolean {
        // 1. Try node directly
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        // 2. Try climbing up parents (e.g. OSCheckableLabeledButton container)
        var cur: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur.parent
            depth++
        }
        // 3. Fallback: Dispatch synthetic touch at node screen center
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0 && bounds.centerX() > 0 && bounds.centerY() > 0) {
            Log.w(TAG, "⚡ performSafeClick falling back to gesture click at (${bounds.centerX()}, ${bounds.centerY()})")
            return dispatchGestureClick(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        return false
    }

    private fun dispatchGestureClick(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        if (!AccessibilityHelper.hasSecureSettingsPermission(this)) return false
        GestureBridgeAccessibilityService.acquireAndRun(this, timeoutMs = 1200L, leaseMs = 2000L) { bridge ->
            bridge?.dispatchGestureSafe(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        GestureBridgeAccessibilityService.releaseNow(this@ThreeFingerAccessibilityService)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        GestureBridgeAccessibilityService.releaseNow(this@ThreeFingerAccessibilityService)
                    }
                },
                handler
            )
        }
        return true
    }

    /** Guards against mistaking SmartCaller's background InCall grid action buttons for a dialog confirm button. */
    private fun isInCallGridActionNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 3) {
            val cls = cur.className?.toString() ?: ""
            if (cls.contains("OSCheckableLabeledButton") || cls.contains("OSBaseButton")) {
                return true
            }
            val viewId = cur.viewIdResourceName?.lowercase() ?: ""
            if (viewId.contains("record_button") ||
                viewId.contains("voice_recording_button") ||
                viewId.contains("incall_") ||
                viewId.contains("one_button") ||
                viewId.contains("four_a_button") ||
                viewId.contains("eight_button") ||
                viewId.contains("tv_recorder")
            ) {
                return true
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun hasSmartCallerDisclaimerDialog(root: AccessibilityNodeInfo): Boolean {
        val disclaimerQueries = listOf(
            "According to the laws",
            "laws of your country",
            "Recordings will be stored",
            "prior permission",
            "recording feature",
            "comply with the laws",
            "Start Recording",
            "Start recording",
            "Start record",
            "سيتم تخزين التسجيلات",
            "تخزين التسجيلات",
            "تسجيل المكالمات",
            "ميزة تسجيل المكالمات",
            "وفقاً لقوانين",
            "وفقا لقوانين",
            "إذنًا مسبقًا",
            "إذن مسبق",
            "اذن مسبق",
            "ميزة التسجيل",
            "الامتثال للقوانين",
            "بدء التسجيل"
        )
        for (q in disclaimerQueries) {
            if (root.findAccessibilityNodeInfosByText(q).any { it.isVisibleToUser && !isInCallGridActionNode(it) }) {
                return true
            }
        }
        return false
    }

    private fun isSmartCallerDialogPresent(eventSource: AccessibilityNodeInfo? = null): Boolean {
        try {
            for (root in collectSmartCallerCandidateRoots(eventSource)) {
                if (hasSmartCallerDisclaimerDialog(root)) return true
            }
        } catch (_: Exception) {}
        return false
    }

    @Volatile private var lastDialogConfirmTime = 0L

    private fun onSmartCallerDialogConfirmed(now: Long) {
        lastDialogConfirmTime = now
        userRequestedRecordTime = 0L
        ++callRecordAttemptToken
        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        callRecordRetryRunnable = null
        confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
        confirmDialogWatcherRunnable = null
        isCallRecordingActive = true
        recomputeInteractiveWindowsState()
        startCallEndWatcher()
    }

    /**
     * Auto-confirms the native SmartCaller recording disclaimer card cleanly and safely.
     * NEVER clicks generic dialog positive IDs (like android:id/button1 or btn_positive) outside
     * a root verified to contain SmartCaller's call-recording disclaimer text.
     */
    private fun autoConfirmSmartCallerDialog(eventSource: AccessibilityNodeInfo? = null): Boolean {
        val now = SystemClock.uptimeMillis()
        // HARD SAFETY GUARD: NEVER auto-click anything in the dialer unless the user explicitly
        // pressed Vol Up + Vol Down within the last 5 seconds!
        if (userRequestedRecordTime == 0L || (now - userRequestedRecordTime) > 5_000L) {
            return false
        }
        if (now - lastDialogConfirmTime < 400L) {
            return false
        }

        try {
            val candidateRoots = collectSmartCallerCandidateRoots(eventSource)

            // Pass 1: Direct recording-specific button text ("Start Recording" / "بدء التسجيل")
            val explicitStartTexts = listOf(
                "Start Recording",
                "Start recording",
                "Start record",
                "بدء التسجيل"
            )
            for (root in candidateRoots) {
                for (txt in explicitStartTexts) {
                    val nodes = root.findAccessibilityNodeInfosByText(txt)
                    for (n in nodes) {
                        if (!n.isVisibleToUser || isInCallGridActionNode(n)) continue
                        val cls = n.className?.toString() ?: ""
                        if (!cls.contains("Button", ignoreCase = true) && !n.isClickable && n.parent?.isClickable != true) {
                            continue
                        }
                        if (performSafeClick(n)) {
                            onSmartCallerDialogConfirmed(now)
                            Log.w(TAG, "⚡ Confirmed SmartCaller Start Recording card via explicit text: $txt")
                            return true
                        }
                    }
                }
            }

            // Pass 2: Filter to roots VERIFIED to contain SmartCaller's call-recording disclaimer FIRST.
            val dialogRoots = candidateRoots.filter { hasSmartCallerDisclaimerDialog(it) }
            if (dialogRoots.isEmpty()) return false

            val confirmIds = listOf(
                "com.sh.smart.caller:id/btn_positive",
                "com.transsion.widgetslib:id/btn_positive",
                "com.transsion.widgetslib:id/positive_button",
                "com.transsion.widgetslib:id/os_positive_button",
                "com.sh.smart.caller:id/positive_button",
                "com.sh.smart.caller:id/confirm_button",
                "com.sh.smart.caller:id/mbtnOk",
                "com.sh.smart.caller:id/agreeBtn",
                "android:id/button1",
                "btn_positive",
                "positive_button"
            )

            for (root in dialogRoots) {
                for (id in confirmIds) {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (n in nodes) {
                        if (!n.isVisibleToUser || isInCallGridActionNode(n)) continue
                        if (performSafeClick(n)) {
                            onSmartCallerDialogConfirmed(now)
                            Log.w(TAG, "⚡ Confirmed verified SmartCaller disclaimer via ID: $id")
                            return true
                        }
                    }
                }
            }

            val confirmTexts = listOf(
                "Start Recording",
                "Start record",
                "Agree",
                "Confirm",
                "OK",
                "Allow",
                "Turn on",
                "Continue",
                "بدء التسجيل",
                "موافق",
                "حسنا",
                "حسناً",
                "حسنًا",
                "متابعة",
                "أوافق",
                "اوافق",
                "تشغيل"
            )
            for (root in dialogRoots) {
                for (txt in confirmTexts) {
                    val nodes = root.findAccessibilityNodeInfosByText(txt)
                    for (n in nodes) {
                        if (!n.isVisibleToUser || isInCallGridActionNode(n)) continue
                        val cls = n.className?.toString() ?: ""
                        if (!cls.contains("Button", ignoreCase = true) && !n.isClickable && n.parent?.isClickable != true) {
                            continue
                        }
                        if (performSafeClick(n)) {
                            onSmartCallerDialogConfirmed(now)
                            Log.w(TAG, "⚡ Confirmed verified SmartCaller disclaimer via text: $txt")
                            return true
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error in autoConfirmSmartCallerDialog", t)
        }
        return false
    }

    private fun startCallEndWatcher() {
        callWatchRunnable?.let { handler.removeCallbacks(it) }
        val watcher = object : Runnable {
            override fun run() {
                if (!isCallRecordingActive) return
                if (!CallRecorderManager.isCellularCallActive(this@ThreeFingerAccessibilityService)) {
                    Log.w(TAG, "Cellular call ended -> clearing recording state")
                    stopCallRecordingInternal()
                    return
                }
                val intervalMs = if (callStateListenerRegistered) 1500L else 750L
                handler.postDelayed(this, intervalMs)
            }
        }
        callWatchRunnable = watcher
        handler.postDelayed(watcher, if (callStateListenerRegistered) 1500L else 750L)
    }

    private fun stopCallRecordingInternal() {
        ++callRecordAttemptToken
        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        callRecordRetryRunnable = null
        confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
        confirmDialogWatcherRunnable = null
        callWatchRunnable?.let { handler.removeCallbacks(it) }
        callWatchRunnable = null
        userRequestedRecordTime = 0L
        recomputeInteractiveWindowsState()
        if (isCallRecordingActive) {
            isCallRecordingActive = false
            secretHapticTick(1)
            Log.w(TAG, "⏹️ Native call recording session state cleared")
        }
        if (CallRecorderManager.isCurrentlyRecording()) {
            CallRecorderManager.stopCallRecording(this)
        }
    }

    private fun secretHapticTick(ticks: Int) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null && vib.hasVibrator()) {
                if (ticks == 1) {
                    val timings = longArrayOf(0, 90, 80, 110)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib.vibrate(VibrationEffect.createWaveform(timings, -1))
                    } else {
                        @Suppress("DEPRECATION")
                        vib.vibrate(timings, -1)
                    }
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib.vibrate(VibrationEffect.createOneShot(140L, VibrationEffect.DEFAULT_AMPLITUDE))
                    } else {
                        @Suppress("DEPRECATION")
                        vib.vibrate(140L)
                    }
                }
            }
        } catch (_: Exception) {}
    }


    // ════════════════════════════════════════════════════════════════
    // REGION SCREEN RECORDER WITH INTERNAL AUDIO
    // ════════════════════════════════════════════════════════════════

    private var screenRecordRegionView: ScreenRecordRegionView? = null
    private var screenRecordRegionParams: WindowManager.LayoutParams? = null
    private var screenRecordBarView: View? = null
    private var screenRecordBarParams: WindowManager.LayoutParams? = null
    private var isScreenRecordActive = false
    private var userMovedBarManually = false
    private var screenRecordFinishedReceiver: BroadcastReceiver? = null
    @Volatile private var screenRecordSessionToken = 0L

    private fun startScreenRecordRegionSelect() {
        dismissScreenRecordOverlay(stopService = false, saveRecording = false)
        val sessionToken = ++screenRecordSessionToken
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager) ?: return
        val density = resources.displayMetrics.density
        userMovedBarManually = false

        try {
            // 1. Interactive Region Selection Frame View (strictly bounded to visible screen)
            val regionView = ScreenRecordRegionView(this)
            val regionParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            wm.addView(regionView, regionParams)
            screenRecordRegionView = regionView
            screenRecordRegionParams = regionParams

            // 2. Floating Start / Full / Cancel Pill Bar
            val themedContext = ContextThemeWrapper(this, R.style.Theme_ThreeFingerShot)
            val barView = LayoutInflater.from(themedContext).inflate(R.layout.layout_screen_record_bar, null)
            val btnStart = barView.findViewById<View>(R.id.btnRecordStart)
            val btnFull = barView.findViewById<View>(R.id.btnRecordFull)
            val tvFull = barView.findViewById<android.widget.TextView>(R.id.tvRecordFull)
            val btnCancel = barView.findViewById<View>(R.id.btnRecordCancel)

            val navInsetPx = getBottomNavBarInsetPx(wm)
            val barParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = navInsetPx + (18 * density).toInt()
            }
            wm.addView(barView, barParams)
            screenRecordBarView = barView
            screenRecordBarParams = barParams

            // When user drags the crop frame, fade the bar and make it non-touchable so it NEVER blocks reaching any screen area!
            regionView.onDragStateChanged = { isDragging, rect ->
                if (isDragging) {
                    barView.alpha = 0.15f
                    barParams.flags = barParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    try { wm.updateViewLayout(barView, barParams) } catch (_: Exception) {}
                } else {
                    barView.alpha = 1f
                    barParams.flags = barParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    if (!userMovedBarManually) {
                        val (_, liveScreenH) = currentScreenSize(wm)
                        val bottomMargin = getBottomNavBarInsetPx(wm) + (18 * density).toInt()
                        val bottomZone = liveScreenH - bottomMargin - (92 * density)
                        val topZone = 110 * density
                        if (rect.bottom > bottomZone && rect.top > topZone) {
                            barParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                            barParams.y = (36 * density).toInt()
                        } else {
                            barParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                            barParams.y = bottomMargin
                        }
                    }
                    try { wm.updateViewLayout(barView, barParams) } catch (_: Exception) {}
                }
            }

            btnStart.setOnClickListener {
                btnStart.isEnabled = false
                btnFull?.visibility = View.GONE
                beginScreenRecordingFromSelection(sessionToken, regionView, barView, btnStart, btnFull)
            }

            btnFull?.setOnClickListener {
                val isFull = regionView.toggleFullScreen()
                tvFull?.text = if (isFull) getString(R.string.screen_record_box) else getString(R.string.screen_record_full)
                vibrateSnap()
            }

            regionView.onRegionChanged = { _ ->
                tvFull?.text = if (regionView.isFullScreen) {
                    getString(R.string.screen_record_box)
                } else {
                    getString(R.string.screen_record_full)
                }
            }

            btnCancel.setOnClickListener {
                btnCancel.isEnabled = false
                dismissScreenRecordOverlay(stopService = true, saveRecording = false)
            }

            // Make the whole bar (and its buttons) freely draggable anywhere on screen; short tap = click
            attachScreenRecordBarDrag(barView, barView, wm)
            attachScreenRecordBarDrag(btnStart, barView, wm)
            if (btnFull != null) attachScreenRecordBarDrag(btnFull, barView, wm)
            attachScreenRecordBarDrag(btnCancel, barView, wm)

            registerScreenRecordFinishedReceiver()
        } catch (e: Exception) {
            Log.e(TAG, "Error showing screen record region selector", e)
            dismissScreenRecordOverlay(stopService = false, saveRecording = false)
        }
    }

    private fun registerScreenRecordFinishedReceiver() {
        if (screenRecordFinishedReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ScreenRecorderService.ACTION_RECORDING_FINISHED) {
                    handler.post {
                        dismissScreenRecordOverlay(stopService = false, saveRecording = false)
                    }
                }
            }
        }
        screenRecordFinishedReceiver = receiver
        val filter = IntentFilter(ScreenRecorderService.ACTION_RECORDING_FINISHED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(
                    receiver,
                    filter,
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                    handler,
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                registerReceiver(
                    receiver,
                    filter,
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                    handler
                )
            }
        } catch (_: Exception) {}
    }

    private fun unregisterScreenRecordFinishedReceiver() {
        screenRecordFinishedReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        screenRecordFinishedReceiver = null
    }

    private fun beginScreenRecordingFromSelection(
        sessionToken: Long,
        regionView: ScreenRecordRegionView,
        barView: View,
        btnStart: View,
        btnFull: View?
    ) {
        val selectedRect = regionView.getSelectedRectInScreenPx()
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager) ?: return
        val metrics = resources.displayMetrics
        val (screenW, screenH) = currentScreenSize(wm)

        // Hide overlay with GONE + FLAG_NOT_TOUCHABLE so it NEVER blocks touches while permission trampoline runs!
        regionView.visibility = View.GONE
        barView.visibility = View.GONE
        screenRecordRegionParams?.let { rp ->
            rp.flags = rp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            try { wm.updateViewLayout(regionView, rp) } catch (_: Exception) {}
        }
        screenRecordBarParams?.let { bp ->
            bp.flags = bp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            try { wm.updateViewLayout(barView, bp) } catch (_: Exception) {}
        }

        ScreenRecordPermissionActivity.onPermissionResult = { resultCode, resultData ->
            handler.post {
                if (screenRecordSessionToken != sessionToken) return@post
                if (resultCode == android.app.Activity.RESULT_OK && resultData != null) {
                    // REMOVE the region frame view completely during recording!
                    screenRecordRegionView?.let { rv ->
                        try { wm.removeViewImmediate(rv) } catch (_: Exception) {}
                    }
                    screenRecordRegionView = null
                    screenRecordRegionParams = null

                    // If the user selected the region in Landscape (e.g. YouTube fullscreen) and SystemUI's
                    // permission dialog momentarily rotated the screen to Portrait, wait 260ms for Landscape
                    // to finish restoring and always preserve the user's true screenW x screenH & selectedRect!
                    val (curW, curH) = currentScreenSize(wm)
                    val startDelayMs = if ((curW > curH) != (screenW > screenH)) 260L else 0L

                    handler.postDelayed({
                        if (screenRecordSessionToken != sessionToken) return@postDelayed
                        // REMOVE the floating bar completely so 0 pixels of any bar exist in the recorded video!
                        screenRecordBarView?.let { bv ->
                            try { wm.removeViewImmediate(bv) } catch (_: Exception) {}
                        }
                        screenRecordBarView = null
                        screenRecordBarParams = null

                        if (screenW < 64 || screenH < 64 || metrics.densityDpi <= 0) {
                            Log.e(TAG, "Invalid screen metrics for ScreenRecorderService (${screenW}x${screenH}@${metrics.densityDpi})")
                            dismissScreenRecordOverlay(stopService = false, saveRecording = false)
                            return@postDelayed
                        }

                        isScreenRecordActive = true
                        recomputeInteractiveWindowsState()

                        val serviceIntent = Intent(this, ScreenRecorderService::class.java).apply {
                            action = ScreenRecorderService.ACTION_START
                            putExtra(ScreenRecorderService.EXTRA_RESULT_CODE, resultCode)
                            putExtra(ScreenRecorderService.EXTRA_RESULT_DATA, resultData)
                            putExtra(ScreenRecorderService.EXTRA_CROP_LEFT, selectedRect.left)
                            putExtra(ScreenRecorderService.EXTRA_CROP_TOP, selectedRect.top)
                            putExtra(ScreenRecorderService.EXTRA_CROP_RIGHT, selectedRect.right)
                            putExtra(ScreenRecorderService.EXTRA_CROP_BOTTOM, selectedRect.bottom)
                            putExtra(ScreenRecorderService.EXTRA_SCREEN_WIDTH, screenW)
                            putExtra(ScreenRecorderService.EXTRA_SCREEN_HEIGHT, screenH)
                            putExtra(ScreenRecorderService.EXTRA_DENSITY_DPI, metrics.densityDpi)
                        }
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                startForegroundService(serviceIntent)
                            } else {
                                startService(serviceIntent)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to start ScreenRecorderService", e)
                            dismissScreenRecordOverlay(stopService = false, saveRecording = false)
                        }
                    }, startDelayMs)
                } else {
                    // User cancelled permission dialog -> restore selection UI cleanly including Full/Box button
                    isMediaProjectionPending = false
                    recomputeInteractiveWindowsState()
                    screenRecordRegionParams?.let { rp ->
                        rp.flags = rp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        try { wm.updateViewLayout(regionView, rp) } catch (_: Exception) {}
                    }
                    screenRecordBarParams?.let { bp ->
                        bp.flags = bp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        try { wm.updateViewLayout(barView, bp) } catch (_: Exception) {}
                    }
                    regionView.visibility = View.VISIBLE
                    barView.visibility = View.VISIBLE
                    btnFull?.visibility = View.VISIBLE
                    btnStart.isEnabled = true
                }
            }
        }

        try {
            // Pre-arm interactive-window retrieval & 0ms notifications BEFORE SystemUI dialog launches
            startAutoConfirmMediaProjectionWatcher()
            val permIntent = Intent(this, ScreenRecordPermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(ScreenRecordPermissionActivity.EXTRA_IS_LANDSCAPE, screenW > screenH)
            }
            val noAnimOpts = android.app.ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
            startActivity(permIntent, noAnimOpts)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch ScreenRecordPermissionActivity", e)
            isMediaProjectionPending = false
            recomputeInteractiveWindowsState()
            dismissScreenRecordOverlay(stopService = false, saveRecording = false)
        }
    }

    private fun dismissScreenRecordOverlay(stopService: Boolean, saveRecording: Boolean) {
        screenRecordSessionToken++
        val wasActive = isScreenRecordActive
        isScreenRecordActive = false
        if (wasActive) {
            recomputeInteractiveWindowsState()
        }
        ScreenRecordPermissionActivity.onPermissionResult = null
        unregisterScreenRecordFinishedReceiver()

        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
        screenRecordRegionView?.let { v ->
            try { v.visibility = View.GONE } catch (_: Exception) {}
            try { wm?.removeViewImmediate(v) } catch (_: Exception) {}
        }
        screenRecordRegionView = null
        screenRecordRegionParams = null

        screenRecordBarView?.let { v ->
            try { v.visibility = View.GONE } catch (_: Exception) {}
            try { wm?.removeViewImmediate(v) } catch (_: Exception) {}
        }
        screenRecordBarView = null
        screenRecordBarParams = null

        if (stopService && (wasActive || isScreenRecorderServiceRunning())) {
            try {
                val stopIntent = Intent(this, ScreenRecorderService::class.java).apply {
                    action = if (saveRecording) ScreenRecorderService.ACTION_STOP else ScreenRecorderService.ACTION_CANCEL
                }
                startService(stopIntent)
            } catch (_: Exception) {}
        }
    }

    /** Drag the Stop | X bar anywhere on screen. A short tap (< touchSlop) still performs the click. */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachScreenRecordBarDrag(target: View, barView: View, wm: WindowManager) {
        val density = resources.displayMetrics.density
        val slop = 4f * density // Highly responsive 4dp threshold for instant 120Hz drag tracking
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var maxDragX = 0
        var maxDragY = 0
        var dragging = false

        target.setOnTouchListener { v, event ->
            val bp = screenRecordBarParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    val loc = IntArray(2)
                    barView.getLocationOnScreen(loc)
                    startX = loc[0]
                    startY = loc[1]

                    // Cache display bounds ONCE on down: zero Binder IPC during ACTION_MOVE!
                    val (sw, sh) = currentScreenSize(wm)
                    maxDragX = (sw - barView.width).coerceAtLeast(0)
                    maxDragY = (sh - barView.height).coerceAtLeast(0)

                    if (v !== barView) v.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        userMovedBarManually = true
                        v.isPressed = false
                        bp.gravity = Gravity.TOP or Gravity.START
                    }
                    if (dragging) {
                        val newX = (startX + dx).toInt().coerceIn(0, maxDragX)
                        val newY = (startY + dy).toInt().coerceIn(0, maxDragY)
                        if (bp.x != newX || bp.y != newY) {
                            bp.x = newX
                            bp.y = newY
                            try { wm.updateViewLayout(barView, bp) } catch (_: Exception) {}
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (!dragging && v !== barView && v.isEnabled) {
                        v.performClick()
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun getBottomNavBarInsetPx(wm: WindowManager): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()).bottom
            } else {
                val resId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
                if (resId > 0) resources.getDimensionPixelSize(resId) else (24 * resources.displayMetrics.density).toInt()
            }
        } catch (_: Exception) {
            (24 * resources.displayMetrics.density).toInt()
        }
    }

    private fun currentScreenSize(wm: WindowManager): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            Pair(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        }
    }

    /** Keep the Stop | X bar on-screen after rotating (e.g. YouTube landscape). */
    private fun repositionScreenRecordBarOnOrientationChange() {
        val barView = screenRecordBarView ?: return
        val bp = screenRecordBarParams ?: return
        val wm = windowManager ?: return
        handler.postDelayed({
            if (screenRecordBarView !== barView) return@postDelayed
            if ((bp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.START &&
                (bp.gravity and Gravity.VERTICAL_GRAVITY_MASK) == Gravity.TOP
            ) {
                val (sw, sh) = currentScreenSize(wm)
                bp.x = bp.x.coerceIn(0, (sw - barView.width).coerceAtLeast(0))
                bp.y = bp.y.coerceIn(0, (sh - barView.height).coerceAtLeast(0))
                try { wm.updateViewLayout(barView, bp) } catch (_: Exception) {}
            }
        }, 250L)
    }
}
