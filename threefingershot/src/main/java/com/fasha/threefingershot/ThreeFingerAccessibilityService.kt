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
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

class ThreeFingerAccessibilityService : AccessibilityService() {

    companion object {
        @SuppressLint("StaticFieldLeak")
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
        { r -> Thread(r, "FashaFastShot").apply { priority = Thread.NORM_PRIORITY + 2 } }
    ).apply { allowCoreThreadTimeOut(true) }
    private val clipboardExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 15L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r ->
            Thread(r, "FashaFastClip").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 2
            }
        }
    ).apply { allowCoreThreadTimeOut(true) }
    private val pilferExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r ->
            Thread(r, "FashaPilfer").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        }
    ).apply { allowCoreThreadTimeOut(true) }
    private val feedbackExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r ->
            Thread(r, "FashaFeedback").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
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
        { r -> Thread(r, "FashaImgSave").apply { priority = Thread.NORM_PRIORITY - 1 } },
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
    @Volatile private var lastTakeScreenshotCompletedElapsedMs = 0L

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

    private fun executeClipboardTask(task: () -> Unit): Boolean {
        return try {
            if (!clipboardExecutor.isShutdown) {
                clipboardExecutor.execute(task)
                true
            } else {
                false
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "clipboardExecutor rejected task: ${e.message}")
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
    private var activeWarmupCleanup: Runnable? = null
    private val pendingRemovingOverlays = mutableSetOf<View>()
    private var activePreviewVelocityTracker: android.view.VelocityTracker? = null
    private var currentSavedUri: Uri? = null
    private var isPendingOpenWith = false
    private var currentScreenshotToken = 0L
    @Volatile private var isSaveInFlight = false
    private var inFlightSaveToken = 0L
    private val pendingSaveCallbacks = mutableMapOf<Long, MutableList<(Uri?) -> Unit>>()

    // ── Long / Scroll Screenshot State ──
    @Volatile private var isScrollCapturing = false
    @Volatile private var isConveyorGestureInFlight = false
    @Volatile private var finishingScrollSessionToken = -1L
    @Volatile private var hasCleanFinalScrollFrame = false
    @Volatile private var scrollBarSafeTopY = Int.MAX_VALUE
    private var captureBottomBarView: View? = null
    private val scrollBitmaps = mutableListOf<Bitmap>()
    private val scrollFrameDeltas = mutableListOf<Int>()
    @Volatile private var conveyorFailureCount = 0
    @Volatile private var scrollSessionToken = 0L
    @Volatile private var pendingScrollFinishToastResId = 0

    // ── Secret Camera state (in-process with SecretCameraService) ──
    @Volatile private var isSecretCameraRecording = false
    private var serviceControlReceiverRegistered = false
    private var screenStateReceiverRegistered = false
    private val serviceControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                when (intent?.action) {
                    SecretCameraService.ACTION_CAMERA_STATE_CHANGED -> {
                        val active = intent.getBooleanExtra(SecretCameraService.EXTRA_IS_RECORDING, false)
                        onSecretCameraStateSync(active)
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
                    ThreeFingerPreferences.ACTION_SETTINGS_CHANGED -> {
                        ThreeFingerPreferences.reloadFromDisk(this@ThreeFingerAccessibilityService)
                        prewarmedPreviewView = null
                        recomputeInteractiveWindowsState()
                        val pm = getSystemService(POWER_SERVICE) as? PowerManager
                        if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) {
                            disableScreenOffVolumeCapture()
                            releaseScreenOffWakeLock()
                        } else if (pm?.isInteractive == false && ThreeFingerPreferences.secretCameraEnabled) {
                            enableScreenOffVolumeCapture()
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "serviceControlReceiver.onReceive failed", t)
            }
        }
    }

    fun onSecretCameraStateSync(active: Boolean) {
        val wasRecording = isSecretCameraRecording
        isSecretCameraRecording = active
        if (!active && wasRecording && !isInstaPayPaused) {
            handler.postDelayed({
                if (isInstaPayPaused) return@postDelayed
                ThreeFingerPreferences.ensureLoaded(this)
                if (!ThreeFingerPreferences.secretCameraEnabled) return@postDelayed
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                if (pm?.isInteractive == false) {
                    enableScreenOffVolumeCapture(forceRefreshSession = true)
                }
            }, 450L)
        }
    }

    private fun isSecretCameraCurrentlyRecording(): Boolean {
        // SecretCameraService runs in the same process (:main), so its volatile state is authoritative with zero Binder IPC!
        val active = SecretCameraService.isSessionOrRecordingActive()
        isSecretCameraRecording = active
        return active
    }

    private fun registerServiceControlReceiver() {
        if (serviceControlReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(SecretCameraService.ACTION_CAMERA_STATE_CHANGED)
            addAction(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT)
            addAction(com.fasha.threefingershot.screenlens.SmartLensActivity.ACTION_SCROLL_STEP)
            addAction(ThreeFingerPreferences.ACTION_SETTINGS_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(
                this,
                serviceControlReceiver,
                filter,
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                handler,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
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
    // Fast consecutive presses with Doze-wake tolerant 1000ms interval and 2600ms total window
    private val VOL_UP_MAX_INTERVAL_MS = 1000L
    private val VOL_UP_TOTAL_WINDOW_MS = 2600L
    private val SCREEN_OFF_HEALTH_RETRY_MS = 2_500L
    private val SCREEN_OFF_HEALTH_PERIODIC_MS = 5L * 60L * 1000L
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
    private var screenOffTailRetryCount = 0
    private val rearmScreenOffRunnable = Runnable {
        try {
            if (isInstaPayPaused) return@Runnable
            ThreeFingerPreferences.ensureLoaded(this)
            if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) return@Runnable
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
            if (pm?.isInteractive == false && am != null && (!isExternalMusicPlaying(am) || isSecretCameraCurrentlyRecording())) {
                startScreenOffAudioKeepAlive()
                startMediaSessionVolumeControl(forceRefresh = true)
                scheduleScreenOffHealthCheck(SCREEN_OFF_HEALTH_PERIODIC_MS)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "rearmScreenOffRunnable failed", t)
        }
    }

    // Zero-Doze-wakeup health check (Handler uptimeMillis pauses during deep sleep):
    // 1. Recovers after short audio/call tails active at ACTION_SCREEN_OFF (even if AudioPlaybackCallback didn't fire).
    // 2. Self-heals if AudioFlinger/OEM power manager stopped silentScreenOffTrack or dropped MediaSession priority.
    private val screenOffHealthCheckRunnable = Runnable {
        try {
            if (isInstaPayPaused) return@Runnable
            ThreeFingerPreferences.ensureLoaded(this)
            if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) return@Runnable
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            if (pm?.isInteractive != false) return@Runnable
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
            val externalPlaying = am != null && isExternalMusicPlaying(am)
            val isRec = isSecretCameraCurrentlyRecording()
            if (externalPlaying && !isRec) {
                // Audio/call tail still active; re-check briefly up to 6 times (~15s), then back off to periodic check
                val nextDelay = if (screenOffTailRetryCount < 6) {
                    screenOffTailRetryCount++
                    SCREEN_OFF_HEALTH_RETRY_MS
                } else {
                    SCREEN_OFF_HEALTH_PERIODIC_MS
                }
                scheduleScreenOffHealthCheck(nextDelay)
                return@Runnable
            }
            screenOffTailRetryCount = 0
            val trackAlive = isSilentAudioKeepAlivePlaying()
            val sessionAlive = isMediaSessionActive()
            if (!trackAlive || !sessionAlive) {
                Log.w(TAG, "Screen-off health check healing listener (trackAlive=$trackAlive, sessionAlive=$sessionAlive)")
                startScreenOffAudioKeepAlive()
                startMediaSessionVolumeControl(forceRefresh = true)
            } else {
                // Periodically refresh PlaybackState timestamp so MediaSessionService keeps priority across long idle stretches
                startMediaSessionVolumeControl(forceRefresh = false)
            }
            scheduleScreenOffHealthCheck(SCREEN_OFF_HEALTH_PERIODIC_MS)
        } catch (t: Throwable) {
            Log.e(TAG, "screenOffHealthCheckRunnable failed", t)
        }
    }

    private fun scheduleScreenOffHealthCheck(delayMs: Long) {
        handler.removeCallbacks(screenOffHealthCheckRunnable)
        handler.postDelayed(screenOffHealthCheckRunnable, delayMs)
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
            track.state == AudioTrack.STATE_INITIALIZED &&
                track.playState == AudioTrack.PLAYSTATE_PLAYING
        } catch (_: Exception) {
            false
        }
    }

    private fun isMediaSessionActive(): Boolean {
        val session = mediaSession ?: return false
        return try {
            session.isActive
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

    private var screenOffSavedMusicVol = -1
    // Zero-gain power-saving static AudioTrack keeps hardware volume routing alive during deep Doze while screen is off!
    private val useSilentAudioKeepAlive = true

    private fun startScreenOffAudioKeepAlive() {
        if (!useSilentAudioKeepAlive || (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording())) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == true) return
        if (isSilentAudioKeepAlivePlaying()) return
        if (silentScreenOffTrack != null) {
            // AudioFlinger / OEM power manager stopped or evicted the previous track — tear it down cleanly before rebuilding
            Log.w(TAG, "Dead/stopped screen-off AudioTrack detected -> rebuilding")
            stopScreenOffAudioKeepAlive(restoreVolume = false)
        }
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
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting screen-off AudioTrack keep-alive", t)
            stopScreenOffAudioKeepAlive(restoreVolume = false)
        }
    }

    private fun stopScreenOffAudioKeepAlive(restoreVolume: Boolean = true) {
        val track = silentScreenOffTrack
        silentScreenOffTrack = null
        if (track != null) {
            try { track.pause() } catch (_: Exception) {}
            try { track.stop() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
            Log.w(TAG, "Screen-off silent AudioTrack stopped")
        }
        if (restoreVolume) {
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
    }

    private fun registerScreenOffPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioPlaybackCallback != null) return
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager) ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                try {
                    val list = configs ?: emptyList()
                    val samples = samplePlaybackConfigs(list)
                    val silentActive = isSilentAudioKeepAlivePlaying()
                    val externalPlaying = ScreenOffAudioPolicy.hasExternalMediaSample(
                        activeSamples = samples,
                        expectedOwnCount = if (silentActive) 1 else 0
                    )
                    val isRec = isSecretCameraCurrentlyRecording()
                    if ((silentActive || mediaSession != null) && externalPlaying && !isRec) {
                        Log.w(TAG, "External media playback started while screen off -> yielding audio & MediaSession")
                        handler.removeCallbacks(rearmScreenOffRunnable)
                        stopMediaSessionVolumeControl()
                        stopScreenOffAudioKeepAlive()
                        volUpTripleCount = 0
                        firstVolUpTapTime = 0L
                        secretTapSequenceStartTime = 0L
                    } else {
                        val pm = getSystemService(POWER_SERVICE) as? PowerManager
                        val screenInteractive = pm?.isInteractive != false
                        if (ScreenOffAudioPolicy.shouldRearmScreenOffCapture(
                                screenInteractive = screenInteractive,
                                externalMediaPlaying = externalPlaying,
                                isRecording = isRec,
                                isInstaPayPaused = isInstaPayPaused,
                                silentTrackPlaying = silentActive,
                                mediaSessionActive = isMediaSessionActive()
                            )
                        ) {
                            handler.removeCallbacks(rearmScreenOffRunnable)
                            handler.postDelayed(rearmScreenOffRunnable, 250L)
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "onPlaybackConfigChanged failed", t)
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

    private fun enableScreenOffVolumeCapture(forceRefreshSession: Boolean = false) {
        if (isInstaPayPaused) return
        ThreeFingerPreferences.ensureLoaded(this)
        if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == true) return
        screenOffTailRetryCount = 0
        acquireScreenOffWakeLock(1_500L)
        try {
            registerVolumeObserver()
            registerScreenOffPlaybackCallback()
            startScreenOffAudioKeepAlive()
            startMediaSessionVolumeControl(forceRefresh = forceRefreshSession)
            val armed = isSilentAudioKeepAlivePlaying() && isMediaSessionActive()
            scheduleScreenOffHealthCheck(
                if (armed) SCREEN_OFF_HEALTH_PERIODIC_MS else SCREEN_OFF_HEALTH_RETRY_MS
            )
        } finally {
            handler.postDelayed({
                if (volUpTripleCount == 0) {
                    releaseScreenOffWakeLock()
                }
            }, 400L)
        }
    }

    private fun disableScreenOffVolumeCapture() {
        handler.removeCallbacks(rearmScreenOffRunnable)
        handler.removeCallbacks(screenOffHealthCheckRunnable)
        screenOffTailRetryCount = 0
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
            try {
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
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                if (pm?.isInteractive == false) {
                    scheduleScreenOffHealthCheck(650L)
                }
                Log.w(TAG, "External audio device connected -> Reset tap sequence & updated baseline volume")
            } catch (t: Throwable) {
                Log.e(TAG, "onAudioDevicesAdded failed", t)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) {
            try {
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
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                if (pm?.isInteractive == false) {
                    scheduleScreenOffHealthCheck(650L)
                }
                Log.w(TAG, "External audio device disconnected -> Reset tap sequence & updated baseline volume")
            } catch (t: Throwable) {
                Log.e(TAG, "onAudioDevicesRemoved failed", t)
            }
        }
    }

    // ── MediaSession + VolumeProvider: ONLY active when screen is OFF ──
    // Deactivated immediately when screen is ON so it NEVER conflicts with smartwatches (Mi Fitness),
    // Bluetooth headsets, or Android system media controls.
    @Volatile private var mediaSession: android.media.session.MediaSession? = null
    private var lastObservedVolume = -1
    @Volatile private var lastMaxVolBroadcastUptime = 0L
    private var volumeChangedReceiver: BroadcastReceiver? = null

    private fun registerVolumeObserver() {
        if (volumeChangedReceiver != null) return

        volumeChangedReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context?, intent: Intent?) {
                try {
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
                        if (am != null && isExternalMusicPlaying(am) && !isSecretCameraCurrentlyRecording()) {
                            lastObservedVolume = newVol
                            return
                        }
                        val delta = newVol - prevVol
                        val maxVol = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: -1
                        if (delta >= 1) {
                            lastObservedVolume = newVol
                            // Keep headroom below maxVol so subsequent screen-off Vol-Up presses never hit ceiling
                            if (am != null && maxVol > 4 && newVol >= maxVol - 1 && !isExternalMusicPlaying(am)) {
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
                            if (am != null && maxVol > 4 && !isExternalMusicPlaying(am)) {
                                lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                                try { am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol - 4).coerceAtLeast(1), 0) } catch (_: Exception) {}
                            }
                            handler.postAtFrontOfQueue {
                                handleSecretVolumeUpSteps(1, fromScreenOffStream = true)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "volumeChangedReceiver.onReceive failed", t)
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

    // Ã¢â€ â‚¬Ã¢â€ â‚¬ External Screenshot Observer (detects native Infinix 3-finger swipe) Ã¢â€ â‚¬Ã¢â€ â‚¬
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
            try {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF, Intent.ACTION_DREAMING_STARTED -> {
                        lastScreenOffTime = SystemClock.elapsedRealtime()
                        resetVolumeKeyTracking()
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
                        Log.w(TAG, "Screen OFF - enabling passive lockscreen volume listener")
                        enableScreenOffVolumeCapture(forceRefreshSession = true)
                        try {
                            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
                            if (am != null) {
                                lastObservedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                            }
                        } catch (_: Exception) {}
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_DREAMING_STOPPED -> {
                        lastScreenOnTime = SystemClock.elapsedRealtime()
                        if (!isInstaPayPaused && !isTranMonitorAlive()) {
                            registerTranThreeFingerMonitor()
                        }
                        val pmImmediate = getSystemService(POWER_SERVICE) as? PowerManager
                        Log.w(TAG, "Screen ON / Dream stopped (action=${intent.action}, interactive=${pmImmediate?.isInteractive}, tapCount=$volUpTripleCount, isRecording=${isSecretCameraCurrentlyRecording()})")
                        if (pmImmediate?.isInteractive != false) {
                            disableScreenOffVolumeCapture()
                        }
                        handler.postDelayed({
                            val pm = getSystemService(POWER_SERVICE) as? PowerManager
                            val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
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
                            }
                        }, 350L)
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        Log.w(TAG, "Device UNLOCKED (USER_PRESENT)")
                        tranRegisterFailureCount = 0
                        lastTranRegisterAttemptElapsed = 0L
                        if (!isInstaPayPaused) {
                            if (isTranssionDevice()) {
                                unregisterTranThreeFingerMonitor()
                            }
                            registerTranThreeFingerMonitor()
                        }
                        if (!isInstaPayPaused && (!hasWarmedWindowSurface || !hasWarmedScreenshotCapture)) {
                            prewarmScreenshotPipeline()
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
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "screenStateReceiver.onReceive failed", t)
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
     * Dynamically toggles FLAG_RETRIEVE_INTERACTIVE_WINDOWS ONLY for brief active confirmation
     * windows (MediaProjection or Call Record dialog) and immediately restores lean idle mode
     * (TYPE_WINDOW_STATE_CHANGED only, ZERO TYPE_WINDOW_CONTENT_CHANGED flooding, ZERO
     * FLAG_INCLUDE_NOT_IMPORTANT_VIEWS overhead) so phone touch & swipe latency stays 100% native.
     */
    private var accessibilityButtonCallback: android.accessibilityservice.AccessibilityButtonController.AccessibilityButtonCallback? = null

    private fun registerAccessibilityButtonCallback() {
        if (accessibilityButtonCallback != null) return
        try {
            val controller = accessibilityButtonController
            val cb = object : android.accessibilityservice.AccessibilityButtonController.AccessibilityButtonCallback() {
                override fun onClicked(controller: android.accessibilityservice.AccessibilityButtonController) {
                    if (isInstaPayPaused) return
                    val now = SystemClock.uptimeMillis()
                    if (now - lastShotTime <= COOLDOWN_MS) return
                    lastShotTime = now
                    doScreenshot("Accessibility Button")
                }
            }
            controller.registerAccessibilityButtonCallback(cb, handler)
            accessibilityButtonCallback = cb
        } catch (_: Throwable) {}
    }

    private fun unregisterAccessibilityButtonCallback() {
        val cb = accessibilityButtonCallback ?: return
        accessibilityButtonCallback = null
        try {
            accessibilityButtonController.unregisterAccessibilityButtonCallback(cb)
        } catch (_: Throwable) {}
    }

    private fun needsKeyEventFiltering(): Boolean {
        ThreeFingerPreferences.ensureLoaded(this)
        return ThreeFingerPreferences.volumeShortcutEnabled ||
            ThreeFingerPreferences.secretCameraEnabled ||
            isSecretCameraCurrentlyRecording() ||
            isScreenRecordActive ||
            isCallRecordingActive
    }

    private fun setInteractiveWindowsRetrievalEnabled(enabled: Boolean, autoDisableAfterMs: Long = 0L) {
        handler.removeCallbacks(disableInteractiveWindowsRunnable)
        try {
            val info = serviceInfo ?: return
            val keyFlag = if (needsKeyEventFiltering()) AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS else 0
            val baseFlags = keyFlag or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON
            val desiredFlags = if (enabled) {
                baseFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            } else {
                baseFlags
            }
            val desiredEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            val desiredTimeout = if (enabled) 0L else 60L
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

        // Write live connection marker IMMEDIATELY so :watchdog never misinterprets heavy cold-start
        // monitor/FGS setup (~1.5-2s) as a stalled bind and interrupts it with an OFF->ON reset!
        AccessibilityHelper.setServiceConnectedMarker(this, true)

        // Clear any leftover InstaPay watchdog & manual-resume notification once service is genuinely bound
        try {
            AccessibilityHelper.setWatchdogActive(this, false)
            InstaPayWatchdogService.cancelHeartbeatAlarm(this)
            stopService(Intent(this, InstaPayWatchdogService::class.java))
            (getSystemService(NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(InstaPayWatchdogService.NOTIF_RESUME_PROMPT_ID)
        } catch (_: Throwable) {}

        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        cachedMinSwipePx = 10f * resources.displayMetrics.density
        // 4.5dp sits safely below Android's 8dp touchSlop (still stops foreground scroll on real 3-finger swipes)
        // while avoiding accidental touch cancellations during fast multitouch typing or gaming!
        cachedEarlyPilferPx = 4.5f * resources.displayMetrics.density
        tranRegisterFailureCount = 0
        lastTranRegisterAttemptElapsed = 0L

        // Clean standalone accessibility setup - ZERO permanent FLAG_RETRIEVE_INTERACTIVE_WINDOWS, TYPE_VIEW_CLICKED, or content-change overhead!
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 60L
        val keyFlag = if (needsKeyEventFiltering()) AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS else 0
        info.flags = keyFlag or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.motionEventSources = 0
        }
        serviceInfo = info
        registerAccessibilityButtonCallback()
        registerTranThreeFingerMonitor()
        registerCallStateCallback()
        registerCameraAvailabilityCallback()
        Log.w(TAG, "Standalone service connected: universal triggers active, ZERO window-tree overhead")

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
                    addAction(Intent.ACTION_DREAMING_STOPPED)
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

        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false) {
            enableScreenOffVolumeCapture()
        } else {
            releaseScreenOffWakeLock()
            disableScreenOffVolumeCapture()
        }

        startAccessibilityKeepAliveForeground()
        AccessibilityHelper.setServiceConnectedMarker(this, true)
        prewarmScreenshotPipeline()
        Log.w(TAG, "onServiceConnected complete — Bank-Safe, Low Overhead & Screen-Off Ready.")
    }

    /**
     * Called when MainActivity resumes while this service is bound: ensures the KeepAlive FGS is
     * active (now that :main is TOP foreground) and refreshes the Transsion 3-finger monitor in case
     * XOS silently evicted it without killing system_server.
     */
    fun ensureLiveAfterAppForeground() {
        if (isInstaPayPaused) return
        AccessibilityHelper.setServiceConnectedMarker(this, true)
        handler.post {
            if (isInstaPayPaused) return@post
            startAccessibilityKeepAliveForeground()
            tranRegisterFailureCount = 0
            lastTranRegisterAttemptElapsed = 0L
            if (isTranssionDevice()) {
                unregisterTranThreeFingerMonitor()
                registerTranThreeFingerMonitor()
            }
        }
    }

    private var callStateListenerRegistered = false
    private val registeredTelephonyCallbacks = mutableListOf<Pair<TelephonyManager, Any>>()
    private val simCallStates = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var isAnySimOffhook = false
    @Volatile private var isDialerInCallFlag = false
    private var dialerStateObserver: ContentObserver? = null

    private fun syncInCallInteractiveWindowsState() {
        // Never hold FLAG_RETRIEVE_INTERACTIVE_WINDOWS or TYPE_WINDOW_CONTENT_CHANGED open for the
        // duration of a phone call; keep idle serviceInfo lean and turn retrieval off once idle.
        val inCallNow = isDialerInCallFlag || isAnySimOffhook || isCallRecordingActive
        if (!inCallNow && !isMediaProjectionPending && userRequestedRecordTime == 0L) {
            setInteractiveWindowsRetrievalEnabled(false)
        }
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
        if (isScrollCapturing && isScrollActive) {
            // Orientation changed mid-scroll -> finish cleanly before swapped frame dimensions mismatch
            val session = scrollSessionToken
            isScrollActive = false
            isScrollCapturing = false
            finishScrollCapture(session)
        }
        if (activeCaptureEffectView != null) {
            dismissActiveCaptureEffect()
        }
        if (floatingPreviewView != null) {
            dismissFloatingPreview(animated = false, saveIfPending = true)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopAccessibilityKeepAliveForeground()
        unregisterAccessibilityButtonCallback()
        unregisterCallStateCallback()
        unregisterDialerStateObserver()
        unregisterCameraAvailabilityCallback()
        unregisterTranThreeFingerMonitor()
        unregisterScreenshotObserver()
        unregisterServiceControlReceiver()
        ScreenRecordPermissionActivity.onPermissionResult = null
        userRequestedRecordTime = 0L
        isMediaProjectionPending = false
        try { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
        dismissScreenRecordOverlay(stopService = isScreenRecordActive, saveRecording = false)
        resetVolumeKeyTracking()
        cleanupAllOverlays()
        prewarmedPreviewView = null
        pendingPreviewShot?.recycleSoftwareIfUnused()
        pendingPreviewShot = null
        pendingSaveCallbacks.clear()
        try { smartLensController?.destroy() } catch (_: Exception) {}
        smartLensController = null
        releasePrewarmGraphicsResources()
        releaseScreenOffWakeLock()
        disableScreenOffVolumeCapture()
        if (screenStateReceiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
            screenStateReceiverRegistered = false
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
        val wasInstaPayPaused = isInstaPayPaused
        val appCtx = applicationContext
        AccessibilityHelper.setServiceConnectedMarker(appCtx, false)
        instance = null
        if (!wasInstaPayPaused &&
            !AccessibilityHelper.isWatchdogActive(appCtx) &&
            !AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
            AccessibilityHelper.hasSecureSettingsPermission(appCtx) &&
            AccessibilityHelper.isServiceInSecureSettings(appCtx)
        ) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastUnexpectedUnbindHealElapsedMs >= 30_000L) {
                lastUnexpectedUnbindHealElapsedMs = nowElapsed
                Log.w(TAG, "Unexpected OS unbind while still enabled in Settings.Secure -> scheduling self-heal")
                AccessibilityHelper.scheduleSelfHealReset(appCtx, delayMs = 800L)
            }
        }
        return super.onUnbind(intent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            try { smartLensController?.releaseIdleEngines() } catch (_: Throwable) {}
        }
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            if (floatingPreviewView == null) {
                prewarmedPreviewView = null
                pendingPreviewShot?.recycleSoftwareIfUnused()
                pendingPreviewShot = null
            }
        }
    }

    /**
     * Elevates the AccessibilityService process from background-downgraded oom_adj 500
     * to perceptible foreground priority (<= 200) on aggressive OEM ROMs
     * using a completely transparent, silent IMPORTANCE_NONE foreground channel.
     */
    private fun startAccessibilityKeepAliveForeground() {
        try {
            val channelId = "threefinger_keepalive_silent"
            val notifId = 9001
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                channelId,
                "Quick Capture Service",
                NotificationManager.IMPORTANCE_NONE
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm?.createNotificationChannel(channel)
            val notification = NotificationCompat.Builder(this, channelId)
                .setContentTitle("")
                .setContentText("")
                .setSmallIcon(R.drawable.ic_notif_transparent)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(notifId, notification)
            }
            Log.w(TAG, "Accessibility KeepAlive FGS active (oom_adj protection enabled)")
        } catch (t: Throwable) {
            Log.w(TAG, "KeepAlive FGS unavailable: ${t.message}")
        }
    }

    private fun stopAccessibilityKeepAliveForeground() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
    }

    /**
     * Serializes bitmap recycling onto the single-threaded [screenshotExecutor] so an in-flight
     * `findScrollAmount()` / `getPixels()` call NEVER hits a recycled native Skia bitmap.
     */
    private fun recycleScrollBitmapsSafely(bitmapsToRecycle: List<Bitmap>) {
        if (bitmapsToRecycle.isEmpty()) return
        val recycleAction = Runnable {
            for (bmp in bitmapsToRecycle) {
                if (!bmp.isRecycled) {
                    try { bmp.recycle() } catch (_: Exception) {}
                }
            }
            releaseScrollScratchBuffers()
        }
        try {
            if (!screenshotExecutor.isShutdown) {
                screenshotExecutor.execute(recycleAction)
                return
            }
        } catch (_: Exception) {}
        recycleAction.run()
    }

    private fun cleanupAllOverlays() {
        scrollSessionToken++
        try { activeWarmupCleanup?.run() } catch (_: Throwable) {}
        activeWarmupCleanup = null
        try { smartLensController?.dismiss() } catch (_: Throwable) {}
        try { dismissActiveCaptureEffect() } catch (_: Throwable) {}
        try { dismissFloatingPreview(animated = false, saveIfPending = false) } catch (_: Throwable) {}
        try { dismissCopiedPopup(animated = false) } catch (_: Throwable) {}
        if (pendingRemovingOverlays.isNotEmpty()) {
            val staleViews = ArrayList(pendingRemovingOverlays)
            pendingRemovingOverlays.clear()
            for (v in staleViews) {
                try { v.animate().cancel() } catch (_: Throwable) {}
                try { windowManager?.removeViewImmediate(v) } catch (_: Throwable) {}
            }
        }
        captureBottomBarView?.let { v ->
            try { windowManager?.removeViewImmediate(v) } catch (_: Throwable) {}
            captureBottomBarView = null
        }
        isScrollCapturing = false
        isScrollActive = false
        isConveyorGestureInFlight = false
        isFrameCaptureInFlight = false
        finishingScrollSessionToken = -1L
        hasCleanFinalScrollFrame = false
        pendingScrollFinishToastResId = 0
        val toRecycle: List<Bitmap>
        synchronized(scrollBitmapLock) {
            toRecycle = ArrayList(scrollBitmaps)
            scrollBitmaps.clear()
            scrollFrameDeltas.clear()
        }
        recycleScrollBitmapsSafely(toRecycle)
    }
    // â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•
    // KEY EVENTS: Volume Down 3x (zero volume change) & Combos & Continuous Hold
    // â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•â•
    // Buffering volume chord detector: suppresses OS volume UI when pressing Vol-Up + Vol-Down
    // together while preserving single-key tap & continuous hold volume steps cleanly.
    private val volumeChordDetector by lazy(LazyThreadSafetyMode.NONE) {
        VolumeChordDetector(
            comboWaitMs = 155L,
            holdRepeatIntervalMs = 85L,
            scheduleTask = { delayMs, task -> handler.postDelayed(task, delayMs) },
            cancelTask = { task -> handler.removeCallbacks(task) },
            onSingleVolumeStep = { keyCode -> performSingleVolumeStep(keyCode) },
            onComboTriggered = { _ -> handleVolumeComboAction() }
        )
    }

    private fun performSingleVolumeStep(keyCode: Int) {
        try {
            if (mediaSession != null) {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                if (pm?.isInteractive != false) {
                    disableScreenOffVolumeCapture()
                }
            }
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

    @Volatile private var lastTopPackageChangeElapsed = 0L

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
        return try {
            if (isInstaPayPaused) return false
            val keyCode = event.keyCode
            val action = event.action

            if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
                return false
            }

            // 1. While capturing continuous scroll screenshot, ignore Volume Down to avoid UI glitch
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && isScrollCapturing) {
                return true
            }

            val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
            val isInteractive = pm?.isInteractive == true
            if (isInteractive && mediaSession != null) {
                disableScreenOffVolumeCapture()
            }

            // 2. Secret Camera: ONLY run Keyguard / activePlaybackConfigurations Binder IPCs when Secret Camera is actually enabled or recording!
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                val secretAllowed = ThreeFingerPreferences.secretCameraEnabled
                val secretActive = isSecretCameraCurrentlyRecording()
                if (secretAllowed || secretActive) {
                    val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
                    val isLocked = km?.isKeyguardLocked == true || !isInteractive
                    val cameraHardwareInUseByOtherApp = activeInUseCameraIds.any { it !in torchOnCameraIds } && !secretActive
                    val blockSecretForCameraApp = SecretCameraTriggerPolicy.shouldBlockSecretTriggerForCameraApp(
                        isLocked = isLocked,
                        isInteractive = isInteractive,
                        isCameraTopPackage = isCameraAppPackage(currentTopPackage),
                        lastTopPackageChangeElapsed = lastTopPackageChangeElapsed,
                        lastScreenOnElapsed = lastScreenOnTime,
                        otherCameraHardwareInUse = cameraHardwareInUseByOtherApp
                    )
                    val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
                    val isMusic = am != null && isExternalMusicPlaying(am)
                    if ((secretAllowed && isLocked && !isMusic && !blockSecretForCameraApp) || secretActive) {
                        if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            handleSecretVolumeUpPress(knownScreenOffOrLocked = isLocked, knownExternalMusic = isMusic)
                        }
                        // Swallow Vol-Up on dark screen, while active, or from Tap #2 onward on lockscreen
                        if (secretActive || !isInteractive || volUpTripleCount >= 2 || (nowElapsedRecentlyTriggeredSecret())) {
                            return true
                        }
                    }
                }
            }

            if (!ThreeFingerPreferences.volumeShortcutEnabled && !isScreenRecordActive && !isCallRecordingActive) {
                return false
            }

            // 3. Pass Volume Up / Down straight through natively when a Camera app or in-app camera viewfinder
            //    is active, during incoming call ringtone or alarm clock screen, or when screen is off!
            val passThroughForCamera = isInteractive && shouldPassThroughVolumeForCamera()
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
            val passThroughForAlarm = isInteractive && isAlarmClockPackage(currentTopPackage) &&
                !isScreenRecordActive && !isCallRecordingActive
            val nowKeyMs = SystemClock.uptimeMillis()
            if (!volumeChordDetector.hasActiveOrPendingState(nowKeyMs) &&
                (!isInteractive || am?.mode == AudioManager.MODE_RINGTONE || passThroughForCamera || passThroughForAlarm)
            ) {
                return false
            }

            volumeChordDetector.onVolumeKeyEvent(
                keyCode = keyCode,
                action = action,
                repeatCount = event.repeatCount,
                nowMs = nowKeyMs
            )
        } catch (t: Throwable) {
            Log.e(TAG, "onKeyEvent failed", t)
            false
        }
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

    private fun handleSecretVolumeUpPress(
        knownScreenOffOrLocked: Boolean? = null,
        knownExternalMusic: Boolean? = null
    ) {
        handleSecretVolumeUpSteps(
            steps = 1,
            fromScreenOffStream = false,
            knownScreenOffOrLocked = knownScreenOffOrLocked,
            knownExternalMusic = knownExternalMusic
        )
    }

    private fun handleSecretVolumeUpSteps(
        steps: Int = 1,
        fromScreenOffStream: Boolean = false,
        knownScreenOffOrLocked: Boolean? = null,
        knownExternalMusic: Boolean? = null
    ) {
        val isRecordingNow = isSecretCameraCurrentlyRecording()
        val isScreenOffOrLocked = knownScreenOffOrLocked ?: run {
            val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
            val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
            !(pm?.isInteractive ?: true) || (km?.isKeyguardLocked == true)
        }

        // NEVER allow starting secret camera if phone is ON and UNLOCKED!
        if (!isScreenOffOrLocked && !isRecordingNow) {
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            handler.removeCallbacks(resetSecretTapRunnable)
            releaseScreenOffWakeLock()
            return
        }

        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
        val isMusic = knownExternalMusic ?: (am != null && isExternalMusicPlaying(am))

        // If media/music is active and secret camera is NOT currently recording,
        // NEVER count taps or open secret camera! Vol-Up functions purely as volume button.
        if (isMusic && !isRecordingNow) {
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            handler.removeCallbacks(resetSecretTapRunnable)
            releaseScreenOffWakeLock()
            Log.d(TAG, "Media/music is active -> Secret camera opening disabled. Vol-Up behaves normally.")
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        // Suppress same-press cross-stream echoes without dropping genuine ultra-fast 3x presses!
        if (!fromScreenOffStream) {
            if (nowElapsed - lastHandledSecretTapTime < 45L) return
            lastHardwareSecretKeyTime = nowElapsed
        } else {
            if (nowElapsed - lastHardwareSecretKeyTime < 95L || nowElapsed - lastHandledSecretTapTime < 45L) {
                return
            }
        }
        lastHandledSecretTapTime = nowElapsed

        handler.removeCallbacks(resetSecretTapRunnable)

        // Consecutive timing: each press within VOL_UP_MAX_INTERVAL_MS
        // and the entire 3-press sequence within VOL_UP_TOTAL_WINDOW_MS
        if (volUpTripleCount > 0 &&
            (nowElapsed - lastVolUpTapTime > VOL_UP_MAX_INTERVAL_MS ||
             nowElapsed - firstVolUpTapTime > VOL_UP_TOTAL_WINDOW_MS)) {
            Log.d(TAG, "Vol-Up interval exceeded (${nowElapsed - lastVolUpTapTime}ms) -> restarting count")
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

        Log.w(TAG, "Vol-Up fast tap #$volUpTripleCount (steps=+$steps screenOff=$fromScreenOffStream isRecording=$isRecordingNow)")

        if (volUpTripleCount >= 3) {
            Log.w(TAG, "Vol-Up fast tap #3 reached — TOGGLING SECRET CAMERA!")
            volUpTripleCount = 0
            firstVolUpTapTime = 0L
            secretTapSequenceStartTime = 0L
            volumeChordDetector.cancelPendingWithoutClearingConsumed()
            if (!isRecordingNow) {
                // Keep CPU fully awake BEFORE startForegroundService() so screen-off handoff has 0 Doze stall!
                acquireScreenOffWakeLock(5000L)
            }
            toggleSecretCameraRecording(
                knownScreenOffOrLocked = isScreenOffOrLocked,
                knownExternalMusic = isMusic
            )
            // Restore saved screen-off volume silently if screen is still dark
            if (screenOffSavedMusicVol >= 0 && am != null && !isMusic) {
                try {
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val targetVol = if (maxVol > 4 && screenOffSavedMusicVol >= maxVol - 1) maxVol - 3 else screenOffSavedMusicVol
                    lastProgrammaticVolumeSetTime = SystemClock.elapsedRealtime()
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol.coerceAtLeast(1), 0)
                } catch (_: Throwable) {}
            }
            if (isRecordingNow) {
                releaseScreenOffWakeLock()
            }
        } else {
            acquireScreenOffWakeLock(3000L)
            if (volUpTripleCount == 2 && !isRecordingNow) {
                // Speculatively warm URGENT_DISPLAY threads, camera config, notification channel, orientation & storage
                // (~200ms BEFORE Tap #3 lands) with ZERO camera/mic activation!
                SecretCameraService.warmPipelineForImminentStart(applicationContext)
            }
            // Auto-reset if the next press doesn't arrive within interval
            handler.postDelayed(resetSecretTapRunnable, VOL_UP_MAX_INTERVAL_MS)
        }
    }

    // ── MediaSession + VolumeProvider: ONLY active when screen is completely OFF ──
    // Routes hardware Volume Up presses directly to handleSecretVolumeUpSteps while screen is dark.
    // Immediately stopped when screen turns ON so the volume slider is 100% native when screen is on.
    private fun startMediaSessionVolumeControl(forceRefresh: Boolean = false) {
        ThreeFingerPreferences.ensureLoaded(this)
        if (!ThreeFingerPreferences.secretCameraEnabled && !isSecretCameraCurrentlyRecording()) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive != false) return
        val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
        if (am != null && isExternalMusicPlaying(am) && !isSecretCameraCurrentlyRecording()) return
        if (forceRefresh && mediaSession != null) {
            stopMediaSessionVolumeControl()
        }
        mediaSession?.let { existing ->
            val refreshed = try {
                if (!existing.isActive) {
                    false
                } else {
                    val freshState = android.media.session.PlaybackState.Builder()
                        .setActions(0L)
                        .setState(
                            android.media.session.PlaybackState.STATE_PLAYING,
                            0L,
                            1.0f,
                            SystemClock.elapsedRealtime()
                        )
                        .build()
                    existing.setPlaybackState(freshState)
                    existing.isActive = true
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (refreshed) return
            stopMediaSessionVolumeControl()
        }
        try {
            val session = android.media.session.MediaSession(this, "FashaScreenOffSession").apply {
                setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS)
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
                    .setActions(0L)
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
                        val pmNow = getSystemService(POWER_SERVICE) as? PowerManager
                        if (pmNow?.isInteractive == true) {
                            Log.w(TAG, "Stale screen-off MediaSession intercepted volume while screen ON -> releasing immediately")
                            handler.postAtFrontOfQueue {
                                disableScreenOffVolumeCapture()
                                if (direction != 0) {
                                    try {
                                        val mgr = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)
                                        val step = if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                                        mgr?.adjustSuggestedStreamVolume(
                                            step,
                                            AudioManager.USE_DEFAULT_STREAM_TYPE,
                                            AudioManager.FLAG_SHOW_UI
                                        )
                                    } catch (_: Exception) {}
                                }
                            }
                            return
                        }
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
        val session = mediaSession
        mediaSession = null
        if (session == null) return
        try {
            val stoppedState = android.media.session.PlaybackState.Builder()
                .setActions(0L)
                .setState(
                    android.media.session.PlaybackState.STATE_STOPPED,
                    0L,
                    0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
            session.setPlaybackState(stoppedState)
        } catch (_: Exception) {}
        try {
            session.setPlaybackToLocal(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
        } catch (_: Exception) {}
        try {
            session.isActive = false
            session.release()
        } catch (_: Exception) {}
    }


    private fun toggleSecretCameraRecording(
        knownScreenOffOrLocked: Boolean? = null,
        knownExternalMusic: Boolean? = null
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCameraToggleTime < 350L) {
            Log.w(TAG, "Camera toggle cooldown active — ignoring duplicate signal")
            return
        }

        val isScreenOffOrLocked = knownScreenOffOrLocked ?: run {
            val pm = powerManager ?: (getSystemService(POWER_SERVICE) as? PowerManager)?.also { powerManager = it }
            val km = keyguardManager ?: (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.also { keyguardManager = it }
            !(pm?.isInteractive ?: true) || (km?.isKeyguardLocked == true)
        }

        val isMusic = knownExternalMusic ?: run {
            val am = audioManager ?: (getSystemService(AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it }
            am != null && isExternalMusicPlaying(am)
        }
        val willRecord = !isSecretCameraCurrentlyRecording()
        // Guard against accidental 4th/5th/6th extra taps cancelling startup while Camera2 HAL is still opening!
        if (!willRecord && (now - lastCameraStartRequestTime < 1300L) && !SecretCameraService.isMediaRecorderActivelyStarted()) {
            Log.w(TAG, "Ignoring extra Vol-Up taps during camera startup window (${now - lastCameraStartRequestTime}ms)")
            return
        }
        if (willRecord && !isScreenOffOrLocked) {
            Log.w(TAG, "Blocked starting secret recording: device is ON and UNLOCKED!")
            return
        }
        if (willRecord && isMusic) {
            Log.w(TAG, "Cannot start secret recording: Music/Media is currently active!")
            return
        }
        if (willRecord && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Cannot start secret recording: CAMERA permission not granted")
            return
        }
        if (willRecord && !SecretCameraService.hasCachedStorageForQuickStart()) {
            Log.w(TAG, "Cannot start secret recording: insufficient free storage (<50MB)")
            return
        }

        lastCameraToggleTime = now
        Log.w(TAG, "⚡ Toggling SecretCameraService! willRecord=$willRecord")
        var earlyPrepTicketId = 0L
        if (willRecord) {
            // Start MediaRecorder.prepare() + ImageReader AT T=0ms IN PARALLEL with service startup!
            earlyPrepTicketId = SecretCameraService.beginEarlyRecorderPrep(applicationContext)
        }
        val intent = Intent(this, SecretCameraService::class.java).apply {
            action = if (willRecord) SecretCameraService.ACTION_START else SecretCameraService.ACTION_STOP
            // For START, let SecretCameraService vibrate ONLY once MediaRecorder actually starts (honest haptic!)
            putExtra(SecretCameraService.EXTRA_ALREADY_VIBRATED, !willRecord)
            if (earlyPrepTicketId > 0L) {
                putExtra(SecretCameraService.EXTRA_EARLY_PREP_ID, earlyPrepTicketId)
            }
        }
        try {
            if (willRecord) {
                lastCameraStartRequestTime = now
                // Prefer startService() when process is already foreground-bound (avoids arming fatal FGS timeout
                // on Android 14/15 while SecretCameraService still promotes itself to foreground immediately).
                try {
                    startService(intent)
                } catch (_: IllegalStateException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }
                }
                isSecretCameraRecording = true
                // Instant tactile ack click off-thread so Main Thread stays 0ms blocked!
                vibrateShutterAsync()
            } else {
                SecretCameraService.cancelEarlyRecorderPrep(applicationContext)
                // Never call startForegroundService for ACTION_STOP (triggers ForegroundServiceDidNotStartInTimeException)
                try {
                    startService(intent)
                } catch (_: Throwable) {
                    stopService(Intent(this, SecretCameraService::class.java))
                }
                isSecretCameraRecording = false
                try {
                    if (!feedbackExecutor.isShutdown) {
                        feedbackExecutor.execute { SecretVibrator.vibrate(this@ThreeFingerAccessibilityService, started = false) }
                    } else {
                        SecretVibrator.vibrate(this, started = false)
                    }
                } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error toggling SecretCameraService", t)
            if (earlyPrepTicketId > 0L) {
                SecretCameraService.cancelEarlyRecorderPrep(applicationContext, earlyPrepTicketId)
            }
            isSecretCameraRecording = false
        }
    }

    @Volatile private var isInstaPayPaused = false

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
        try {
            if (event == null || isInstaPayPaused) return
            if (mediaSession != null) {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                if (pm?.isInteractive == true) {
                    disableScreenOffVolumeCapture()
                }
            }
            val pkg = event.packageName?.toString() ?: ""
            if (pkg == packageName) return

            if (pkg.isNotEmpty()) {
                currentTopPackage = pkg
                lastTopPackageChangeElapsed = SystemClock.elapsedRealtime()
            }

            // Ensure passive 3-finger gesture listener stays alive across launcher/system restarts
            if (!isTranMonitorAlive()) {
                registerTranThreeFingerMonitor()
            }

            // Auto-confirm MediaProjection dialog if pending (instant 0ms delivery while enabled)
            if (isMediaProjectionPending &&
                (pkg == "com.android.systemui" || pkg == "android" || pkg.contains("permissioncontroller"))
            ) {
                if (autoConfirmMediaProjectionDialog()) {
                    isMediaProjectionPending = false
                    recomputeInteractiveWindowsState()
                }
            }

            val eventType = event.eventType
            val eventTime = SystemClock.uptimeMillis()
            val isRecentRecordRequest = userRequestedRecordTime > 0L && (eventTime - userRequestedRecordTime < 4500L)
            val isDialerPkg = pkg == "com.sh.smart.caller" ||
                pkg.contains("incallui") ||
                ((isDialerInCallFlag || isAnySimOffhook || isRecentRecordRequest) &&
                    (pkg.contains("dialer") || pkg.contains("transsion") || pkg == "android"))

            // Event-driven SmartCaller "Start Recording" card confirmation:
            // Zero idle polling! Fires only on SmartCaller/InCall window transitions or right after Vol Up+Down.
            if (isDialerPkg && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val clsLower = event.className?.toString()?.lowercase() ?: ""
                val looksLikeDialog = clsLower.contains("dialog") ||
                    clsLower.contains("alert") ||
                    clsLower.contains("prompt") ||
                    clsLower.contains("popup")
                val sourceNode = try { event.source } catch (_: Throwable) { null }
                if (!autoConfirmSmartCallerDialog(sourceNode) && (isRecentRecordRequest || looksLikeDialog)) {
                    setInteractiveWindowsRetrievalEnabled(true, autoDisableAfterMs = 1500L)
                    startSmartCallerDialogWatcher(callRecordAttemptToken, allowManualDialog = looksLikeDialog)
                }
            }

            if (AccessibilityHelper.isInstaPayPackage(pkg)) {
                Log.w(TAG, "⚡ InstaPay package event detected ($pkg) - disabling immediately!")
                pauseForInstaPay("pkg:$pkg")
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
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onAccessibilityEvent failed", t)
        }
    }

    private fun pauseForInstaPay(reason: String = "detected") {
        if (isInstaPayPaused) return
        isInstaPayPaused = true
        val nowWall = System.currentTimeMillis()
        Log.w(TAG, "⚡ pauseForInstaPay ($reason) — executing instant secure settings removal & watchdog handoff")

        try {
            AccessibilityHelper.cancelPendingReset()
            userRequestedRecordTime = 0L
            isMediaProjectionPending = false
            ScreenRecordPermissionActivity.onPermissionResult = null
            val hasSecure = AccessibilityHelper.hasSecureSettingsPermission(applicationContext)

            // STEP 1 (FIRST — while AccessibilityService is STILL bound & holding KeepAlive FGS!):
            // Arm cross-process watchdog state + AlarmManager failsafe + launch :watchdog BEFORE
            // stripping Settings.Secure or calling disableSelf(), so Android 14/15 never rejects
            // startForegroundService() with ForegroundServiceStartNotAllowedException!
            AccessibilityHelper.setServiceConnectedMarker(applicationContext, false)
            AccessibilityHelper.setWatchdogActive(applicationContext, true)
            AccessibilityHelper.saveWatchdogTriggerTime(applicationContext, nowWall)
            InstaPayWatchdogService.scheduleHeartbeatAlarm(applicationContext, delayMs = 4500L)

            try {
                val watchdogIntent = Intent(applicationContext, InstaPayWatchdogService::class.java).apply {
                    action = InstaPayWatchdogService.ACTION_START_WATCH
                    putExtra(InstaPayWatchdogService.EXTRA_TRIGGER_WALL_TIME, nowWall)
                    putExtra(InstaPayWatchdogService.EXTRA_TRIGGER_REASON, reason)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        startForegroundService(watchdogIntent)
                    } catch (fgsErr: Throwable) {
                        Log.w(TAG, "startForegroundService denied, trying startService fallback: ${fgsErr.message}")
                        try {
                            startService(watchdogIntent)
                        } catch (_: Throwable) {}
                    }
                } else {
                    startService(watchdogIntent)
                }
            } catch (t: Throwable) {
                // Keep watchdog flag & AlarmManager failsafe active so WatchdogHeartbeatReceiver still restores!
                Log.e(TAG, "Failed to start InstaPayWatchdogService (AlarmManager failsafe armed)", t)
            }

            // STEP 2 (< 0.5ms): IMMEDIATELY STRIP ACCESSIBILITY FROM SETTINGS.SECURE!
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

            // STEP 3: Always unbind service from system_server so AccessibilityManager reports 0 active services to InstaPay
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
            } else if (!hasSecure) {
                handler.post {
                    Toast.makeText(
                        applicationContext,
                        getString(R.string.toast_instapay_paused_no_adb),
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
        Log.w(TAG, "onTaskRemoved - service continues active in background")
    }

    @Volatile private var hasWarmedWindowSurface = false
    @Volatile private var hasWarmedScreenshotCapture = false
    private var prewarmSurfaceRunnable: Runnable? = null
    private var prewarmCaptureRunnable: Runnable? = null
    private var prewarmPreviewReplenishRunnable: Runnable? = null

    private fun prewarmScreenshotPipeline() {
        // Full-pipeline zero-leak warmup so Shot #1 is as fast ("tal2a") as Shot #2+:
        // 1. Pre-caches system services and keeps fast-shot/pilfer/feedback worker threads hot.
        // 2. Pre-loads MediaActionSound + Vibrator + Skia/JPEG codec off Main Thread.
        // 3. Compiles ALL GPU/Vulkan shaders for OppoScreenshotEffectView (including HARDWARE bitmap
        //    texture sampling, clipPath roundRect, LinearGradient sheen) AND floating_screenshot_preview
        //    drawables inside an invisible 64x64 alpha=0.01f window for 140ms, then tears it down cleanly.
        // 4. Performs ONE silent dry-run AccessibilityService.takeScreenshot() warmup on startup so
        //    SurfaceFlinger's display-capture buffer pool + HardwareBuffer readback are hot before Shot #1.
        try {
            if (windowManager == null) {
                windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
            }
            if (audioManager == null) {
                audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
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
            if (cachedEarlyPilferPx <= 0f) cachedEarlyPilferPx = 4.5f * d
            if (cachedMinSwipePx <= 0f) cachedMinSwipePx = 10f * d

            // Lightweight off-thread codec/sound warm only (no hidden full-screen screenshots,
            // no obscuring alpha=0.01f overlays that trigger Android tapjacking protection, and no eager core threads).
            try {
                if (!feedbackExecutor.isShutdown) {
                    feedbackExecutor.execute { warmGraphicsAndCodecOffscreen() }
                }
            } catch (_: Throwable) {}

            // Delay lightweight preview XML inflation 350ms after service bind so boot/enable never stutters
            prewarmSurfaceRunnable?.let { handler.removeCallbacks(it) }
            val r = Runnable {
                prewarmSurfaceRunnable = null
                if (isInstaPayPaused) return@Runnable
                if (prewarmedPreviewView == null) {
                    try {
                        prewarmedPreviewView = LayoutInflater.from(createOverlayThemedContext())
                            .inflate(R.layout.floating_screenshot_preview, null)
                    } catch (_: Throwable) {}
                }
                hasWarmedWindowSurface = true
                hasWarmedScreenshotCapture = true
            }
            prewarmSurfaceRunnable = r
            handler.postDelayed(r, 350L)
        } catch (_: Throwable) {}
    }

    private fun schedulePrewarmedPreviewReplenish() {
        prewarmPreviewReplenishRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            prewarmPreviewReplenishRunnable = null
            if (!isInstaPayPaused && prewarmedPreviewView == null) {
                try {
                    prewarmedPreviewView = LayoutInflater.from(createOverlayThemedContext())
                        .inflate(R.layout.floating_screenshot_preview, null)
                } catch (_: Throwable) {}
            }
        }
        prewarmPreviewReplenishRunnable = r
        handler.postDelayed(r, 180L)
    }

    private fun getOrCreateSmartLensController(): com.fasha.threefingershot.screenlens.SmartLensController {
        return smartLensController ?: com.fasha.threefingershot.screenlens.SmartLensController(
            service = this,
            captureExecutor = screenshotExecutor,
            onHapticPulse = { vibrateShutterAsync() },
            getLastSystemShotElapsedMs = { lastTakeScreenshotElapsedMs },
            recordSystemShotElapsedMs = { ts -> lastTakeScreenshotElapsedMs = ts },
            pulseInteractiveWindows = { setInteractiveWindowsRetrievalEnabled(true, autoDisableAfterMs = 900L) }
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
        try {
            prewarmedPreviewView?.findViewById<ImageView>(R.id.ivThumbnail)?.apply {
                (drawable as? HardwareSafeBitmapDrawable)?.releaseFallback()
                setImageDrawable(null)
            }
        } catch (_: Throwable) {}
        prewarmedPreviewView = null
    }

    private fun warmGraphicsAndCodecOffscreen() {
        try {
            SecretCameraService.prewarmCameraConfig(applicationContext)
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
                tiny.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (scaled !== tiny) scaled.recycle()
            tiny.recycle()
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isCallRecordingActive) {
            stopCallRecordingInternal()
        }
        unregisterCallStateCallback()
        unregisterDialerStateObserver()
        unregisterCameraAvailabilityCallback()
        unregisterTranThreeFingerMonitor()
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
        handler.removeCallbacksAndMessages(null)
        prewarmedPreviewView = null
        synchronized(shutterSoundLock) {
            try { shutterSound?.release() } catch (_: Exception) {}
            shutterSound = null
        }
        try { screenshotExecutor.shutdownNow() } catch (_: Exception) {}
        try { clipboardExecutor.shutdownNow() } catch (_: Exception) {}
        try { pilferExecutor.shutdownNow() } catch (_: Exception) {}
        try { feedbackExecutor.shutdownNow() } catch (_: Exception) {}
        try { imageSaveExecutor.shutdownNow() } catch (_: Exception) {}
        if (instance == this) instance = null
        AccessibilityHelper.setServiceConnectedMarker(applicationContext, false)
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
        @Volatile private var retainedByExternalConsumer: Boolean = false
        private var activeReaders: Int = 0
        private var pendingRecycle: Boolean = false
        private val lock = Object()

        fun peekReadySoftwareBitmap(): Bitmap? = softwareBitmap?.takeIf { !it.isRecycled }

        fun markRetainedExternally() {
            synchronized(lock) {
                retainedByExternalConsumer = true
                pendingRecycle = false
            }
        }

        fun awaitSoftwareBitmap(timeoutMs: Long = 1500L): Bitmap? {
            softwareBitmap?.takeIf { !it.isRecycled }?.let { return it }
            synchronized(lock) {
                return resolveSoftwareBitmapLocked()
            }
        }

        /**
         * Acquires a ref-counted handle to the software bitmap so concurrent copy/share/save
         * tasks can NEVER have the bitmap recycled underneath them while compressing.
         * Callers MUST pair every non-null return with [releaseSoftwareBitmap].
         */
        fun acquireSoftwareBitmap(): Bitmap? {
            synchronized(lock) {
                val bmp = resolveSoftwareBitmapLocked() ?: return null
                activeReaders++
                return bmp
            }
        }

        fun releaseSoftwareBitmap() {
            synchronized(lock) {
                if (activeReaders > 0) activeReaders--
                if (activeReaders == 0 && pendingRecycle && !retainedByExternalConsumer) {
                    pendingRecycle = false
                    recycleSoftwareLocked()
                }
            }
        }

        private fun resolveSoftwareBitmapLocked(): Bitmap? {
            softwareBitmap?.takeIf { !it.isRecycled }?.let { return it }
            if (displayBitmap.isRecycled) return null
            val converted = try {
                if (displayBitmap.config == Bitmap.Config.HARDWARE) {
                    displayBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    displayBitmap
                }
            } catch (_: Throwable) {
                null
            }
            softwareBitmap = converted
            return converted
        }

        private fun recycleSoftwareLocked() {
            val sw = softwareBitmap
            softwareBitmap = null
            if (sw != null && sw !== displayBitmap && !sw.isRecycled) {
                try { sw.recycle() } catch (_: Throwable) {}
            }
        }

        fun recycleSoftwareIfUnused() {
            synchronized(lock) {
                if (retainedByExternalConsumer) return
                if (activeReaders > 0) {
                    pendingRecycle = true
                    return
                }
                pendingRecycle = false
                recycleSoftwareLocked()
            }
        }
    }

    private fun captureSingleScreenshotNow(source: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            captureSingleScreenshotApi30(source)
        } else {
            vibrateShutterAsync()
            try { performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) } catch (_: Throwable) {}
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun captureSingleScreenshotApi30(source: String) {
        val captureStartMs = SystemClock.elapsedRealtime()
        lastTakeScreenshotElapsedMs = captureStartMs
        try {
            if (screenshotExecutor.isShutdown) {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                return
            }
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        try {
                            val completedNow = SystemClock.elapsedRealtime()
                            lastTakeScreenshotCompletedElapsedMs = completedNow
                            val cbElapsedMs = completedNow - captureStartMs
                            // Play shutter sound off Main Thread immediately so cold AudioFlinger NEVER stalls Shot #1!
                            playShutterSoundAsync()
                            val hwBitmap = try {
                                val hwBuffer = screenshotResult.hardwareBuffer
                                try {
                                    val colorSpace = screenshotResult.colorSpace
                                    // Zero-copy GPU-resident HARDWARE bitmap (<0.2ms): ZERO CPU readback before animation!
                                    Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                                } finally {
                                    try { hwBuffer.close() } catch (_: Throwable) {}
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "Error wrapping hardware buffer", t)
                                null
                            }

                            if (hwBitmap != null && !hwBitmap.isRecycled) {
                                val holder = PendingShotBitmaps(hwBitmap)
                                Log.w(TAG, "takeScreenshot SUCCESS ($source) cb=${cbElapsedMs}ms (zero-copy GPU)")

                                // Dispatch OPPO ColorOS GPU effect IMMEDIATELY; CPU ARGB_8888 copy is created lazily only when saving/editing
                                handler.postAtFrontOfQueue {
                                    try {
                                        if (isInstaPayPaused) return@postAtFrontOfQueue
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
                                    } catch (t: Throwable) {
                                        Log.e(TAG, "Error presenting captured screenshot", t)
                                        dismissActiveCaptureEffect()
                                        flushPendingScreenshotSave()
                                    }
                                }
                            } else {
                                handler.post {
                                    try { performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) } catch (_: Throwable) {}
                                }
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "Unhandled error in takeScreenshot.onSuccess", t)
                            handler.post {
                                try { performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) } catch (_: Throwable) {}
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastTakeScreenshotCompletedElapsedMs = SystemClock.elapsedRealtime()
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
                                if (nowElapsed - lastPoisonedConnectionHealElapsedMs >= 15_000L) {
                                    lastPoisonedConnectionHealElapsedMs = nowElapsed
                                    Log.e(TAG, "⚡ Poisoned AccessibilityService connection detected (takeScreenshot=1 & performGlobalAction=false) -> auto-healing via OFF -> ON reset")
                                    AccessibilityHelper.forceResetAndEnable(applicationContext)
                                }
                            }
                        }
                    }
                }
            )
            vibrateShutterAsync()
        } catch (t: Throwable) {
            Log.e(TAG, "takeScreenshot threw synchronously, falling back to global action", t)
            vibrateShutterAsync()
            try { performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) } catch (_: Throwable) {}
        }
    }

    @Volatile private var pendingPreviewShot: PendingShotBitmaps? = null
    @Volatile private var discardPendingScreenshotSave = false

    private fun flushPendingScreenshotSave(afterSave: ((Uri?) -> Unit)? = null) {
        if (discardPendingScreenshotSave) {
            pendingPreviewShot?.recycleSoftwareIfUnused()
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
            var acquired = false
            try {
                if (!(discardPendingScreenshotSave && token == currentScreenshotToken)) {
                    val bmp = shotHolder.acquireSoftwareBitmap()
                    if (bmp != null) {
                        acquired = true
                        saved = saveBitmapToGallery(bmp)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error saving full screenshot", t)
            } finally {
                if (acquired) shotHolder.releaseSoftwareBitmap()
                shotHolder.recycleSoftwareIfUnused()
                finishOwnScreenshotSave(2000L)
                handler.post {
                    val isCurrent = (token == currentScreenshotToken)
                    var finalUri = saved
                    if (isCurrent && discardPendingScreenshotSave && finalUri != null) {
                        val staleUri = finalUri
                        finalUri = null
                        executeSaveTask {
                            try { contentResolver.delete(staleUri, null, null) } catch (_: Exception) {}
                        }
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
        } catch (_: Throwable) {}
    }

    private fun vibrateShutterAsync() {
        try {
            if (!feedbackExecutor.isShutdown) {
                feedbackExecutor.execute { vibrateShutter() }
            }
        } catch (_: Throwable) {}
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
        } catch (_: Throwable) {}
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
        anim?.let { a ->
            try { a.removeAllUpdateListeners() } catch (_: Throwable) {}
            try { a.removeAllListeners() } catch (_: Throwable) {}
            try { a.cancel() } catch (_: Throwable) {}
        }
        effectView?.let { ev ->
            try { ev.release() } catch (_: Throwable) {}
            try {
                windowManager?.removeViewImmediate(ev)
            } catch (_: Throwable) {}
        }
    }

    private fun computeFloatingPreviewMetrics(wm: WindowManager): FloatingPreviewMetrics {
        val (screenW, screenH) = currentScreenSize(wm)
        val density = resources.displayMetrics.density
        val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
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
        } catch (t: Throwable) {
            Log.w(TAG, "OPPO screenshot effect fallback: ${t.message}")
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
        } catch (_: Throwable) {}
    }

    private fun vibrateShutter() {
        vibrateSnap()
    }

    /**
     * Shows preview thumbnail in the vertical middle on the left edge.
     * Features:
     * - Instant appearance (Ù ÙŠ Ù„Ø­Ø¸ØªÙ‡Ø§)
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
                LayoutInflater.from(createOverlayThemedContext()).inflate(R.layout.floating_screenshot_preview, null)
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

            // Display GPU-resident hardware bitmap directly — zero scaling, zero upload, software-canvas safe!
            if (!shotBitmaps.displayBitmap.isRecycled) {
                (ivThumbnail.drawable as? HardwareSafeBitmapDrawable)?.releaseFallback()
                ivThumbnail.setImageDrawable(HardwareSafeBitmapDrawable(resources, shotBitmaps.displayBitmap))
            }

            // Click on Edit icon button - instant launch with zero Main-Thread blocking
            btnEditCrop.setOnClickListener {
                discardPendingScreenshotSave = true
                pendingPreviewShot = null
                isPendingOpenWith = false
                dismissFloatingPreview(animated = false, saveIfPending = false)
                shotBitmaps.markRetainedExternally()
                val ready = shotBitmaps.peekReadySoftwareBitmap()
                if (ready != null) {
                    openCropEditor(ready)
                } else {
                    executeSaveTask {
                        val sw = shotBitmaps.awaitSoftwareBitmap(1500L)
                        if (sw != null) {
                            handler.post { if (!isInstaPayPaused) openCropEditor(sw) }
                        }
                    }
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
                val uriToDelete = currentSavedUri
                currentSavedUri = null
                if (uriToDelete != null) {
                    executeSaveTask {
                        try { contentResolver.delete(uriToDelete, null, null) } catch (_: Exception) {}
                    }
                }
                shotBitmaps.markRetainedExternally()
                val ready = shotBitmaps.peekReadySoftwareBitmap()
                if (ready != null) {
                    startScrollCapture(ready)
                } else {
                    executeSaveTask {
                        val sw = shotBitmaps.awaitSoftwareBitmap(1500L)
                        if (sw != null) {
                            handler.post { if (!isInstaPayPaused) startScrollCapture(sw) }
                        }
                    }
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
                val uriToDelete = currentSavedUri
                currentSavedUri = null
                if (uriToDelete != null) {
                    executeSaveTask {
                        try { contentResolver.delete(uriToDelete, null, null) } catch (_: Exception) {}
                    }
                }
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
            val thumbW = (previewMetrics.thumbnailRight - previewMetrics.thumbnailLeft).toInt().coerceAtLeast(1)
            val thumbH = (previewMetrics.thumbnailBottom - previewMetrics.thumbnailTop).toInt().coerceAtLeast(1)
            thumbnailFrame?.layoutParams?.let { lp ->
                if (lp.width != thumbW || lp.height != thumbH) {
                    lp.width = thumbW
                    lp.height = thumbH
                    thumbnailFrame.layoutParams = lp
                }
            }

            val badgeFullscreen = view.findViewById<View>(R.id.badgeFullscreen)

            // Position: Exact TOP|START pixel coordinates matching OppoScreenshotEffectView (0.0px inset drift!)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = previewMetrics.windowX
                y = previewMetrics.windowTop
                windowAnimations = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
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
            val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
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
                try {
                    val vto = view.viewTreeObserver
                    if (vto.isAlive) {
                        vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                try {
                                    val curVto = view.viewTreeObserver
                                    if (curVto.isAlive) {
                                        curVto.removeOnPreDrawListener(this)
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                            curVto.registerFrameCommitCallback {
                                                view.postOnAnimation(releaseEffectAfterPresent)
                                            }
                                        }
                                    }
                                } catch (_: Throwable) {}
                                handler.postDelayed(releaseEffectAfterPresent, 64L)
                                return true
                            }
                        })
                    } else {
                        handler.postDelayed(releaseEffectAfterPresent, 64L)
                    }
                } catch (_: Throwable) {
                    handler.postDelayed(releaseEffectAfterPresent, 64L)
                }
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
            val longPressHoldMs = 300L
            val fullFadeDistance = 50f * density
            val releaseDismissThreshold = 15f * density
            val flickMinDistance = 8f * density
            val flickSpeedPxPerSec = 220f * density

            fun cancelPendingLongPress() {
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

                            val holdCopyTask = Runnable {
                                previewLongPressCopyRunnable = null
                                if (floatingPreviewView !== view || dismissedThisTouch || isDragging) return@Runnable
                                longPressTriggered = true

                                // Satisfying confirmation pop on the thumbnail
                                thumbnailFrame?.let { tf ->
                                    tf.animate().cancel()
                                    tf.animate()
                                        .scaleX(1.06f)
                                        .scaleY(1.06f)
                                        .setDuration(75L)
                                        .setInterpolator(DecelerateInterpolator(2.0f))
                                        .withEndAction {
                                            tf.animate()
                                                .scaleX(1f)
                                                .scaleY(1f)
                                                .setDuration(85L)
                                                .start()
                                        }
                                        .start()
                                }

                                copyScreenshotToClipboard(shotBitmaps)

                                // Dismiss preview cleanly right after the tactile confirmation beat so user can paste immediately
                                dismissPreviewRunnable?.let { handler.removeCallbacks(it) }
                                val dismissTask = Runnable {
                                    dismissFloatingPreview(animated = true, saveIfPending = true)
                                }
                                dismissPreviewRunnable = dismissTask
                                handler.postDelayed(dismissTask, 150L)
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
                            val snapBackDismiss = Runnable { dismissFloatingPreview(animated = true) }
                            dismissPreviewRunnable = snapBackDismiss
                            handler.postDelayed(snapBackDismiss, previewStayMs)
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
            val autoDismiss = Runnable {
                dismissFloatingPreview(animated = true)
            }
            dismissPreviewRunnable = autoDismiss
            handler.postDelayed(autoDismiss, previewStayMs)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to display floating screenshot preview", t)
            dismissActiveCaptureEffect()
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
                    (drawable as? HardwareSafeBitmapDrawable)?.releaseFallback()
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
            pendingRemovingOverlays.add(view)
            val forceRemove = Runnable {
                pendingRemovingOverlays.remove(view)
                try { windowManager?.removeViewImmediate(view) } catch (_: Exception) {}
                cleanPreviewViewReferences(view)
            }
            handler.postDelayed(forceRemove, 260L)
            val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val exitSlideX = (if (isRtl) 130f else -130f) * resources.displayMetrics.density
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
            pendingRemovingOverlays.remove(view)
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
        } catch (_: Throwable) {}
    }

    private fun vibrateCopyConfirm() {
        HapticFeedbackHelper.playLightCopyHaptic(this)
    }

    /**
     * Copies the captured screenshot instantaneously as a high-quality SIMD JPEG content:// URI
     * via FileProvider on a dedicated high-priority thread so any app (WhatsApp, Telegram, Chrome,
     * Notes, etc.) receives automatic read permission with ~20ms total latency and a subtle light haptic.
     */
    private fun copyScreenshotToClipboard(shotBitmaps: PendingShotBitmaps) {
        val submitted = executeClipboardTask {
            var copiedUri: Uri? = null
            var writtenFileName: String? = null
            var acquired = false
            try {
                val swBitmap = shotBitmaps.acquireSoftwareBitmap()
                if (swBitmap != null) {
                    acquired = true
                    val shareDir = File(cacheDir, "shared").apply { mkdirs() }
                    val clipFile = File(shareDir, "clip_shot_${System.currentTimeMillis()}.jpg")

                    val ok = FileOutputStream(clipFile).use { out ->
                        swBitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    }
                    if (!ok) {
                        try { clipFile.delete() } catch (_: Exception) {}
                    } else {
                        writtenFileName = clipFile.name
                        copiedUri = FileProvider.getUriForFile(
                            this@ThreeFingerAccessibilityService,
                            "${packageName}.fileprovider",
                            clipFile
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed preparing screenshot for clipboard", t)
            } finally {
                if (acquired) shotBitmaps.releaseSoftwareBitmap()
            }

            val keepFile = writtenFileName
            handler.postAtFrontOfQueue {
                val uri = copiedUri
                if (uri == null) {
                    showCopiedScreenshotPopup(
                        previewBitmap = null,
                        messageResId = R.string.popup_screenshot_copy_failed,
                        isSuccess = false
                    )
                    return@postAtFrontOfQueue
                }
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    if (cm == null) {
                        showCopiedScreenshotPopup(null, R.string.popup_screenshot_copy_failed, isSuccess = false)
                        return@postAtFrontOfQueue
                    }
                    val clip = ClipData.newUri(contentResolver, "Screenshot", uri)
                    cm.setPrimaryClip(clip)
                    val mime = if (clip.description.mimeTypeCount > 0) clip.description.getMimeType(0) else "unknown"
                    Log.w(TAG, "📋 Screenshot copied to clipboard: uri=$uri mime=$mime")
                    vibrateCopyConfirmAsync()
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        showCopiedScreenshotPopup(
                            previewBitmap = shotBitmaps.displayBitmap,
                            messageResId = R.string.popup_screenshot_copied,
                            isSuccess = true
                        )
                    }
                    if (keepFile != null) {
                        executeClipboardTask {
                            try {
                                val shareDir = File(cacheDir, "shared")
                                shareDir.listFiles { _, name -> name.startsWith("clip_shot_") && name != keepFile }
                                    ?.sortedByDescending { it.lastModified() }
                                    ?.drop(1)
                                    ?.forEach { old -> try { old.delete() } catch (_: Exception) {} }
                            } catch (_: Exception) {}
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "ClipboardManager.setPrimaryClip failed", t)
                    showCopiedScreenshotPopup(null, R.string.popup_screenshot_copy_failed, isSuccess = false)
                }
            }
        }
        if (!submitted) {
            showCopiedScreenshotPopup(null, R.string.popup_screenshot_copy_failed, isSuccess = false)
        }
    }

    /**
     * Builds an overlay inflation Context honoring the user's selected in-app theme
     * (Auto / Light / Dark) so service-inflated floating pills always match the app theme.
     */
    private fun createOverlayThemedContext(): Context {
        ThreeFingerPreferences.ensureLoaded(this)
        val nightBit = when (ThreeFingerPreferences.themeMode) {
            ThreeFingerPreferences.THEME_LIGHT -> Configuration.UI_MODE_NIGHT_NO
            ThreeFingerPreferences.THEME_DARK -> Configuration.UI_MODE_NIGHT_YES
            else -> null
        }
        val base = if (nightBit != null) {
            val cfg = Configuration(resources.configuration)
            cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightBit
            createConfigurationContext(cfg)
        } else {
            this
        }
        return ContextThemeWrapper(base, R.style.Theme_ThreeFingerShot)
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
            val popupView = LayoutInflater.from(createOverlayThemedContext()).inflate(R.layout.floating_copied_popup, null)
            val ivThumb = popupView.findViewById<ImageView>(R.id.ivCopiedThumb)
            val ivBadge = popupView.findViewById<ImageView>(R.id.ivCopiedBadge)
            val tvMessage = popupView.findViewById<TextView>(R.id.tvCopiedMessage)

            tvMessage.setText(messageResId)
            if (isSuccess && previewBitmap != null && !previewBitmap.isRecycled) {
                ivThumb.visibility = View.VISIBLE
                ivThumb.setImageDrawable(HardwareSafeBitmapDrawable(resources, previewBitmap))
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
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
            try {
                v.findViewById<ImageView>(R.id.ivCopiedThumb)?.apply {
                    (drawable as? HardwareSafeBitmapDrawable)?.releaseFallback()
                    setImageDrawable(null)
                }
            } catch (_: Exception) {}
        }
        if (animated && view.isAttachedToWindow) {
            val density = resources.displayMetrics.density
            pendingRemovingOverlays.add(view)
            val forceRemove = Runnable {
                pendingRemovingOverlays.remove(view)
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
            pendingRemovingOverlays.remove(view)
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
            var acquired = false
            try {
                val bitmap = shotBitmaps.acquireSoftwareBitmap() ?: return@executeSaveTask
                acquired = true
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
            } catch (t: Throwable) {
                Log.e(TAG, "Failed sharing temp JPEG fallback", t)
            } finally {
                if (acquired) shotBitmaps.releaseSoftwareBitmap()
            }
        }
    }

    private fun shareScreenshot(shotBitmaps: PendingShotBitmaps) {
        val uri = currentSavedUri
        if (uri != null) {
            val mime = runCatching { contentResolver.getType(uri) }.getOrNull() ?: "image/jpeg"
            if (launchShareUriIntent(uri, mime)) return
        }

        if (pendingPreviewShot != null || isSaveInFlight) {
            flushPendingScreenshotSave { savedUri ->
                val savedMime = if (savedUri != null) {
                    runCatching { contentResolver.getType(savedUri) }.getOrNull() ?: "image/jpeg"
                } else {
                    "image/jpeg"
                }
                if (savedUri == null || !launchShareUriIntent(savedUri, savedMime)) {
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
        if (!DeviceCompatHelper.hasMediaStoreWritePermission(this)) {
            Log.w(TAG, "Missing WRITE_EXTERNAL_STORAGE on API 28; cannot insert screenshot into MediaStore")
            return null
        }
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
    private var consecutiveIdenticalFrames = 0
    private var scrollRateLimitRetries = 0
    private var estimatedScrollHeight = 0
    private var conveyorSegmentIndex = 0
    private var activeConveyorStroke: GestureDescription.StrokeDescription? = null
    @Volatile private var isFrameCaptureInFlight = false
    private val scrollBitmapLock = Any()

    private fun startScrollCapture(initialBitmap: Bitmap) {
        if (isScrollCapturing) return
        resetVolumeKeyTracking()
        val session = ++scrollSessionToken
        isScrollCapturing = true
        isScrollActive = true
        isConveyorGestureInFlight = false
        finishingScrollSessionToken = -1L
        hasCleanFinalScrollFrame = false
        pendingScrollFinishToastResId = 0
        consecutiveIdenticalFrames = 0
        scrollRateLimitRetries = 0
        estimatedScrollHeight = initialBitmap.height
        conveyorFailureCount = 0
        conveyorSegmentIndex = 0
        activeConveyorStroke = null
        isFrameCaptureInFlight = false
        val previousToRecycle: List<Bitmap>
        synchronized(scrollBitmapLock) {
            previousToRecycle = ArrayList(scrollBitmaps)
            scrollBitmaps.clear()
            scrollFrameDeltas.clear()
            scrollBitmaps.add(initialBitmap)
            scrollFrameDeltas.add(0)
        }
        recycleScrollBitmapsSafely(previousToRecycle)

        val density = resources.displayMetrics.density
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager) ?: run {
            cancelScrollCapture()
            return
        }
        try {
            val (_, screenH) = currentScreenSize(wm)
            val bottomOffsetPx = getBottomNavBarInsetPx(wm) + (18 * density).toInt()
            // Tight upper bound of the Stop pill + upward ambient shadow (56dp pill + 12dp clearance)
            scrollBarSafeTopY = (screenH - bottomOffsetPx - (68 * density).toInt())
                .coerceIn((screenH * 0.42f).toInt(), screenH)

            // Floating action bar positioned at bottom center above nav bar (ZERO full-screen touch-blocker windows!)
            val themedContext = createOverlayThemedContext()
            val inflater = LayoutInflater.from(themedContext)
            val bottomBar = inflater.inflate(R.layout.layout_scroll_capture_bar, null)
            val btnScrollStop = bottomBar.findViewById<View>(R.id.btnScrollStop)
            val btnScrollCancel = bottomBar.findViewById<View>(R.id.btnScrollCancel)
            btnScrollStop.setOnClickListener { v ->
                if (!v.isEnabled || scrollSessionToken != session) return@setOnClickListener
                Log.w(TAG, "STOP clicked by user!")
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
                vibrateShutterAsync()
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
                y = bottomOffsetPx
                windowAnimations = 0
            }

            wm.addView(bottomBar, barParams)
            captureBottomBarView = bottomBar
            bottomBar.post {
                if (scrollSessionToken == session && bottomBar.isAttachedToWindow) {
                    val loc = IntArray(2)
                    bottomBar.getLocationOnScreen(loc)
                    if (loc[1] > 0) {
                        val measuredSafeTop = (loc[1] - (10 * density).toInt())
                            .coerceIn((screenH * 0.40f).toInt(), screenH)
                        scrollBarSafeTopY = minOf(scrollBarSafeTopY, measuredSafeTop)
                    }
                }
            }

            // Start the continuous conveyor scroll loop after 120ms
            handler.postDelayed({
                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                    performConveyorStep(session)
                }
            }, 120L)

        } catch (t: Throwable) {
            Log.e(TAG, "Error starting scroll capture", t)
            cancelScrollCapture()
        }
    }

    /**
     * Controlled zero-fling downward scroll step:
     * Phase 1 glides ~28% of screen height, then Phase 2 holds the finger stationary for 95ms before
     * lifting so Android's VelocityTracker drops to ~0 px/s (zero runaway fling + zero overscroll stretch).
     */
    private fun handleConveyorTransientFailure(reason: String, session: Long) {
        if (scrollSessionToken != session) return
        conveyorFailureCount++
        Log.w(TAG, "Conveyor step transient failure ($reason) count=$conveyorFailureCount/8")
        if (conveyorFailureCount >= 8) {
            isScrollCapturing = false
            isScrollActive = false
            handler.post {
                if (scrollSessionToken != session || finishingScrollSessionToken == session) return@post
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

        // Controlled ~28% drag followed by 95ms stationary hold so VelocityTracker = 0 at finger lift
        val startY = screenH * 0.66f
        val endY = screenH * 0.38f
        val dragDurationMs = 240L
        val holdDurationMs = 95L

        val dragPath = Path().apply {
            moveTo(midX, startY)
            lineTo(midX, endY)
        }

        val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDurationMs, true)
        val dragGesture = GestureDescription.Builder().addStroke(dragStroke).build()

        isConveyorGestureInFlight = true
        val dispatched = try {
            dispatchGesture(dragGesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) {
                        isConveyorGestureInFlight = false
                        return
                    }

                    val holdPath = Path().apply {
                        moveTo(midX, endY)
                        lineTo(midX, endY - 0.5f)
                    }
                    val releaseDispatched = try {
                        val holdStroke = dragStroke.continueStroke(holdPath, 0L, holdDurationMs, false)
                        val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
                        dispatchGesture(holdGesture, object : GestureResultCallback() {
                            override fun onCompleted(gd: GestureDescription?) {
                                isConveyorGestureInFlight = false
                                if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) return
                                handler.postDelayed({
                                    if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                        captureConveyorFrame(session)
                                    }
                                }, 75L)
                            }

                            override fun onCancelled(gd: GestureDescription?) {
                                isConveyorGestureInFlight = false
                                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                    handler.postDelayed({
                                        if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                            captureConveyorFrame(session)
                                        }
                                    }, 90L)
                                }
                            }
                        }, null)
                    } catch (_: Throwable) {
                        false
                    }

                    if (!releaseDispatched) {
                        isConveyorGestureInFlight = false
                        if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                            handler.postDelayed({
                                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                    captureConveyorFrame(session)
                                }
                            }, 110L)
                        }
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    isConveyorGestureInFlight = false
                    if (scrollSessionToken != session && !isScrollCapturing) return
                    if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                        handleConveyorTransientFailure("gesture_cancelled", session)
                    }
                }
            }, null)
        } catch (t: Throwable) {
            Log.e(TAG, "dispatchGesture threw during scroll step", t)
            false
        }

        if (!dispatched) {
            isConveyorGestureInFlight = false
            if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                handleConveyorTransientFailure("gesture_not_dispatched", session)
            }
        }
    }

    private fun captureConveyorFrame(session: Long) {
        if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return
        }
        if (isFrameCaptureInFlight) return

        // Respect Android 11-16's 1000ms server-side takeScreenshot() interval WITHOUT issuing extra blind scrolls!
        val lastShotRefMs = maxOf(lastTakeScreenshotElapsedMs, lastTakeScreenshotCompletedElapsedMs)
        val elapsedSinceLastShot = SystemClock.elapsedRealtime() - lastShotRefMs
        val minIntervalMs = 1080L
        if (elapsedSinceLastShot in 0 until minIntervalMs) {
            val waitMs = (minIntervalMs - elapsedSinceLastShot).coerceAtLeast(35L)
            handler.postDelayed({ captureConveyorFrame(session) }, waitMs)
            return
        }

        isFrameCaptureInFlight = true
        lastTakeScreenshotElapsedMs = SystemClock.elapsedRealtime()
        captureConveyorFrameApi30(session)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun captureConveyorFrameApi30(session: Long) {
        try {
            if (screenshotExecutor.isShutdown) {
                isFrameCaptureInFlight = false
                return
            }
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshotResult: ScreenshotResult) {
                        lastTakeScreenshotCompletedElapsedMs = SystemClock.elapsedRealtime()
                        var copy: Bitmap? = null
                        var ownershipTransferred = false
                        try {
                            conveyorFailureCount = 0
                            scrollRateLimitRetries = 0
                            val hwBuffer = screenshotResult.hardwareBuffer
                            copy = try {
                                val colorSpace = screenshotResult.colorSpace
                                val fullBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                                // Prefer RGB_565 for opaque intermediate scroll frames (50% less RAM, prevents OOM/LMK!)
                                val c = fullBitmap?.copy(Bitmap.Config.RGB_565, false)
                                    ?: fullBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                try { fullBitmap?.recycle() } catch (_: Throwable) {}
                                c
                            } catch (t: Throwable) {
                                Log.e(TAG, "Error copying conveyor frame buffer", t)
                                null
                            } finally {
                                try { hwBuffer.close() } catch (_: Throwable) {}
                            }

                            if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) {
                                return
                            }

                            val validCopy = copy ?: return
                            // Safe to read lastBmp outside scrollBitmapLock because all bitmap recycling is serialized on screenshotExecutor!
                            val lastBmp = synchronized(scrollBitmapLock) {
                                scrollBitmaps.lastOrNull()?.takeIf { !it.isRecycled }
                            }
                            val (scrollDelta, nearlyIdentical, strictlyIdentical) = try {
                                if (lastBmp != null && !lastBmp.isRecycled) {
                                    val delta = findScrollAmount(lastBmp, validCopy, scrollBarSafeTopY)
                                    if (delta <= 18) {
                                        val (avgDiff, changedPermille) = measureFrameSimilarity(lastBmp, validCopy)
                                        val strict = delta == 0 && avgDiff < 6L && changedPermille < 8L
                                        val same = strict || delta == 0 || (avgDiff < 13L && changedPermille < 18L)
                                        Triple(delta, same, strict)
                                    } else {
                                        Triple(delta, false, false)
                                    }
                                } else {
                                    Triple(100, false, false)
                                }
                            } catch (_: Throwable) {
                                return
                            }

                            var reachedBottom = false
                            var reachedMaxPages = false
                            var staleSession = false
                            synchronized(scrollBitmapLock) {
                                if (scrollSessionToken != session || !isScrollCapturing || !isScrollActive) {
                                    staleSession = true
                                } else if (lastBmp != null && nearlyIdentical) {
                                    consecutiveIdenticalFrames++
                                    // Trigger immediately when strictly pixel-identical after a full scroll step;
                                    // keep 2-frame confirmation only for borderline low-contrast frames.
                                    if (strictlyIdentical || consecutiveIdenticalFrames >= 2) {
                                        reachedBottom = true
                                    }
                                } else {
                                    consecutiveIdenticalFrames = 0
                                    scrollBitmaps.add(validCopy)
                                    scrollFrameDeltas.add(scrollDelta)
                                    ownershipTransferred = true
                                    estimatedScrollHeight += scrollDelta.coerceAtLeast(0)
                                    // Stop below stitchBitmaps' 14,000px cap so the clean final footer is never clipped!
                                    if (scrollBitmaps.size >= 22 || estimatedScrollHeight >= 12_600) {
                                        reachedMaxPages = true
                                    }
                                }
                            }
                            if (staleSession) {
                                return
                            }
                            if (reachedBottom) {
                                Log.w(TAG, "Reached bottom of page (scrollDelta=$scrollDelta strict=$strictlyIdentical) -> opening editor instantly!")
                                isScrollActive = false
                                isScrollCapturing = false
                                pendingScrollFinishToastResId = R.string.toast_scroll_reached_end
                                handler.postAtFrontOfQueue {
                                    if (scrollSessionToken != session || finishingScrollSessionToken == session) return@postAtFrontOfQueue
                                    finishScrollCapture(session)
                                }
                                return
                            }
                            if (reachedMaxPages) {
                                isScrollActive = false
                                isScrollCapturing = false
                                pendingScrollFinishToastResId = R.string.toast_scroll_max_length
                                handler.postAtFrontOfQueue {
                                    if (scrollSessionToken != session || finishingScrollSessionToken == session) return@postAtFrontOfQueue
                                    finishScrollCapture(session)
                                }
                                return
                            }

                            // Frame captured and accepted -> dispatch next gentle step!
                            handler.postDelayed({
                                if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                    performConveyorStep(session)
                                }
                            }, 35L)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Unhandled error in conveyor onSuccess", t)
                            if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                                handler.post { handleConveyorTransientFailure("onSuccess_error", session) }
                            }
                        } finally {
                            if (!ownershipTransferred && copy != null && !copy.isRecycled) {
                                try { copy.recycle() } catch (_: Throwable) {}
                            }
                            isFrameCaptureInFlight = false
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastTakeScreenshotCompletedElapsedMs = SystemClock.elapsedRealtime()
                        isFrameCaptureInFlight = false
                        Log.d(TAG, "captureConveyorFrame transient skip (errorCode=$errorCode)")
                        if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                            handler.post {
                                if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && scrollRateLimitRetries < 4) {
                                    scrollRateLimitRetries++
                                    // Rate-limited: retry capture ONLY without scrolling again so frame overlap stays intact!
                                    handler.postDelayed({ captureConveyorFrame(session) }, 550L)
                                } else {
                                    handleConveyorTransientFailure("takeScreenshot_error_$errorCode", session)
                                }
                            }
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            isFrameCaptureInFlight = false
            Log.e(TAG, "captureConveyorFrameApi30 takeScreenshot threw", t)
            if (scrollSessionToken == session && isScrollCapturing && isScrollActive) {
                handler.post { handleConveyorTransientFailure("takeScreenshot_throw", session) }
            }
        }
    }

    /**
     * Dark-mode-safe similarity metric returning `(bestAvgRgbDiff, bestHighContrastChangedPermille)`.
     * Checks the central 50% viewport so dark UIs (where 88% of background pixels match) are
     * never mistaken for static when text/icons scrolled.
     */
    private fun measureFrameSimilarity(b1: Bitmap, b2: Bitmap): Pair<Long, Long> {
        if (b1.width != b2.width || b1.height != b2.height) return Long.MAX_VALUE to Long.MAX_VALUE
        val width = b1.width
        val height = b1.height

        val sampleL = (width * 0.15f).toInt()
        val sampleW = (width * 0.70f).toInt().coerceAtMost(width - sampleL).coerceAtLeast(8)
        val topMargin = (height * 0.22f).toInt()
        val bottomMargin = (height * 0.72f).toInt()

        val row1 = IntArray(sampleW)
        val row2 = IntArray(sampleW)

        var bestAvg = Long.MAX_VALUE
        var bestChangedPermille = Long.MAX_VALUE
        for (dy in -6..6 step 3) {
            var diff = 0L
            var samples = 0L
            var changedCount = 0L
            for (y in topMargin until bottomMargin step 6) {
                val y2 = y + dy
                if (y2 in 0 until height) {
                    b1.getPixels(row1, 0, sampleW, sampleL, y, sampleW, 1)
                    b2.getPixels(row2, 0, sampleW, sampleL, y2, sampleW, 1)
                    for (x in 0 until sampleW step 6) {
                        val p1 = row1[x]
                        val p2 = row2[x]
                        val pxDiff = abs(Color.red(p1) - Color.red(p2)) +
                            abs(Color.green(p1) - Color.green(p2)) +
                            abs(Color.blue(p1) - Color.blue(p2))
                        diff += pxDiff
                        if (pxDiff > 52) changedCount++
                        samples++
                    }
                }
            }
            val safeSamples = samples.coerceAtLeast(1L)
            val avg = diff / safeSamples
            val changedPermille = (changedCount * 1000L) / safeSamples
            if (changedPermille < bestChangedPermille || (changedPermille == bestChangedPermille && avg < bestAvg)) {
                bestChangedPermille = changedPermille
                bestAvg = avg
            }
        }
        return bestAvg to bestChangedPermille
    }

    private fun isFrameNearlyIdentical(b1: Bitmap, b2: Bitmap): Boolean {
        val (bestAvg, bestChangedPermille) = measureFrameSimilarity(b1, b2)
        return bestAvg < 13L && bestChangedPermille < 18L
    }

    private fun isSameScrollPosition(b1: Bitmap, b2: Bitmap): Boolean {
        if (isFrameNearlyIdentical(b1, b2)) return true
        val s = findScrollAmount(b1, b2, scrollBarSafeTopY)
        return s in 1..18
    }

    private fun hideAndRemoveScrollBottomBar() {
        val bar = captureBottomBarView ?: return
        captureBottomBarView = null
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
        try {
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

    private fun finishScrollCapture(session: Long = scrollSessionToken) {
        if (scrollSessionToken != session) return
        // Idempotent per-session guard so Stop button + reachedBottom/maxPages NEVER double-finish!
        if (finishingScrollSessionToken == session) return
        val frameCount = synchronized(scrollBitmapLock) { scrollBitmaps.size }
        if (!isScrollCapturing && frameCount == 0 && captureBottomBarView == null) {
            return
        }
        finishingScrollSessionToken = session
        isScrollCapturing = false
        isScrollActive = false
        conveyorFailureCount = 0
        scrollRateLimitRetries = 0
        activeConveyorStroke = null
        conveyorSegmentIndex = 0

        hideAndRemoveScrollBottomBar()

        if (frameCount == 0) {
            return
        }

        // Instant zero-wait handoff to stitch + CropScreenshotActivity:
        // - If only initial frame [0] exists, it was captured BEFORE the Stop bar appeared (100% full height).
        // - Otherwise stitchBitmaps crops the bottom footer strictly above scrollBarSafeTopY so the
        //   Stop bar never leaks while eliminating the 1.4s Android takeScreenshot cooldown wait!
        hasCleanFinalScrollFrame = (frameCount <= 1)
        vibrateShutterAsync()
        processAndStitchFrames(session)
    }

    private fun processAndStitchFrames(session: Long) {
        if (scrollSessionToken != session) return
        val toastRes = pendingScrollFinishToastResId
        pendingScrollFinishToastResId = 0

        val frames: ArrayList<Bitmap>
        val cachedDeltas: ArrayList<Int>
        synchronized(scrollBitmapLock) {
            frames = ArrayList(scrollBitmaps)
            cachedDeltas = ArrayList(scrollFrameDeltas)
            scrollBitmaps.clear()
            scrollFrameDeltas.clear()
        }
        if (frames.isEmpty()) {
            return
        }
        val cleanLastFrame = hasCleanFinalScrollFrame
        val safeBarTop = scrollBarSafeTopY

        val submitted = try {
            if (!screenshotExecutor.isShutdown) {
                screenshotExecutor.execute {
                    var stitched: Bitmap? = null
                    try {
                        if (scrollSessionToken != session) return@execute
                        stitched = stitchBitmaps(frames, cachedDeltas, cleanLastFrame, safeBarTop)
                        val finalBmp = stitched
                        handler.postAtFrontOfQueue {
                            if (scrollSessionToken != session) {
                                try { finalBmp.recycle() } catch (_: Exception) {}
                                return@postAtFrontOfQueue
                            }
                            currentScreenshotToken++
                            val token = currentScreenshotToken
                            currentSavedUri = null
                            // Open editor IMMEDIATELY with zero disk I/O contention!
                            openCropEditor(finalBmp, saveToken = token)

                            if (toastRes != 0) {
                                handler.post {
                                    try { Toast.makeText(this@ThreeFingerAccessibilityService, getString(toastRes), Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
                                }
                            }

                            // Defer background Gallery auto-save by 250ms so CropScreenshotActivity gets 100% CPU/GPU
                            // bandwidth for its first frame, and skip entirely if user already copied/saved/superseded it.
                            handler.postDelayed({
                                if (CropScreenshotActivity.isTokenSuperseded(token) || finalBmp.isRecycled) {
                                    return@postDelayed
                                }
                                markOwnScreenshotSave()
                                executeSaveTask {
                                    var savedUri: Uri? = null
                                    try {
                                        if (!CropScreenshotActivity.isTokenSuperseded(token) && !finalBmp.isRecycled) {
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
                                    } catch (t: Throwable) {
                                        Log.e(TAG, "Error auto-saving stitched scroll screenshot", t)
                                    } finally {
                                        finishOwnScreenshotSave(2000L)
                                    }
                                }
                            }, 250L)
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Error stitching scroll screenshots", t)
                        val fallback = if (scrollSessionToken == session && frames.isNotEmpty()) {
                            try { frames[0].copy(Bitmap.Config.ARGB_8888, true) } catch (_: Throwable) { null }
                        } else null
                        handler.postAtFrontOfQueue {
                            if (scrollSessionToken == session) {
                                fallback?.let { openCropEditor(it) }
                            } else {
                                try { fallback?.recycle() } catch (_: Exception) {}
                            }
                        }
                    } finally {
                        // Free memory by recycling individual scrolled frame bitmaps EXCEPT the one passed to editor
                        for (f in frames) {
                            if (f !== stitched) {
                                try { f.recycle() } catch (_: Exception) {}
                            }
                        }
                    }
                }
                true
            } else {
                false
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed submitting scroll stitch job", t)
            false
        }
        if (!submitted) {
            for (f in frames) {
                try { if (!f.isRecycled) f.recycle() } catch (_: Throwable) {}
            }
        }
    }

    private fun cancelScrollCapture() {
        scrollSessionToken++
        pendingScrollFinishToastResId = 0
        isScrollCapturing = false
        isScrollActive = false
        isConveyorGestureInFlight = false
        finishingScrollSessionToken = -1L
        hasCleanFinalScrollFrame = false
        conveyorFailureCount = 0
        isFrameCaptureInFlight = false
        activeConveyorStroke = null
        conveyorSegmentIndex = 0
        captureBottomBarView?.let { v ->
            try { windowManager?.removeViewImmediate(v) } catch (_: Exception) {}
            captureBottomBarView = null
        }
        val toRecycle: List<Bitmap>
        synchronized(scrollBitmapLock) {
            toRecycle = ArrayList(scrollBitmaps)
            scrollBitmaps.clear()
            scrollFrameDeltas.clear()
        }
        recycleScrollBitmapsSafely(toRecycle)
        Toast.makeText(this, getString(R.string.toast_scroll_cancelled), Toast.LENGTH_SHORT).show()
    }

    /**
     * Universal Scroll Detection that works across Dark Mode & Light Mode (WhatsApp, Settings,
     * Obsidian card UIs, Chrome, etc.):
     * - Bulk-reads pixel strips in 2 JNI calls total.
     * - Uses contrast-aware static check so dark card backgrounds never look static when text moved.
     * - Automatically selects the highest-texture anchor band (text/icons/borders) in [0.56H..0.78H]
     *   with fallback to [0.36H..0.58H] so blank card gaps never cause false zero shifts.
     */
    private var scrollScratchTop: IntArray? = null
    private var scrollScratchBottom: IntArray? = null

    private fun obtainScratchBuffer(existing: IntArray?, needed: Int): IntArray {
        return if (existing != null && existing.size >= needed) existing else IntArray(needed)
    }

    private fun releaseScrollScratchBuffers() {
        scrollScratchTop = null
        scrollScratchBottom = null
    }

    private fun findScrollAmount(topBmp: Bitmap, bottomBmp: Bitmap, maxSafeBottomY: Int = Int.MAX_VALUE): Int {
        if (topBmp.width != bottomBmp.width || topBmp.height != bottomBmp.height) return 0
        val width = topBmp.width
        val height = topBmp.height
        if (width < 20 || height < 200) return 0

        val effectiveBottomLimit = minOf(height, maxSafeBottomY).coerceAtLeast((height * 0.45f).toInt())
        val sampleL = (width * 0.15f).toInt()
        val sampleW = (width * 0.70f).toInt().coerceAtMost(width - sampleL).coerceAtLeast(8)

        val minY = (height * 0.14f).toInt().coerceAtLeast(0)
        val maxY = minOf((height * 0.78f).toInt(), effectiveBottomLimit).coerceAtMost(height)
        val stripH = (maxY - minY).coerceAtLeast(1)
        if (stripH < 100) return 0

        val needed = stripH * sampleW
        val topStrip = obtainScratchBuffer(scrollScratchTop, needed).also { scrollScratchTop = it }
        val bottomStrip = obtainScratchBuffer(scrollScratchBottom, needed).also { scrollScratchBottom = it }
        topBmp.getPixels(topStrip, 0, sampleW, sampleL, minY, sampleW, stripH)
        bottomBmp.getPixels(bottomStrip, 0, sampleW, sampleL, minY, sampleW, stripH)

        // 1. Dark-mode-safe static check: only return 0 when BOTH mean diff AND high-contrast pixel ratio are tiny
        val checkTop = (height * 0.24f).toInt().coerceAtLeast(minY)
        val checkBottom = (height * 0.68f).toInt().coerceAtMost(maxY)
        var bestStaticAvg = Long.MAX_VALUE
        var bestStaticChangedPermille = Long.MAX_VALUE
        for (dy in -8..8 step 4) {
            var diff = 0L
            var cnt = 0L
            var changed = 0L
            for (y in checkTop until checkBottom step 6) {
                val y2 = y + dy
                if (y in minY until maxY && y2 in minY until maxY) {
                    val off1 = (y - minY) * sampleW
                    val off2 = (y2 - minY) * sampleW
                    for (x in 0 until sampleW step 8) {
                        val p1 = topStrip[off1 + x]
                        val p2 = bottomStrip[off2 + x]
                        val pxDiff = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                            abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                            abs((p1 and 0xFF) - (p2 and 0xFF))
                        diff += pxDiff
                        if (pxDiff > 52) changed++
                        cnt++
                    }
                }
            }
            val safeCnt = cnt.coerceAtLeast(1L)
            val avg = diff / safeCnt
            val permille = (changed * 1000L) / safeCnt
            if (permille < bestStaticChangedPermille || (permille == bestStaticChangedPermille && avg < bestStaticAvg)) {
                bestStaticChangedPermille = permille
                bestStaticAvg = avg
            }
        }

        if (bestStaticAvg < 12L && bestStaticChangedPermille < 16L) {
            return 0
        }

        val blockH = (height * 0.075f).toInt().coerceIn(56, 136).coerceAtMost((stripH / 2).coerceAtLeast(24))
        val maxAllowedShift = (height * 0.62f).toInt()

        fun matchAnchorZone(zoneStartY: Int, zoneEndY: Int): Int {
            val startCandY = zoneStartY.coerceAtLeast(minY + 24)
            val endCandY = (zoneEndY - blockH).coerceAtMost(maxY - blockH)
            if (startCandY > endCandY) return 0

            // Pick the anchor band in topStrip with the richest text/icon/edge texture
            var refY = endCandY
            var bestEnergy = -1L
            var candRefY = startCandY
            while (candRefY <= endCandY) {
                var energy = 0L
                for (r in 2 until blockH step 4) {
                    val rowOff = (candRefY + r - minY) * sampleW
                    val prevRowOff = (candRefY + r - 2 - minY) * sampleW
                    for (x in 4 until sampleW step 8) {
                        val p = topStrip[rowOff + x]
                        val pLeft = topStrip[rowOff + x - 4]
                        val pUp = topStrip[prevRowOff + x]
                        energy += abs(((p shr 16) and 0xFF) - ((pLeft shr 16) and 0xFF)) +
                            abs(((p shr 8) and 0xFF) - ((pLeft shr 8) and 0xFF)) +
                            abs((p and 0xFF) - (pLeft and 0xFF)) +
                            abs(((p shr 16) and 0xFF) - ((pUp shr 16) and 0xFF)) +
                            abs(((p shr 8) and 0xFF) - ((pUp shr 8) and 0xFF)) +
                            abs((p and 0xFF) - (pUp and 0xFF))
                    }
                }
                if (energy > bestEnergy) {
                    bestEnergy = energy
                    refY = candRefY
                }
                candRefY += 14
            }

            val maxS = (refY - minY).coerceAtMost(maxAllowedShift)
            if (maxS <= 18) return 0

            // Pass 1 coarse search (step = 4 px) across real positive shifts [16..maxS]
            var bestS = 0
            var bestScore = Long.MAX_VALUE
            var s = 16
            while (s <= maxS) {
                val candY = refY - s
                if (candY >= minY && candY + blockH <= maxY) {
                    var score = 0L
                    for (r in 0 until blockH step 3) {
                        val off1 = (refY + r - minY) * sampleW
                        val off2 = (candY + r - minY) * sampleW
                        for (x in 0 until sampleW step 6) {
                            val p1 = topStrip[off1 + x]
                            val p2 = bottomStrip[off2 + x]
                            score += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                                abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                                abs((p1 and 0xFF) - (p2 and 0xFF))
                        }
                    }
                    if (score < bestScore) {
                        bestScore = score
                        bestS = s
                    }
                }
                s += 4
            }
            if (bestS <= 0) return 0

            // Pass 2 fine search (step = 1 px)
            val fineStart = (bestS - 5).coerceAtLeast(16)
            val fineEnd = (bestS + 5).coerceAtMost(maxS)
            var fineBestS = bestS
            var fineBestScore = Long.MAX_VALUE
            var fineBestSamples = 1L
            for (exactS in fineStart..fineEnd) {
                val candY = refY - exactS
                if (candY >= minY && candY + blockH <= maxY) {
                    var score = 0L
                    var sampleCount = 0L
                    for (r in 0 until blockH step 2) {
                        val off1 = (refY + r - minY) * sampleW
                        val off2 = (candY + r - minY) * sampleW
                        for (x in 0 until sampleW step 4) {
                            val p1 = topStrip[off1 + x]
                            val p2 = bottomStrip[off2 + x]
                            score += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                                abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                                abs((p1 and 0xFF) - (p2 and 0xFF))
                            sampleCount++
                        }
                    }
                    if (sampleCount > 0L && score < fineBestScore) {
                        fineBestScore = score
                        fineBestS = exactS
                        fineBestSamples = sampleCount
                    }
                }
            }

            // Compare against s = 0 score on the same anchor band so uniform vertical borders cannot fake a shift
            var zeroScore = 0L
            var zeroSamples = 0L
            for (r in 0 until blockH step 2) {
                val off = (refY + r - minY) * sampleW
                for (x in 0 until sampleW step 4) {
                    val p1 = topStrip[off + x]
                    val p2 = bottomStrip[off + x]
                    zeroScore += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                        abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                        abs((p1 and 0xFF) - (p2 and 0xFF))
                    zeroSamples++
                }
            }
            val avgDiff = fineBestScore / fineBestSamples.coerceAtLeast(1L)
            val zeroAvgDiff = zeroScore / zeroSamples.coerceAtLeast(1L)
            if (fineBestS <= 18) return 0
            return if (avgDiff < 44L && (avgDiff + 3L < zeroAvgDiff || zeroAvgDiff >= 20L)) fineBestS else 0
        }

        // Primary lower-viewport anchor (handles shifts up to ~56-62% of screen height)
        val primaryS = matchAnchorZone((height * 0.54f).toInt(), maxY)
        if (primaryS > 18) return primaryS

        // Secondary mid-viewport fallback (handles pages where lower area is blank whitespace)
        return matchAnchorZone((height * 0.34f).toInt(), (height * 0.56f).toInt().coerceAtMost(maxY))
    }

    /**
     * Finds the cleanest horizontal cut line near targetY in a single bulk pixel read.
     */
    private fun findCleanCutRow(bmp: Bitmap, targetY: Int, searchRadius: Int): Int {
        val width = bmp.width
        val height = bmp.height
        val startX = (width * 0.10f).toInt()
        val sampleW = (width * 0.80f).toInt().coerceAtMost(width - startX).coerceAtLeast(8)

        val minY = (targetY - searchRadius).coerceAtLeast(100)
        val maxY = (targetY + searchRadius).coerceAtMost(height - 100)
        if (minY > maxY) return targetY.coerceIn(0, (height - 1).coerceAtLeast(0))

        val bandH = maxY - minY + 1
        val bandPixels = IntArray(bandH * sampleW)
        bmp.getPixels(bandPixels, 0, sampleW, startX, minY, sampleW, bandH)

        var bestY = targetY
        var minVariance = Long.MAX_VALUE

        for (y in minY..maxY) {
            val rowOff = (y - minY) * sampleW
            var varRow = 0L
            for (x in 4 until sampleW step 4) {
                val p1 = bandPixels[rowOff + x - 4]
                val p2 = bandPixels[rowOff + x]
                varRow += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                          abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                          abs((p1 and 0xFF) - (p2 and 0xFF))
            }
            if (varRow < minVariance) {
                minVariance = varRow
                bestY = y
            }
        }
        return bestY
    }

    /**
     * Stitches captured frames into ONE continuous seamless long screenshot (computing deltas in a single pass),
     * guaranteeing the floating Stop pill can NEVER leak into intermediate slices or the bottom footer.
     */
    private fun stitchBitmaps(
        rawFrames: List<Bitmap>,
        precomputedDeltas: List<Int> = emptyList(),
        hasCleanLastFrame: Boolean = true,
        safeBarTopY: Int = Int.MAX_VALUE
    ): Bitmap {
        try {
            if (rawFrames.size <= 1) return rawFrames[0].copy(Bitmap.Config.ARGB_8888, true)

            val width = rawFrames[0].width
            val height = rawFrames[0].height
            val density = resources.displayMetrics.density
            // Clamp cutY strictly above the Stop bar (even in landscape!) so no intermediate slice ever touches it
            val clampedBarTopY = safeBarTopY.coerceIn((height * 0.40f).toInt(), height)
            val maxSafeCutY = (clampedBarTopY - (8 * density).toInt()).coerceIn((height * 0.38f).toInt(), height)
            val targetCutY = minOf((height * 0.70f).toInt(), maxSafeCutY)
            val maxStep = (targetCutY - 50).coerceAtLeast(50)

            val frames = mutableListOf<Bitmap>()
            val scrollAmounts = mutableListOf<Int>()
            frames.add(rawFrames[0])

            for (i in 1 until rawFrames.size) {
                val candidate = rawFrames[i]
                val isCleanFinal = (i == rawFrames.lastIndex && hasCleanLastFrame)
                val cachedDelta = precomputedDeltas.getOrNull(i) ?: -1
                val s = if (cachedDelta > 18 && frames.last() === rawFrames[i - 1]) {
                    cachedDelta
                } else {
                    findScrollAmount(frames.last(), candidate, clampedBarTopY)
                }
                if (s > 18) {
                    frames.add(candidate)
                    scrollAmounts.add(s.coerceIn(0, maxStep))
                } else if (isCleanFinal) {
                    if (frames.size > 1 && isSameScrollPosition(frames.last(), candidate)) {
                        frames[frames.lastIndex] = candidate
                    } else {
                        frames.add(candidate)
                        scrollAmounts.add(0)
                    }
                } else {
                    Log.w(TAG, "Skipping duplicate/unmatched intermediate frame $i (scroll=$s px)")
                }
            }

            if (frames.size <= 1) return frames[0].copy(Bitmap.Config.ARGB_8888, true)

            Log.w(TAG, "Scroll amounts (cached-delta pass): $scrollAmounts, hasCleanLastFrame=$hasCleanLastFrame")

            val cutY = findCleanCutRow(frames[0], targetCutY, (density * 28).toInt()).coerceAtMost(maxSafeCutY)
            val fullRemainderH = (height - cutY).coerceAtLeast(0)
            val maxStitchedHeight = 14000
            val maxMiddleBottom = (maxStitchedHeight - fullRemainderH).coerceAtLeast(cutY)

            // Precompute EXACT slice layout & final height BEFORE allocating Bitmap (avoids 60MB duplicate copy!)
            var plannedY = cutY
            var hitHeightCap = false
            var lastUsedFrameIndex = 0
            val plannedSlices = ArrayList<Triple<Int, Int, Int>>(frames.size)
            for (i in 1 until frames.size) {
                val s = scrollAmounts[i - 1]
                if (s <= 0) {
                    if (i == frames.lastIndex && !hitHeightCap) {
                        lastUsedFrameIndex = i
                    }
                    continue
                }
                val srcTop = (cutY - s).coerceAtLeast(0)
                val sliceH = cutY - srcTop
                if (plannedY + sliceH > maxMiddleBottom) {
                    hitHeightCap = true
                    break
                }
                plannedSlices.add(Triple(i, srcTop, sliceH))
                plannedY += sliceH
                lastUsedFrameIndex = i
            }

            val useFullCleanFooter = !hitHeightCap && hasCleanLastFrame
            val lastFrame = if (!hitHeightCap) frames.last() else frames[lastUsedFrameIndex]
            val footerSrcBottom = if (useFullCleanFooter) height else clampedBarTopY.coerceIn(cutY, height)
            val footerH = (footerSrcBottom - cutY).coerceAtLeast(0)
                .coerceAtMost((maxStitchedHeight - plannedY).coerceAtLeast(0))
            val exactFinalHeight = (plannedY + footerH).coerceIn(1, maxStitchedHeight)

            val stitched = try {
                Bitmap.createBitmap(width, exactFinalHeight, Bitmap.Config.ARGB_8888)
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "OOM creating stitched bitmap, falling back to RGB_565", e)
                try {
                    Bitmap.createBitmap(width, exactFinalHeight, Bitmap.Config.RGB_565)
                } catch (e2: OutOfMemoryError) {
                    Log.e(TAG, "Fatal OOM, returning first frame", e2)
                    return frames[0].copy(Bitmap.Config.ARGB_8888, true)
                }
            }
            val canvas = Canvas(stitched)

            // ── 1. Frame 0: Top Header + initial content up to cutY ──
            canvas.drawBitmap(
                frames[0],
                Rect(0, 0, width, cutY),
                Rect(0, 0, width, cutY),
                null
            )
            var curY = cutY

            // ── 2. Subsequent Frames: Append ONLY the newly scrolled content slice [cutY - S, cutY] ──
            for ((frameIdx, srcTop, sliceH) in plannedSlices) {
                canvas.drawBitmap(
                    frames[frameIdx],
                    Rect(0, srcTop, width, cutY),
                    Rect(0, curY, width, curY + sliceH),
                    null
                )
                curY += sliceH
            }

            // ── 3. Bottom Footer: Full clean footer when we have a clean final frame, otherwise crop strictly above Stop bar! ──
            if (footerH > 0 && curY + footerH <= exactFinalHeight) {
                canvas.drawBitmap(
                    lastFrame,
                    Rect(0, cutY, width, cutY + footerH),
                    Rect(0, curY, width, curY + footerH),
                    null
                )
                curY += footerH
            }

            Log.w(TAG, "Stitched complete (exact-fit): height=$exactFinalHeight curY=$curY useFullCleanFooter=$useFullCleanFooter")
            return stitched
        } finally {
            releaseScrollScratchBuffers()
        }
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
        isMediaProjectionPending = true
        setInteractiveWindowsRetrievalEnabled(true, autoDisableAfterMs = 2400L)
        var attempts = 0
        mediaProjectionWatcherRunnable?.let { handler.removeCallbacks(it) }
        val watcher = object : Runnable {
            override fun run() {
                if (!isMediaProjectionPending || attempts >= 24) {
                    isMediaProjectionPending = false
                    recomputeInteractiveWindowsState()
                    return
                }
                attempts++
                if (autoConfirmMediaProjectionDialog()) {
                    isMediaProjectionPending = false
                    recomputeInteractiveWindowsState()
                    Log.w(TAG, "⚡ Auto-confirmed MediaProjection dialog in attempt #$attempts")
                    return
                }
                val delayMs = if (attempts <= 8) 70L else 100L
                handler.postDelayed(this, delayMs)
            }
        }
        mediaProjectionWatcherRunnable = watcher
        handler.postDelayed(watcher, 50L)
    }

    private fun looksLikeMediaProjectionDialog(root: AccessibilityNodeInfo): Boolean {
        if (root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/screen_share_mode_spinner").isNotEmpty() ||
            root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/button_start").isNotEmpty()
        ) {
            return true
        }
        val cues = listOf(
            "Start recording", "Start casting", "Start now", "Share screen",
            "Entire screen", "A single app", "screen recording", "recording or casting",
            "بدء التسجيل", "مشاركة الشاشة", "الشاشة بأكملها", "كامل الشاشة", "تسجيل الشاشة"
        )
        for (cue in cues) {
            if (root.findAccessibilityNodeInfosByText(cue).isNotEmpty()) return true
        }
        return false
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

    // ===== 3-FINGER SWIPE DOWN DETECTOR via Zero-Overhead Passive TranGestureMonitor =====
    private val gestureStateLock = Any()
    @Volatile private var cachedMinSwipePx = 0f
    @Volatile private var cachedEarlyPilferPx = 0f
    private var motionPointerCount = 0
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

    private fun isTranssionDevice(): Boolean = DeviceCompatHelper.isTranssionDevice()

    private fun resolveTranTransactionCodes(): Boolean {
        if (cachedTranCodesResolved) {
            return txRegisterTranGestureMonitor > 0 &&
                txUnregisterTranGestureMonitor > 0 &&
                txTranPilferPointers > 0
        }
        // Skip private-API reflection completely on Samsung, Xiaomi, Pixel, Oppo, etc.
        if (!isTranssionDevice()) {
            cachedTranCodesResolved = true
            return false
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
        } catch (_: Throwable) {}

        // Fallback to verified Transsion/XOS raw codes ONLY on verified Transsion devices
        if (reg <= 0 || unreg <= 0 || pilfer <= 0) {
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
        val minFallbackPx = 5f * resources.displayMetrics.density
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
        // Back off if registration repeatedly failed so onAccessibilityEvent never spams Main Thread IPC
        if (tranRegisterFailureCount >= 3 ||
            (lastTranRegisterAttemptElapsed > 0L && nowElapsed - lastTranRegisterAttemptElapsed < 15_000L)
        ) {
            return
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
                        // Immediately write no-exception reply first so system_server is never delayed.
                        if ((flags and android.os.IBinder.FLAG_ONEWAY) == 0) {
                            reply?.writeNoException()
                        }
                        try {
                            data.enforceInterface(desc)
                            val event = data.readTypedObject(MotionEvent.CREATOR)
                            if (event != null) {
                                try {
                                    if (event.pointerCount == 3) {
                                        if (!isScrollCapturing) {
                                            handlePassiveMotionEvent(event)
                                        }
                                    } else {
                                        val hadPointers = synchronized(gestureStateLock) { motionPointerCount != 0 }
                                        if (hadPointers) {
                                            resetThreeFingerGestureState(
                                                preserveFallback = (event.actionMasked == MotionEvent.ACTION_CANCEL)
                                            )
                                        }
                                    }
                                } finally {
                                    event.recycle()
                                }
                            }
                        } catch (_: Throwable) {}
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
                            if (gestureType == 67108867 && !isInstaPayPaused && !isScrollCapturing) {
                                val shouldTrigger = synchronized(gestureStateLock) {
                                    val now = SystemClock.uptimeMillis()
                                    if (now - lastShotTime > COOLDOWN_MS) {
                                        lastShotTime = now
                                        true
                                    } else {
                                        false
                                    }
                                }
                                if (shouldTrigger) {
                                    handler.postAtFrontOfQueue { doScreenshot("3-Finger Native Slide") }
                                }
                            }
                        } catch (_: Throwable) {}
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
        } catch (_: Throwable) {}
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
                        (4.5f * resources.displayMetrics.density).also { cachedEarlyPilferPx = it }
                    }

                    // Stage 1A: Pre-slop pointer pilfering for 3-finger DOWN (screenshot) at 4.5dp
                    if (!motionPilfered && !isInstaPayPaused &&
                        dy0 >= earlyPilferPx && dy1 >= earlyPilferPx && dy2 >= earlyPilferPx &&
                        dy0 > dx0 && dy1 > dx1 && dy2 > dx2
                    ) {
                        motionPilfered = true
                        motionSwipeDirection = 1
                        eventsAfterPilfer = 0
                        shouldPilfer = true
                        shouldScheduleFallback = true
                    } else if (!motionPilfered && !isInstaPayPaused &&
                        ThreeFingerPreferences.smartLensSwipeUpEnabled &&
                        up0 >= earlyPilferPx && up1 >= earlyPilferPx && up2 >= earlyPilferPx &&
                        up0 > dx0 && up1 > dx1 && up2 > dx2
                    ) {
                        // Stage 1B: Pre-slop pointer pilfering for 3-finger UP (Smart Screen Lens)
                        motionPilfered = true
                        motionSwipeDirection = -1
                        eventsAfterPilfer = 0
                        shouldPilfer = true
                        shouldScheduleFallback = true
                    }

                    val minSwipePx = if (cachedMinSwipePx > 0f) {
                        cachedMinSwipePx
                    } else {
                        (10f * resources.displayMetrics.density).also { cachedMinSwipePx = it }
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
            handler.postDelayed(postPilferFallbackRunnable, 55L)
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
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val gestureId = gestureEvent.gestureId
                Log.w(TAG, "Multi-finger gesture detected: $gestureId")
                if (isScrollCapturing) return false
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
                        doScreenshot("3-Finger Gesture ($gestureId)")
                        return true
                    }
                }
            }
            super.onGesture(gestureEvent)
        } catch (t: Throwable) {
            Log.e(TAG, "onGesture(AccessibilityGestureEvent) failed", t)
            false
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    @Deprecated("Deprecated in Java", ReplaceWith("onGesture(gestureEvent)"))
    override fun onGesture(gestureId: Int): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (isScrollCapturing) return false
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
                        doScreenshot("3-Finger Gesture ($gestureId)")
                        return true
                    }
                }
            }
            super.onGesture(gestureId)
        } catch (t: Throwable) {
            Log.e(TAG, "onGesture(Int) failed", t)
            false
        }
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
        // Immediately stop any pending/repeating volume steps so the volume bar never sticks open during call record
        volumeChordDetector.cancelPendingWithoutClearingConsumed()
        val now = SystemClock.uptimeMillis()
        // If SmartCaller's confirmation card is already on screen, confirm it instead of opening a second card.
        if (isSmartCallerDialogPresent()) {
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

        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        callRecordRetryRunnable = null
        confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
        confirmDialogWatcherRunnable = null
        val token = ++callRecordAttemptToken

        // Native OEM two-way call recorder across all supported Android dialers
        userRequestedRecordTime = now
        setInteractiveWindowsRetrievalEnabled(true, autoDisableAfterMs = 3500L)
        Log.w(TAG, "📞 Triggering instant native dialer two-way call record (token=$token)")
        toggleInfinixRecordButton(attempt = 0, token = token, expandedMore = false)
    }

    private val callTimerRegex = Regex("""^\d{1,2}:\d{2}$""")

    private fun detectNodeRecordingActive(node: AccessibilityNodeInfo, text: String, desc: String): Boolean {
        val lowerText = text.trim().lowercase()
        val lowerDesc = desc.trim().lowercase()
        return node.isSelected ||
            node.isChecked ||
            callTimerRegex.matches(lowerText) ||
            lowerText.contains("stop") ||
            lowerText.contains("إيقاف") ||
            lowerDesc.contains("stop") ||
            lowerDesc.contains("إيقاف")
    }

    private fun onNativeSmartCallerRecordClicked(wasAlreadyRecording: Boolean, token: Long) {
        volumeChordDetector.cancelPendingWithoutClearingConsumed()
        callRecordRetryRunnable?.let { handler.removeCallbacks(it) }
        callRecordRetryRunnable = null
        isCallRecordingActive = !wasAlreadyRecording
        if (isCallRecordingActive) {
            secretHapticTick(2)
            startSmartCallerDialogWatcher(token, allowManualDialog = false)
            startCallEndWatcher()
            Log.w(TAG, "✅ Native dialer two-way recording clicked -> watching for auto-confirm")
        } else {
            userRequestedRecordTime = 0L
            confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
            confirmDialogWatcherRunnable = null
            callWatchRunnable?.let { handler.removeCallbacks(it) }
            callWatchRunnable = null
            recomputeInteractiveWindowsState()
            secretHapticTick(1)
            Log.w(TAG, "⏹️ Native dialer two-way recording STOPPED")
        }
    }

    /** Bounded 55ms watcher (max 10 checks = 550ms) only after clicking Record or seeing a dialer dialog event. */
    private fun startSmartCallerDialogWatcher(token: Long, allowManualDialog: Boolean = false) {
        if (!allowManualDialog && userRequestedRecordTime == 0L) return
        confirmDialogWatcherRunnable?.let { handler.removeCallbacks(it) }
        var checks = 0
        val maxChecks = if (allowManualDialog) 8 else 10
        val watcher = object : Runnable {
            override fun run() {
                if ((!allowManualDialog && (callRecordAttemptToken != token || userRequestedRecordTime == 0L)) ||
                    checks >= maxChecks
                ) {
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
                handler.postDelayed(this, 55L)
            }
        }
        confirmDialogWatcherRunnable = watcher
        handler.postDelayed(watcher, 45L)
    }

    private fun scheduleRecordRetry(attempt: Int, token: Long, expandedMore: Boolean, delayMs: Long = 60L) {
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
                DeviceCompatHelper.isInCallPackage(pkg) || pkg == "com.android.phone"
            } else {
                DeviceCompatHelper.isInCallPackage(pkg) ||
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

    @SuppressLint("MissingPermission")
    private fun showInCallScreenSafely() {
        val hasPhonePerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhonePerm) return
        try {
            val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            @Suppress("DEPRECATION")
            tm?.showInCallScreen(false)
        } catch (t: Throwable) {
            Log.e(TAG, "Error showing in-call screen", t)
        }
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
                if (attempt >= 10) {
                    userRequestedRecordTime = 0L
                    recomputeInteractiveWindowsState()
                    Log.w(TAG, "InCall UI did not surface after $attempt attempts — aborting cleanly")
                    return false
                }
                if (attempt == 0) {
                    Log.w(TAG, "InCall UI not visible -> bringing to front via TelecomManager.showInCallScreen")
                    showInCallScreenSafely()
                }
                scheduleRecordRetry(attempt + 1, token, expandedMore)
                return true
            }

            for (root in inCallRoots) {
                val rootPkgPrefix = root.packageName?.toString()?.takeIf { it.isNotEmpty() }?.let { "$it:" }

                // 1. Direct primary IDs filtered to this dialer's package (eliminates cross-OEM Binder IPC waste)
                val matchingPrimaryIds = if (rootPkgPrefix != null) {
                    DeviceCompatHelper.INCALL_RECORD_BUTTON_IDS.filter { it.startsWith(rootPkgPrefix) }
                } else {
                    DeviceCompatHelper.INCALL_RECORD_BUTTON_IDS
                }
                for (id in matchingPrimaryIds) {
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

                // 2. Label-verified grid slot IDs (only clicked when clearly labeled Record / Stop / Timer)
                val matchingSlotIds = if (rootPkgPrefix != null) {
                    DeviceCompatHelper.INCALL_LABEL_VERIFIED_SLOT_IDS.filter { it.startsWith(rootPkgPrefix) }
                } else {
                    DeviceCompatHelper.INCALL_LABEL_VERIFIED_SLOT_IDS
                }
                for (id in matchingSlotIds) {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (!node.isVisibleToUser) continue
                        val text = node.text?.toString() ?: ""
                        val desc = node.contentDescription?.toString() ?: ""
                        val combined = "$text $desc".lowercase()
                        val isTimer = isCallRecordingActive && callTimerRegex.matches(text.trim())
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

                // 3. Concise visible-node search inside the active dialer window
                if (findAndClickRecordNode(root, attempt, token, expandedMore)) {
                    return true
                }
            }

            if (attempt < 10) {
                scheduleRecordRetry(attempt + 1, token, expandedMore)
                return true
            }
            userRequestedRecordTime = 0L
            recomputeInteractiveWindowsState()
            Log.w(TAG, "Dialer record button not found after retries")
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
        return dispatchGesture(gesture, null, null)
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
            "إذنًا مسبقًا",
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
                "بدء التسجيل",
                "موافق",
                "حسنًا"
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
                // Run Telephony/Settings Binder IPC off the Main Thread to keep UI 100% jank-free
                val submitted = try {
                    if (!feedbackExecutor.isShutdown) {
                        feedbackExecutor.execute {
                            val active = CallRecorderManager.isCellularCallActive(this@ThreeFingerAccessibilityService)
                            handler.post {
                                if (!isCallRecordingActive) return@post
                                if (!active) {
                                    Log.w(TAG, "Cellular call ended -> clearing recording state")
                                    stopCallRecordingInternal()
                                } else {
                                    val intervalMs = if (callStateListenerRegistered) 1800L else 1000L
                                    handler.postDelayed(this, intervalMs)
                                }
                            }
                        }
                        true
                    } else false
                } catch (_: Throwable) {
                    false
                }
                if (!submitted) {
                    val intervalMs = if (callStateListenerRegistered) 1800L else 1000L
                    handler.postDelayed(this, intervalMs)
                }
            }
        }
        callWatchRunnable = watcher
        handler.postDelayed(watcher, if (callStateListenerRegistered) 1800L else 1000L)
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
                    vib.vibrate(VibrationEffect.createWaveform(timings, -1))
                } else {
                    vib.vibrate(VibrationEffect.createOneShot(140L, VibrationEffect.DEFAULT_AMPLITUDE))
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
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            wm.addView(regionView, regionParams)
            screenRecordRegionView = regionView
            screenRecordRegionParams = regionParams

            // 2. Floating Start / Full / Cancel Pill Bar
            val themedContext = createOverlayThemedContext()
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
                        val topSafeMargin = getTopSafeInsetPx(wm) + (10 * density).toInt()
                        val bottomZone = liveScreenH - bottomMargin - (92 * density)
                        val topZone = topSafeMargin + (76 * density)
                        if (rect.bottom > bottomZone && rect.top > topZone) {
                            barParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                            barParams.y = topSafeMargin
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
            ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL,
                handler,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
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
                            startForegroundService(serviceIntent)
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
    @SuppressLint("ClickableViewAccessibility", "RtlHardcoded")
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
                        // Always anchor to physical LEFT because getLocationOnScreen() returns distance from physical left edge (fixes Arabic RTL reversed drag!)
                        bp.gravity = Gravity.TOP or Gravity.LEFT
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

    private fun getTopSafeInsetPx(wm: WindowManager): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.statusBars() or
                            android.view.WindowInsets.Type.displayCutout()
                    ).top
            } else {
                val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
                if (resId > 0) resources.getDimensionPixelSize(resId) else (28 * resources.displayMetrics.density).toInt()
            }
        } catch (_: Exception) {
            (28 * resources.displayMetrics.density).toInt()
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
    @SuppressLint("RtlHardcoded")
    private fun repositionScreenRecordBarOnOrientationChange() {
        val barView = screenRecordBarView ?: return
        val bp = screenRecordBarParams ?: return
        val wm = windowManager ?: return
        handler.postDelayed({
            if (screenRecordBarView !== barView) return@postDelayed
            val horiz = bp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK
            if ((horiz == Gravity.LEFT || horiz == Gravity.START) &&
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
