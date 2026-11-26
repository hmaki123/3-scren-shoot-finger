package com.fasha.threefingershot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardware-Accelerated Region Screen Recorder with Internal Device Audio.
 * Runs in an isolated process (:recorder) with validated EGL/MediaCodec capabilities,
 * strict ordered EOS shutdown, and zero orphaned temporary files.
 */
class ScreenRecorderService : Service() {

    companion object {
        private const val TAG = "ScreenRecorderService"
        private const val NOTIFICATION_ID = 9035
        private const val CHANNEL_ID = "screen_recorder_active_v3"
        private const val MIN_FREE_STORAGE_BYTES = 100L * 1024L * 1024L
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val AUDIO_CHANNELS = 2
        private const val AUDIO_BYTES_PER_FRAME = AUDIO_CHANNELS * 2

        private const val STATE_IDLE = 0
        private const val STATE_RUNNING = 1
        private const val STATE_STOPPING = 2

        const val ACTION_START = "com.fasha.threefingershot.action.START_SCREEN_RECORD"
        const val ACTION_STOP = "com.fasha.threefingershot.action.STOP_SCREEN_RECORD"
        const val ACTION_CANCEL = "com.fasha.threefingershot.action.CANCEL_SCREEN_RECORD"
        const val ACTION_RECORDING_FINISHED = "com.fasha.threefingershot.action.SCREEN_RECORD_FINISHED"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_CROP_LEFT = "extra_crop_left"
        const val EXTRA_CROP_TOP = "extra_crop_top"
        const val EXTRA_CROP_RIGHT = "extra_crop_right"
        const val EXTRA_CROP_BOTTOM = "extra_crop_bottom"
        const val EXTRA_SCREEN_WIDTH = "extra_screen_width"
        const val EXTRA_SCREEN_HEIGHT = "extra_screen_height"
        const val EXTRA_DENSITY_DPI = "extra_density_dpi"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceState = AtomicInteger(STATE_IDLE)
    private val isGlRunning = AtomicBoolean(false)
    private val videoDrainStopRequested = AtomicBoolean(false)
    private val audioStopRequested = AtomicBoolean(false)
    @Volatile private var latestStartId = -1
    @Volatile private var stoppingStartId = -1
    @Volatile private var shutdownThread: Thread? = null

    private val displayResourceLock = Any()
    private var mediaProjection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var displayListener: DisplayManager.DisplayListener? = null
    private var tempOutputFile: File? = null

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    @Volatile private var videoEncoder: MediaCodec? = null
    @Volatile private var audioEncoder: MediaCodec? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null

    private val muxerLock = Object()
    @Volatile private var videoTrackIndex = -1
    @Volatile private var audioTrackIndex = -1
    @Volatile private var muxerStarted = false
    @Volatile private var hasAudioTrack = false
    @Volatile private var startNanoTime = 0L

    // Fractional crop bounds (0f..1f)
    private var normLeft = 0f
    private var normTop = 0f
    private var normRight = 1f
    private var normBottom = 1f
    private var currentScreenW = 1080
    private var currentScreenH = 2400
    private var currentDpi = 480
    private var encoderOutW = 1080
    private var encoderOutH = 1920

    // Viewport coordinates for letterboxing/pillarboxing to preserve exact aspect ratio on rotation
    @Volatile private var viewportX = 0
    @Volatile private var viewportY = 0
    @Volatile private var viewportW = 1080
    @Volatile private var viewportH = 1920

    // OpenGL ES 2.0 state (accessed exclusively on glThread)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderInputSurface: Surface? = null
    private var oesTextureId = -1
    private var surfaceTexture: SurfaceTexture? = null
    private var virtualDisplaySurface: Surface? = null
    private var glProgram = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uSTMatrixLoc = 0
    private val stMatrix = FloatArray(16)
    private lateinit var vertexBuffer: FloatBuffer
    private lateinit var texCoordBuffer: FloatBuffer
    @Volatile private var frameAvailable = false
    private var hasValidTextureFrame = false
    private var lastRenderNanoTime = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val curState = serviceState.get()
                if (curState != STATE_IDLE) {
                    // Already running or stopping: never overwrite stoppingStartId with a dropped start!
                    if (curState == STATE_STOPPING) {
                        // Satisfy startForegroundService() contract if needed without disturbing active shutdown
                        if (!startForegroundNotification()) {
                            tryStartForegroundForEarlyExit()
                        }
                        broadcastRecordingFinished()
                    }
                    return START_NOT_STICKY
                }

                // Enter foreground BEFORE validating params or early stopSelf() so startForegroundService()
                // on Android 12-16 never throws ForegroundServiceDidNotStartInTimeException.
                val fgStarted = startForegroundNotification()

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                val screenW = intent.getIntExtra(EXTRA_SCREEN_WIDTH, resources.displayMetrics.widthPixels)
                val screenH = intent.getIntExtra(EXTRA_SCREEN_HEIGHT, resources.displayMetrics.heightPixels)
                val dpi = intent.getIntExtra(EXTRA_DENSITY_DPI, resources.displayMetrics.densityDpi)

                if (resultCode != Activity.RESULT_OK || resultData == null || screenW < 64 || screenH < 64 || dpi <= 0) {
                    Log.e(TAG, "Invalid MediaProjection parameters (code=$resultCode, ${screenW}x${screenH}@$dpi)")
                    val satisfiedFg = fgStarted || tryStartForegroundForEarlyExit()
                    if (satisfiedFg) stopForegroundCompat()
                    notifyFinishedAndStopSelf(startId)
                    return START_NOT_STICKY
                }

                if (!fgStarted) {
                    Log.e(TAG, "Failed entering foreground MediaProjection state; aborting cleanly")
                    if (tryStartForegroundForEarlyExit()) {
                        stopForegroundCompat()
                    }
                    notifyFinishedAndStopSelf(startId)
                    return START_NOT_STICKY
                }

                if (!serviceState.compareAndSet(STATE_IDLE, STATE_RUNNING)) {
                    if (serviceState.get() == STATE_STOPPING) {
                        broadcastRecordingFinished()
                    }
                    return START_NOT_STICKY
                }
                latestStartId = startId

                val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: cacheDir
                cleanupOrphanedTempFiles(dir)
                if (!hasEnoughStorage(dir)) {
                    Log.e(TAG, "Insufficient storage space (<100MB) for screen recording")
                    mainHandler.post {
                        Toast.makeText(applicationContext, getString(R.string.toast_screen_rec_low_storage), Toast.LENGTH_LONG).show()
                    }
                    stopAndCleanup(saveToGallery = false, stopStartId = startId)
                    return START_NOT_STICKY
                }

                val cropL = intent.getIntExtra(EXTRA_CROP_LEFT, 0).coerceIn(0, screenW - 32)
                val cropT = intent.getIntExtra(EXTRA_CROP_TOP, 0).coerceIn(0, screenH - 32)
                val cropR = intent.getIntExtra(EXTRA_CROP_RIGHT, screenW).coerceIn(cropL + 32, screenW)
                val cropB = intent.getIntExtra(EXTRA_CROP_BOTTOM, screenH).coerceIn(cropT + 32, screenH)

                startScreenRecording(resultCode, resultData, screenW, screenH, dpi, cropL, cropT, cropR, cropB, dir)
            }
            ACTION_STOP -> {
                latestStartId = startId
                stopAndCleanup(saveToGallery = true, stopStartId = startId)
            }
            ACTION_CANCEL -> {
                latestStartId = startId
                stopAndCleanup(saveToGallery = false, stopStartId = startId)
            }
            else -> {
                if (serviceState.get() == STATE_IDLE) {
                    if (startForegroundNotification() || tryStartForegroundForEarlyExit()) {
                        stopForegroundCompat()
                    }
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun cleanupOrphanedTempFiles(dir: File) {
        try {
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
            dir.listFiles { _, name -> name.startsWith("SCREEN_REC_") && name.endsWith(".mp4") }?.forEach { file ->
                if (file.lastModified() < cutoff) {
                    try { file.delete() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun hasEnoughStorage(dir: File): Boolean {
        return try {
            dir.mkdirs()
            val stats = StatFs(dir.absolutePath)
            stats.availableBytes >= MIN_FREE_STORAGE_BYTES
        } catch (_: Exception) {
            true
        }
    }

    private fun broadcastRecordingFinished() {
        try {
            sendBroadcast(
                Intent(ACTION_RECORDING_FINISHED).setPackage(packageName),
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Exception) {}
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun notifyFinishedAndStopSelf(stopStartId: Int = -1) {
        broadcastRecordingFinished()
        if (stopStartId > 0) {
            stopSelf(stopStartId)
        } else {
            stopSelf()
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        try { nm?.deleteNotificationChannel("screen_recorder_silent_channel") } catch (_: Exception) {}
        try { nm?.deleteNotificationChannel("screen_recorder_silent_v2") } catch (_: Exception) {}
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_screen_rec_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm?.createNotificationChannel(channel)
    }

    private fun buildRecordingNotification(): Notification {
        val stopIntent = Intent(this, ScreenRecorderService::class.java).apply { action = ACTION_STOP }
        val cancelIntent = Intent(this, ScreenRecorderService::class.java).apply { action = ACTION_CANCEL }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopPending = PendingIntent.getService(this, 101, stopIntent, flags)
        val cancelPending = PendingIntent.getService(this, 102, cancelIntent, flags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_screen_rec_title))
            .setContentText(getString(R.string.notif_screen_rec_text))
            .setSmallIcon(R.drawable.ic_tile_screenshot)
            .addAction(0, getString(R.string.notif_screen_rec_stop), stopPending)
            .addAction(0, getString(R.string.notif_screen_rec_cancel), cancelPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .build()
    }

    private fun startForegroundNotification(): Boolean {
        val notification = buildRecordingNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground(MEDIA_PROJECTION) failed", t)
            false
        }
    }

    private fun tryStartForegroundForEarlyExit(): Boolean {
        return try {
            val notification = buildRecordingNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, 0)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveSupportedEncoderSize(encoder: MediaCodec, rawW: Int, rawH: Int): Pair<Int, Int> {
        var outW = ((rawW + 8) / 16 * 16).coerceAtLeast(160)
        var outH = ((rawH + 8) / 16 * 16).coerceAtLeast(160)
        try {
            val caps = encoder.codecInfo
                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                ?.videoCapabilities ?: return Pair(outW, outH)

            if (!caps.isSizeSupported(outW, outH)) {
                val maxW = caps.supportedWidths.upper
                val maxH = caps.supportedHeights.upper
                val minW = caps.supportedWidths.lower
                val minH = caps.supportedHeights.lower
                val scale = minOf(maxW.toFloat() / outW, maxH.toFloat() / outH, 1f)
                val safeMinW = minW.coerceAtLeast(160).coerceAtMost(maxW)
                val safeMinH = minH.coerceAtLeast(160).coerceAtMost(maxH)
                outW = (((outW * scale).toInt() / 16) * 16).coerceIn(safeMinW, maxW)
                outH = (((outH * scale).toInt() / 16) * 16).coerceIn(safeMinH, maxH)

                if (!caps.isSizeSupported(outW, outH)) {
                    // Fallback to safe 720p aspect-matched box (portrait 720x1280 or landscape 1280x720)
                    val boxW = if (rawW < rawH) 720f else 1280f
                    val boxH = if (rawW < rawH) 1280f else 720f
                    val safeScale = minOf(boxW / rawW, boxH / rawH, 1f)
                    outW = (((rawW * safeScale).toInt() / 16) * 16).coerceAtLeast(160)
                    outH = (((rawH * safeScale).toInt() / 16) * 16).coerceAtLeast(160)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "VideoCapabilities check skipped: ${e.message}")
        }
        return Pair(outW, outH)
    }

    private fun startScreenRecording(
        resultCode: Int,
        resultData: Intent,
        screenW: Int,
        screenH: Int,
        dpi: Int,
        cropL: Int,
        cropT: Int,
        cropR: Int,
        cropB: Int,
        dir: File
    ) {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, resultData) ?: run {
                Log.e(TAG, "getMediaProjection returned null")
                stopAndCleanup(saveToGallery = false)
                return
            }
            mediaProjection = projection

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (serviceState.get() == STATE_RUNNING) {
                        mainHandler.post { stopAndCleanup(saveToGallery = true) }
                    }
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (!isGlRunning.get() || width <= 0 || height <= 0) return
                    if (width != currentScreenW || height != currentScreenH) {
                        val orientationFlipped = (width > height) != (currentScreenW > currentScreenH)
                        currentScreenW = width
                        currentScreenH = height
                        glHandler?.post {
                            try {
                                reconfigureForOrientationOnGlThread(width, height, orientationFlipped)
                            } catch (e: Exception) {
                                Log.w(TAG, "onCapturedContentResize reconfigure warning: ${e.message}")
                            }
                        }
                    }
                }
            }, mainHandler)

            currentScreenW = screenW
            currentScreenH = screenH
            currentDpi = dpi
            normLeft = (cropL.toFloat() / screenW.toFloat()).coerceIn(0f, 1f)
            normTop = (cropT.toFloat() / screenH.toFloat()).coerceIn(0f, 1f)
            normRight = (cropR.toFloat() / screenW.toFloat()).coerceIn(0f, 1f)
            normBottom = (cropB.toFloat() / screenH.toFloat()).coerceIn(0f, 1f)

            val rawW = (cropR - cropL).coerceAtLeast(160)
            val rawH = (cropB - cropT).coerceAtLeast(160)

            val outFile = File(dir, "SCREEN_REC_${System.currentTimeMillis()}.mp4")
            tempOutputFile = outFile

            mediaMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false

            // 1. Configure Hardware H.264 Video Encoder with capability validation & fallback
            var vEncoder: MediaCodec? = null
            val outW: Int
            val outH: Int
            try {
                vEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val resolvedSize = resolveSupportedEncoderSize(vEncoder, rawW, rawH)
                outW = resolvedSize.first
                outH = resolvedSize.second
                encoderOutW = outW
                encoderOutH = outH

                try {
                    vEncoder.configure(createHardwareVideoFormat(outW, outH, includeRealtimeHints = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                } catch (e: Exception) {
                    Log.w(TAG, "Retrying video encoder configure without realtime hints: ${e.message}")
                    vEncoder.reset()
                    vEncoder.configure(createHardwareVideoFormat(outW, outH, includeRealtimeHints = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                encoderInputSurface = vEncoder.createInputSurface()
                vEncoder.start()
                videoEncoder = vEncoder
            } catch (e: Exception) {
                if (videoEncoder == null) {
                    try { vEncoder?.stop() } catch (_: Exception) {}
                    try { vEncoder?.release() } catch (_: Exception) {}
                }
                throw e
            }

            // 2. Configure Internal Device Audio (AudioPlaybackCaptureConfiguration)
            hasAudioTrack = setupInternalAudio(projection)

            startNanoTime = SystemClock.elapsedRealtimeNanos()
            isGlRunning.set(true)
            videoDrainStopRequested.set(false)
            audioStopRequested.set(false)

            // 3. Start Video Drain Thread inside isolated :recorder process
            videoDrainThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                drainVideoEncoder()
            }, "ScreenRecVideoDrain").apply { start() }

            // 4. Start Internal Audio Capture & Encode Thread
            if (hasAudioTrack) {
                audioThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    captureAndEncodeInternalAudio()
                }, "ScreenRecAudioThread").apply { start() }
            }

            // 5. Start OpenGL ES 2.0 Cropping Thread at DISPLAY priority
            val thread = HandlerThread("ScreenRecGLThread", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            glThread = thread
            val handler = Handler(thread.looper)
            glHandler = handler

            handler.post {
                try {
                    if (!isGlRunning.get()) {
                        releaseGlOnGlThread()
                        return@post
                    }
                    initGlAndCropper(
                        screenW = screenW,
                        screenH = screenH,
                        outW = outW,
                        outH = outH
                    )
                    val vd = projection.createVirtualDisplay(
                        "FashaRegionScreenRec",
                        screenW,
                        screenH,
                        dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        virtualDisplaySurface,
                        null,
                        handler
                    )
                    val attached = synchronized(displayResourceLock) {
                        if (isGlRunning.get()) {
                            virtualDisplay = vd
                            true
                        } else {
                            false
                        }
                    }
                    if (!attached) {
                        try { vd?.release() } catch (_: Exception) {}
                        releaseGlOnGlThread()
                        return@post
                    }
                    if (!registerDisplayOrientationListener(handler)) {
                        releaseVirtualDisplayLocked()
                        releaseGlOnGlThread()
                        return@post
                    }
                    handler.postDelayed(keepAliveFrameRunnable, 250L)
                    Log.w(TAG, "🎬 Region Screen Recording started (${outW}x${outH} @ 30fps, internalAudio=$hasAudioTrack)")
                } catch (e: Exception) {
                    Log.e(TAG, "GL init error", e)
                    unregisterDisplayOrientationListener()
                    releaseVirtualDisplayLocked()
                    releaseGlOnGlThread()
                    mainHandler.post { stopAndCleanup(saveToGallery = false) }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screen recording", e)
            stopAndCleanup(saveToGallery = false)
        }
    }

    private fun createHardwareVideoFormat(outW: Int, outH: Int, includeRealtimeHints: Boolean): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L)
            if (includeRealtimeHints) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, 30)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        }
    }

    private fun registerDisplayOrientationListener(glH: Handler): Boolean {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return isGlRunning.get()
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || !isGlRunning.get()) return
                val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
                val (newW, newH) = if (display != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val metrics = createDisplayContext(display).resources.displayMetrics
                        metrics.widthPixels to metrics.heightPixels
                    } catch (_: Exception) {
                        resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
                    }
                } else {
                    resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
                }
                if (newW > 0 && newH > 0 && (newW != currentScreenW || newH != currentScreenH)) {
                    val orientationFlipped = (newW > newH) != (currentScreenW > currentScreenH)
                    currentScreenW = newW
                    currentScreenH = newH
                    try {
                        reconfigureForOrientationOnGlThread(newW, newH, orientationFlipped)
                    } catch (e: Exception) {
                        Log.w(TAG, "reconfigureForOrientationOnGlThread warning: ${e.message}")
                    }
                }
            }
        }
        return synchronized(displayResourceLock) {
            if (!isGlRunning.get()) {
                false
            } else {
                displayListener = listener
                dm.registerDisplayListener(listener, glH)
                true
            }
        }
    }

    private fun unregisterDisplayOrientationListener() {
        val listenerToUnregister = synchronized(displayResourceLock) {
            val l = displayListener
            displayListener = null
            l
        }
        if (listenerToUnregister != null) {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            try { dm?.unregisterDisplayListener(listenerToUnregister) } catch (_: Exception) {}
        }
    }

    private fun releaseVirtualDisplayLocked() {
        val vd = synchronized(displayResourceLock) {
            val cur = virtualDisplay
            virtualDisplay = null
            cur
        }
        try { vd?.release() } catch (_: Exception) {}
    }

    private fun reconfigureForOrientationOnGlThread(newW: Int, newH: Int, orientationFlipped: Boolean) {
        try {
            surfaceTexture?.setDefaultBufferSize(newW, newH)
            virtualDisplay?.resize(newW, newH, currentDpi)
            updateTexCoordBufferForOrientation(newW, newH)
            if (hasValidTextureFrame) {
                drawCurrentTextureToEncoder(SystemClock.elapsedRealtimeNanos())
            }
            Log.w(TAG, "Screen rotated to ${newW}x${newH} (flipped=$orientationFlipped) - 1 continuous video preserved")
        } catch (e: Exception) {
            Log.w(TAG, "reconfigureForOrientationOnGlThread warning: ${e.message}")
        }
    }

    private fun updateTexCoordBufferForOrientation(curW: Int, curH: Int) {
        val cropW = ((normRight - normLeft) * curW).coerceAtLeast(16f)
        val cropH = ((normBottom - normTop) * curH).coerceAtLeast(16f)
        val contentAspect = cropW / cropH
        val canvasAspect = encoderOutW.toFloat() / encoderOutH.toFloat()

        if (contentAspect > canvasAspect + 0.015f) {
            val renderW = encoderOutW
            val renderH = ((encoderOutW / contentAspect).toInt() and 1.inv()).coerceIn(2, encoderOutH)
            viewportX = 0
            viewportY = (encoderOutH - renderH) / 2
            viewportW = renderW
            viewportH = renderH
        } else if (contentAspect < canvasAspect - 0.015f) {
            val renderH = encoderOutH
            val renderW = ((encoderOutH * contentAspect).toInt() and 1.inv()).coerceIn(2, encoderOutW)
            viewportX = (encoderOutW - renderW) / 2
            viewportY = 0
            viewportW = renderW
            viewportH = renderH
        } else {
            viewportX = 0
            viewportY = 0
            viewportW = encoderOutW
            viewportH = encoderOutH
        }

        val uLeft = normLeft
        val uRight = normRight
        val vTop = 1f - normTop
        val vBottom = 1f - normBottom

        val texCoords = floatArrayOf(
            uLeft,  vBottom,
            uRight, vBottom,
            uLeft,  vTop,
            uRight, vTop
        )
        texCoordBuffer.clear()
        texCoordBuffer.put(texCoords)
        texCoordBuffer.position(0)
    }

    @SuppressLint("MissingPermission")
    private fun setupInternalAudio(projection: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        var record: AudioRecord? = null
        var aEncoder: MediaCodec? = null
        return try {
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(AUDIO_SAMPLE_RATE, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)

            val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AUDIO_SAMPLE_RATE)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return false
            }

            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, AUDIO_CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            aEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aEncoder.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aEncoder.start()
            record.startRecording()

            audioRecord = record
            audioEncoder = aEncoder
            true
        } catch (e: Exception) {
            Log.w(TAG, "Internal audio capture unavailable, falling back to video-only: ${e.message}")
            try { aEncoder?.stop() } catch (_: Exception) {}
            try { aEncoder?.release() } catch (_: Exception) {}
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            false
        }
    }

    private val keepAliveFrameRunnable = object : Runnable {
        override fun run() {
            if (!isGlRunning.get()) return
            val nowNs = SystemClock.elapsedRealtimeNanos()
            // Only emit a lightweight 4fps heartbeat when the screen is completely static;
            // live motion still renders at full 30fps via SurfaceTexture.OnFrameAvailableListener.
            if (hasValidTextureFrame && !frameAvailable && (nowNs - lastRenderNanoTime) >= 250_000_000L) {
                drawCurrentTextureToEncoder(nowNs)
            }
            glHandler?.postDelayed(this, 250L)
        }
    }

    private fun initGlAndCropper(
        screenW: Int,
        screenH: Int,
        outW: Int,
        outH: Int
    ) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) {
            throw IllegalStateException("eglGetDisplay returned EGL_NO_DISPLAY")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw IllegalStateException("eglInitialize failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0 || configs[0] == null
        ) {
            throw IllegalStateException("eglChooseConfig failed")
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext === EGL14.EGL_NO_CONTEXT) {
            throw IllegalStateException("eglCreateContext failed")
        }

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderInputSurface, surfAttribs, 0)
        if (eglSurface === EGL14.EGL_NO_SURFACE) {
            throw IllegalStateException("eglCreateWindowSurface failed")
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw IllegalStateException("eglMakeCurrent failed")
        }

        val vertexShaderCode = """
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uSTMatrix * aTexCoord).xy;
            }
        """.trimIndent()

        val fragmentShaderCode = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vShader)
        GLES20.glAttachShader(prog, fShader)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("glLinkProgram failed: $log")
        }
        glProgram = prog
        aPositionLoc = GLES20.glGetAttribLocation(glProgram, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(glProgram, "aTexCoord")
        uSTMatrixLoc = GLES20.glGetUniformLocation(glProgram, "uSTMatrix")

        val vertices = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
        vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(vertices); position(0) }

        val uLeft = normLeft
        val uRight = normRight
        val vTop = 1f - normTop
        val vBottom = 1f - normBottom

        val texCoords = floatArrayOf(
            uLeft,  vBottom,
            uRight, vBottom,
            uLeft,  vTop,
            uRight, vTop
        )
        texCoordBuffer = ByteBuffer.allocateDirect(texCoords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(texCoords); position(0) }

        updateTexCoordBufferForOrientation(screenW, screenH)

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        surfaceTexture = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(screenW, screenH)
            setOnFrameAvailableListener({ st ->
                if (!isGlRunning.get()) return@setOnFrameAvailableListener
                frameAvailable = true
                onNewSurfaceFrameAvailable(st)
            }, glHandler)
        }
        virtualDisplaySurface = Surface(surfaceTexture)
        GLES20.glViewport(0, 0, outW, outH)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed ($type): $log")
        }
        return shader
    }

    private fun onNewSurfaceFrameAvailable(st: SurfaceTexture) {
        if (!frameAvailable) return
        frameAvailable = false
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            hasValidTextureFrame = true

            val nowNs = SystemClock.elapsedRealtimeNanos()
            if (nowNs - lastRenderNanoTime >= 31_000_000L) {
                drawCurrentTextureToEncoder(nowNs)
            }
        } catch (e: Exception) {
            Log.w(TAG, "onNewSurfaceFrameAvailable warning: ${e.message}")
        }
    }

    private fun drawCurrentTextureToEncoder(nowNs: Long) {
        if (eglDisplay === EGL14.EGL_NO_DISPLAY || eglSurface === EGL14.EGL_NO_SURFACE) return
        try {
            lastRenderNanoTime = nowNs

            GLES20.glViewport(0, 0, encoderOutW, encoderOutH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glViewport(viewportX, viewportY, viewportW, viewportH)
            GLES20.glUseProgram(glProgram)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aPositionLoc)
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

            texCoordBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aTexCoordLoc)
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

            GLES20.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            val ptsNs = (nowNs - startNanoTime).coerceAtLeast(0L)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (e: Exception) {
            Log.w(TAG, "drawCurrentTextureToEncoder warning: ${e.message}")
        }
    }

    private fun drainVideoEncoder() {
        val bufferInfo = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        var wroteFirstKeyframe = false
        var requestedSyncFrame = false

        while (!videoDrainStopRequested.get()) {
            try {
                val encoder = videoEncoder
                if (encoder == null) {
                    Thread.sleep(10L)
                    continue
                }
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (!muxerStarted && videoTrackIndex < 0) {
                                videoTrackIndex = mediaMuxer?.addTrack(encoder.outputFormat) ?: -1
                                checkStartMuxerLocked()
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val encodedData = encoder.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            synchronized(muxerLock) {
                                // Wait for audio track format up to 2000ms BEFORE releasing keyframe #0 (AAC prime frame emits format in ~15ms even on silence)
                                while (!muxerStarted && hasAudioTrack && audioTrackIndex < 0 && !videoDrainStopRequested.get()) {
                                    val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startNanoTime) / 1_000_000L
                                    if (elapsedMs >= 2000L) {
                                        hasAudioTrack = false
                                        // Shut down audio capture/encode immediately so it doesn't waste CPU encoding discarded AAC frames
                                        audioStopRequested.set(true)
                                        try { audioRecord?.stop() } catch (_: Exception) {}
                                        checkStartMuxerLocked()
                                        break
                                    }
                                    val remainingWaitMs = (2000L - elapsedMs).coerceIn(10L, 50L)
                                    try { muxerLock.wait(remainingWaitMs) } catch (_: Exception) {}
                                }
                                if (muxerStarted && videoTrackIndex >= 0) {
                                    val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    if (!wroteFirstKeyframe && !isKeyFrame) {
                                        if (!requestedSyncFrame) {
                                            requestedSyncFrame = true
                                            try {
                                                val params = Bundle().apply {
                                                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                                }
                                                encoder.setParameters(params)
                                            } catch (_: Exception) {}
                                        }
                                    } else {
                                        wroteFirstKeyframe = true
                                        // Preserve capture EGL PTS monotonically (prevents dequeue jitter)
                                        val capturePts = if (bufferInfo.presentationTimeUs > 0L) {
                                            bufferInfo.presentationTimeUs
                                        } else {
                                            (SystemClock.elapsedRealtimeNanos() - startNanoTime) / 1000L
                                        }
                                        val ptsUs = if (lastPtsUs < 0L) capturePts.coerceAtLeast(0L) else maxOf(lastPtsUs + 1_000L, capturePts)
                                        bufferInfo.presentationTimeUs = ptsUs
                                        lastPtsUs = ptsUs

                                        encodedData.position(bufferInfo.offset)
                                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                        mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                    }
                                }
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if (isEos) break
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "drainVideoEncoder loop exit: ${t.message}")
                break
            }
        }
    }

    private fun captureAndEncodeInternalAudio() {
        val record = audioRecord ?: return
        val encoder = audioEncoder ?: return
        val pcmBuf = ByteArray(4096)
        val outInfo = MediaCodec.BufferInfo()
        var totalFramesEncoded = 0L
        var audioBasePtsUs = -1L

        fun drainAudioOutput(endOfStream: Boolean) {
            var loops = 0
            while (loops < 64) {
                loops++
                val outIndex = encoder.dequeueOutputBuffer(outInfo, if (endOfStream) 5_000L else 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (!muxerStarted && audioTrackIndex < 0) {
                                audioTrackIndex = mediaMuxer?.addTrack(encoder.outputFormat) ?: -1
                                checkStartMuxerLocked()
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        val isEos = (outInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val outBuf = encoder.getOutputBuffer(outIndex)
                        if (outBuf != null && outInfo.size > 0 &&
                            (outInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            synchronized(muxerLock) {
                                if (muxerStarted && audioTrackIndex >= 0) {
                                    outBuf.position(outInfo.offset)
                                    outBuf.limit(outInfo.offset + outInfo.size)
                                    mediaMuxer?.writeSampleData(audioTrackIndex, outBuf, outInfo)
                                }
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if (isEos) break
                    }
                    else -> break
                }
            }
        }

        try {
            // Prime AAC encoder with one 2048-byte silence chunk so INFO_OUTPUT_FORMAT_CHANGED
            // fires immediately (~15ms) even when the phone starts completely silent!
            val primeIdx = encoder.dequeueInputBuffer(10_000L)
            if (primeIdx >= 0) {
                val primeBuf = encoder.getInputBuffer(primeIdx)
                if (primeBuf != null) {
                    primeBuf.clear()
                    val primeLen = minOf(2048, primeBuf.remaining())
                    primeBuf.put(pcmBuf, 0, primeLen)
                    encoder.queueInputBuffer(primeIdx, 0, primeLen, 0L, 0)
                    audioBasePtsUs = 0L
                    totalFramesEncoded += (primeLen / AUDIO_BYTES_PER_FRAME).coerceAtLeast(1)
                    drainAudioOutput(endOfStream = false)
                }
            }

            while (!audioStopRequested.get()) {
                val readBytes = record.read(pcmBuf, 0, pcmBuf.size)
                if (readBytes < 0) {
                    Log.w(TAG, "AudioRecord.read returned error=$readBytes; ending internal audio loop")
                    break
                }
                if (readBytes > 0) {
                    if (audioBasePtsUs < 0L) {
                        val chunkDurationUs = ((readBytes / AUDIO_BYTES_PER_FRAME) * 1_000_000L) / AUDIO_SAMPLE_RATE
                        val elapsedUs = ((SystemClock.elapsedRealtimeNanos() - startNanoTime) / 1000L).coerceAtLeast(0L)
                        audioBasePtsUs = (elapsedUs - chunkDurationUs).coerceAtLeast(0L)
                    }
                    var offset = 0
                    var retryDrained = false
                    while (offset < readBytes && !audioStopRequested.get()) {
                        val inIndex = encoder.dequeueInputBuffer(10_000L)
                        if (inIndex < 0) {
                            if (!retryDrained) {
                                retryDrained = true
                                drainAudioOutput(endOfStream = false)
                                continue
                            }
                            break
                        }
                        retryDrained = false
                        val inBuf = encoder.getInputBuffer(inIndex) ?: break
                        inBuf.clear()
                        val chunk = minOf(readBytes - offset, inBuf.remaining())
                        inBuf.put(pcmBuf, offset, chunk)
                        val ptsUs = audioBasePtsUs + (totalFramesEncoded * 1_000_000L) / AUDIO_SAMPLE_RATE
                        totalFramesEncoded += (chunk / AUDIO_BYTES_PER_FRAME).coerceAtLeast(1)
                        encoder.queueInputBuffer(inIndex, 0, chunk, ptsUs, 0)
                        offset += chunk
                    }
                }
                drainAudioOutput(endOfStream = false)
            }

            // Queue EOS cleanly and flush remaining AAC frames
            val eosInIdx = encoder.dequeueInputBuffer(10_000L)
            if (eosInIdx >= 0) {
                val base = if (audioBasePtsUs >= 0L) audioBasePtsUs else 0L
                val eosPtsUs = base + (totalFramesEncoded * 1_000_000L) / AUDIO_SAMPLE_RATE
                encoder.queueInputBuffer(eosInIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainAudioOutput(endOfStream = true)
        } catch (t: Throwable) {
            Log.w(TAG, "captureAndEncodeInternalAudio exit: ${t.message}")
        }
    }

    private fun checkStartMuxerLocked() {
        if (muxerStarted) return
        val videoReady = videoTrackIndex >= 0
        val audioReady = !hasAudioTrack || audioTrackIndex >= 0
        if (videoReady && audioReady) {
            try {
                mediaMuxer?.start()
                muxerStarted = true
                muxerLock.notifyAll()
                Log.w(TAG, "MediaMuxer started (videoTrack=$videoTrackIndex, audioTrack=$audioTrackIndex)")
            } catch (e: Exception) {
                Log.e(TAG, "MediaMuxer start failed", e)
            }
        }
    }

    private fun releaseGlOnGlThread() {
        try { virtualDisplaySurface?.release() } catch (_: Exception) {}
        virtualDisplaySurface = null
        try { surfaceTexture?.release() } catch (_: Exception) {}
        surfaceTexture = null
        if (oesTextureId >= 0) {
            try { GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0) } catch (_: Exception) {}
            oesTextureId = -1
        }
        if (glProgram != 0) {
            try { GLES20.glDeleteProgram(glProgram) } catch (_: Exception) {}
            glProgram = 0
        }
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            try { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) } catch (_: Exception) {}
            if (eglSurface !== EGL14.EGL_NO_SURFACE) {
                try { EGL14.eglDestroySurface(eglDisplay, eglSurface) } catch (_: Exception) {}
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                try { EGL14.eglDestroyContext(eglDisplay, eglContext) } catch (_: Exception) {}
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            try { EGL14.eglTerminate(eglDisplay) } catch (_: Exception) {}
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun stopAndCleanup(saveToGallery: Boolean, stopStartId: Int = -1) {
        if (!serviceState.compareAndSet(STATE_RUNNING, STATE_STOPPING)) {
            val curState = serviceState.get()
            if (curState == STATE_STOPPING && stopStartId > 0) {
                stoppingStartId = stopStartId
            } else if (curState == STATE_IDLE) {
                if (stopStartId > 0) {
                    stopSelf(stopStartId)
                } else {
                    stopSelf()
                }
            }
            return
        }
        stoppingStartId = if (stopStartId > 0) stopStartId else latestStartId
        isGlRunning.set(false)
        broadcastRecordingFinished()
        unregisterDisplayOrientationListener()

        val t = Thread({
            try {
                // 1. Stop GL producer first so no more frames hit the encoder surface
                glHandler?.removeCallbacksAndMessages(null)
                releaseVirtualDisplayLocked()

                glHandler?.post { releaseGlOnGlThread() }
                glThread?.quitSafely()
                try { glThread?.join(1000L) } catch (_: Exception) {}
                glThread = null
                glHandler = null

                // Re-check after GL thread terminates in case early stop raced with GL init
                unregisterDisplayOrientationListener()
                releaseVirtualDisplayLocked()

                // 2. Signal video EOS while videoDrainThread is STILL draining, then join until EOS
                try { videoEncoder?.signalEndOfInputStream() } catch (_: Exception) {}
                try { videoDrainThread?.join(2500L) } catch (_: Exception) {}
                videoDrainStopRequested.set(true)
                synchronized(muxerLock) { muxerLock.notifyAll() }
                try { videoDrainThread?.join(300L) } catch (_: Exception) {}
                videoDrainThread = null

                // 3. Unblock AudioRecord.read() FIRST by calling audioRecord.stop(), then join audioThread for EOS drain
                audioStopRequested.set(true)
                try { audioRecord?.stop() } catch (_: Exception) {}
                try { audioThread?.join(1500L) } catch (_: Exception) {}
                audioThread = null

                // 4. Release each native object inside its own isolated try/catch
                try { audioRecord?.release() } catch (_: Exception) {}
                audioRecord = null

                try { audioEncoder?.stop() } catch (_: Exception) {}
                try { audioEncoder?.release() } catch (_: Exception) {}
                audioEncoder = null

                try { videoEncoder?.stop() } catch (_: Exception) {}
                try { videoEncoder?.release() } catch (_: Exception) {}
                videoEncoder = null

                try { encoderInputSurface?.release() } catch (_: Exception) {}
                encoderInputSurface = null

                synchronized(muxerLock) {
                    if (muxerStarted) {
                        try { mediaMuxer?.stop() } catch (_: Exception) {}
                    }
                    try { mediaMuxer?.release() } catch (_: Exception) {}
                    mediaMuxer = null
                    muxerStarted = false
                }

                try { mediaProjection?.stop() } catch (_: Exception) {}
                mediaProjection = null

                // 5. Export to Gallery & delete temp file ONLY on successful export or explicit cancel/corrupt file
                val file = tempOutputFile
                tempOutputFile = null
                if (saveToGallery && file != null && file.exists() && file.length() > 1024L) {
                    val saved = saveVideoToGallery(file)
                    val toastMsg = if (saved) {
                        getString(R.string.toast_screen_rec_saved)
                    } else {
                        getString(R.string.toast_screen_rec_failed)
                    }
                    mainHandler.post {
                        Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    try { file?.delete() } catch (_: Exception) {}
                }
            } finally {
                if (shutdownThread === Thread.currentThread()) {
                    shutdownThread = null
                }
                // Transition to STATE_IDLE on Main Thread right alongside stopForeground + stopSelf(stoppingStartId)
                // so ACTION_STOP's startId is preserved separately from any dropped start, while any subsequent
                // ACTION_START (with startId > finalStopId) is never killed!
                mainHandler.post {
                    val finalStopId = if (stoppingStartId > 0) stoppingStartId else latestStartId
                    stoppingStartId = -1
                    serviceState.set(STATE_IDLE)
                    stopForegroundCompat()
                    if (finalStopId > 0) {
                        stopSelf(finalStopId)
                    } else {
                        stopSelf()
                    }
                }
            }
        }, "ScreenRecShutdown")
        shutdownThread = t
        t.start()
    }

    private fun saveVideoToGallery(sourceFile: File): Boolean {
        if (!DeviceCompatHelper.hasMediaStoreWritePermission(this)) {
            Log.w(TAG, "Missing WRITE_EXTERNAL_STORAGE on API 28; kept local backup at ${sourceFile.name}")
            return false
        }
        var uri: android.net.Uri? = null
        var exported = false
        try {
            val filename = "ScreenRecord_${System.currentTimeMillis()}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ScreenRecordings")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = contentResolver
            uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false

            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, 64 * 1024)
                }
                out.flush()
            } ?: throw IllegalStateException("openOutputStream returned null for $uri")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri = null
            exported = true
            Log.w(TAG, "✅ Saved cropped screen recording to Gallery: $filename")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving screen recording to gallery (kept local backup at ${sourceFile.name})", e)
            val orphanUri = uri
            if (orphanUri != null) {
                try { contentResolver.delete(orphanUri, null, null) } catch (_: Exception) {}
            }
            return false
        } finally {
            if (exported) {
                try { sourceFile.delete() } catch (_: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        if (serviceState.get() == STATE_RUNNING) {
            stopAndCleanup(saveToGallery = true)
        }
        val t = shutdownThread
        if (t != null && t.isAlive && Thread.currentThread() !== t) {
            try { t.join(2500L) } catch (_: InterruptedException) {}
        }
        super.onDestroy()
    }
}
