package com.fasha.threefingershot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SecretCameraService : Service() {

    companion object {
        private const val TAG = "SecretCameraService"
        private const val NOTIFICATION_ID = 9021
        private const val CHANNEL_ID = "secret_camera_silent_channel"
        private const val MIN_FREE_STORAGE_BYTES = 50L * 1024L * 1024L

        const val ACTION_START = "com.fasha.threefingershot.action.START_SECRET_RECORDING"
        const val ACTION_STOP = "com.fasha.threefingershot.action.STOP_SECRET_RECORDING"
        const val ACTION_CAMERA_STATE_CHANGED = "com.fasha.threefingershot.action.SECRET_CAMERA_STATE_CHANGED"
        const val EXTRA_IS_RECORDING = "is_recording"
        const val EXTRA_ALREADY_VIBRATED = "already_vibrated"
        const val PREFS_STATE = "secret_camera_state"
        const val KEY_IS_RECORDING = "is_recording"

        @Volatile var isRecording = false
            private set
        @Volatile var isSessionActive = false
            private set
        @Volatile var isRecorderRunning = false
            private set
        @Volatile private var preferredAudioSource: Int = MediaRecorder.AudioSource.MIC

        fun isMediaRecorderActivelyStarted(): Boolean = isRecorderRunning

        private data class CachedCameraConfig(
            val cameraId: String,
            val targetSize: Size,
            val sensorOrientation: Int,
            val lensFacing: Int,
            val supportsOis: Boolean,
            val supportsVideoStabilization: Boolean,
            val optimalFpsRange: Range<Int>?
        )

        private val configLock = Any()
        @Volatile private var cachedCameraConfig: CachedCameraConfig? = null

        fun isSessionOrRecordingActive(): Boolean = isSessionActive || isRecording

        fun prewarmCameraConfig(context: Context) {
            if (cachedCameraConfig != null) return
            synchronized(configLock) {
                if (cachedCameraConfig != null) return
                try {
                    val cameraManager = context.getSystemService(CAMERA_SERVICE) as? CameraManager ?: return
                    cachedCameraConfig = buildCameraConfigStatic(cameraManager)
                    cachedCameraConfig?.let { cfg ->
                        Log.d(TAG, "Prewarmed back camera config: id=${cfg.cameraId} ${cfg.targetSize.width}x${cfg.targetSize.height} ois=${cfg.supportsOis} eis=${cfg.supportsVideoStabilization}")
                    }
                } catch (_: Exception) {}
            }
        }

        private fun buildCameraConfigStatic(cameraManager: CameraManager): CachedCameraConfig? {
            val id = findBackCameraIdStatic(cameraManager) ?: return null
            val chars = cameraManager.getCameraCharacteristics(id)
            val targetSize = chooseOptimalVideoSizeStatic(chars)
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val lensFacing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val supportsOis = oisModes?.any { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON } == true
            val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            val supportsEis = eisModes?.any { it == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON } == true
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val optimalFps = chooseOptimalVideoFpsRangeStatic(fpsRanges)
            return CachedCameraConfig(
                cameraId = id,
                targetSize = targetSize,
                sensorOrientation = sensorOrientation,
                lensFacing = lensFacing,
                supportsOis = supportsOis,
                supportsVideoStabilization = supportsEis,
                optimalFpsRange = optimalFps
            )
        }

        private fun chooseOptimalVideoFpsRangeStatic(ranges: Array<Range<Int>>?): Range<Int>? {
            if (ranges.isNullOrEmpty()) return null
            // Prefer [15, 30] / [12, 30] / [14, 30] so indoor & evening videos stay bright without motion blur,
            // while still hitting locked 30fps in normal/daylight scenes!
            return ranges.filter { it.upper == 30 && it.lower in 12..20 }
                .minByOrNull { kotlin.math.abs(it.lower - 15) }
                ?: ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: ranges.filter { it.upper >= 24 }.maxByOrNull { it.upper }
        }

        private fun findBackCameraIdStatic(cameraManager: CameraManager): String? {
            try {
                for (id in cameraManager.cameraIdList) {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    val facing = chars.get(CameraCharacteristics.LENS_FACING)
                    if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                        return id
                    }
                }
            } catch (_: Exception) {}
            return try {
                cameraManager.cameraIdList.firstOrNull()
            } catch (_: Exception) {
                null
            }
        }

        private fun chooseOptimalVideoSizeStatic(chars: CameraCharacteristics): Size {
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(MediaRecorder::class.java) ?: emptyArray()
            val preferred = listOf(Size(1920, 1080), Size(1280, 720), Size(960, 540))
            for (pref in preferred) {
                if (sizes.contains(pref)) return pref
            }
            val sixteenNine = sizes.firstOrNull { s ->
                val ratio = s.width.toFloat() / s.height.toFloat()
                ratio in 1.70f..1.80f && s.width in 1280..1920
            }
            return sixteenNine ?: sizes.firstOrNull() ?: Size(1280, 720)
        }
    }

    private class PreparedCaptureTarget(
        val generation: Long,
        val outputFile: File?,
        val directPendingUri: Uri?,
        val directPfd: ParcelFileDescriptor?,
        val recorder: MediaRecorder,
        val recorderSurface: Surface,
        val previewImageReader: ImageReader,
        val previewSurface: Surface,
        @Volatile var adopted: Boolean = false,
        @Volatile var disposed: Boolean = false
    )

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var activeRecorderSurface: Surface? = null
    private var dummyPreviewReader: ImageReader? = null
    private var dummyPreviewSurface: Surface? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var prepExecutor: ExecutorService? = null
    @Volatile private var pendingPrepFuture: CompletableFuture<PreparedCaptureTarget?>? = null
    @Volatile private var activeExportThread: Thread? = null

    private var currentOutputFile: File? = null
    private var currentDirectPendingUri: Uri? = null
    private var currentDirectPfd: ParcelFileDescriptor? = null
    @Volatile private var latestDeviceOrientationDeg: Int = 0
    private var orientationSensorListener: SensorEventListener? = null
    @Volatile private var sessionActive = false
    @Volatile private var mediaRecorderStarted = false
    @Volatile private var forceVideoOnlyNextAttempt = false
    private val attemptGen = AtomicLong(0L)
    @Volatile private var sessionRequestStartMs = 0L
    private val attemptLock = Any()
    private val sessionSeq = AtomicLong(0L)
    @Volatile private var activeSessionId = 0L
    @Volatile private var resourcesSessionId = 0L
    @Volatile private var latestStartId = -1
    private var openAttempt = 0
    @Volatile private var retrySessionId = 0L
    private val retryOpenRunnable = Runnable {
        val targetSessionId = retrySessionId
        if (sessionActive && !mediaRecorderStarted && targetSessionId == activeSessionId) {
            attemptOpenAndRecord(targetSessionId)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startBackgroundThread()
        notifyRecordingState(false)

        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        try {
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fasha:SecretCameraWakeLock")?.apply {
                setReferenceCounted(false)
            }
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        latestStartId = startId
        Log.w(TAG, "onStartCommand action=$action startId=$startId isRecording=$isRecording sessionActive=$sessionActive")

        when (action) {
            ACTION_START -> {
                if (!sessionActive) {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        Log.e(TAG, "Missing CAMERA permission; aborting cleanly")
                        tryStartForegroundForEarlyExit()
                        notifyRecordingState(false)
                        stopForegroundCompat()
                        stopSelf(startId)
                        return START_NOT_STICKY
                    }
                    // Reset video-only flag BEFORE startForegroundNotification() so a fresh session tries
                    // CAMERA|MICROPHONE first, and any SecurityException fallback inside startForegroundNotification()
                    // setting forceVideoOnlyNextAttempt = true is preserved!
                    forceVideoOnlyNextAttempt = false
                    // Enter foreground IMMEDIATELY on valid CAMERA permission so startForegroundService()
                    // can NEVER throw ForegroundServiceDidNotStartInTimeException even if storage is low!
                    if (!startForegroundNotification()) {
                        Log.e(TAG, "startForeground failed for SecretCameraService; aborting cleanly")
                        cleanupAndStopService(activeSessionId, startId)
                        return START_NOT_STICKY
                    }
                    val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
                    if (!hasEnoughStorage(dir)) {
                        Log.e(TAG, "Insufficient storage space (<50MB) for camera recording")
                        notifyRecordingState(false)
                        stopForegroundCompat()
                        stopSelf(startId)
                        return START_NOT_STICKY
                    }

                    val mySessionId = sessionSeq.incrementAndGet()
                    activeSessionId = mySessionId
                    sessionRequestStartMs = SystemClock.uptimeMillis()
                    sessionActive = true
                    Companion.isSessionActive = true
                    mediaRecorderStarted = false
                    Companion.isRecorderRunning = false
                    openAttempt = 0
                    startFastGravityOrientationSample()
                    // Safety cap: 45-minute WakeLock & automatic clean stop so accidental pocket triggers never fill storage
                    val maxDurationMs = 45L * 60L * 1000L
                    try { wakeLock?.acquire(maxDurationMs + 60_000L) } catch (_: Exception) {}
                    backgroundHandler?.postDelayed({
                        if (sessionActive && activeSessionId == mySessionId) {
                            Log.w(TAG, "Max safety recording duration (45 min) reached -> stopping cleanly")
                            sessionActive = false
                            Companion.isSessionActive = false
                            stopRecording(mySessionId, startId)
                        }
                    }, maxDurationMs)
                    notifyRecordingState(true)
                    startRecording(mySessionId)
                }
            }
            ACTION_STOP -> {
                val alreadyVibrated = intent.getBooleanExtra(EXTRA_ALREADY_VIBRATED, false)
                val wasActive = sessionActive || isRecording || mediaRecorderStarted
                val stoppingSessionId = activeSessionId
                if (!wasActive) {
                    tryStartForegroundForEarlyExit()
                }
                sessionActive = false
                Companion.isSessionActive = false
                attemptGen.incrementAndGet()
                backgroundHandler?.removeCallbacks(retryOpenRunnable)
                if (wasActive && !alreadyVibrated) {
                    SecretVibrator.vibrate(this, started = false)
                }
                stopRecording(stoppingSessionId, startId)
            }
            else -> {
                if (!sessionActive && !isRecording) {
                    tryStartForegroundForEarlyExit()
                    cleanupAndStopService(activeSessionId, startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun cleanupOrphanedTempFiles(dir: File) {
        try {
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
            dir.listFiles { _, name -> name.startsWith("VID_SECRET_") && name.endsWith(".mp4") }?.forEach { file ->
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

    private fun startBackgroundThread() {
        if (backgroundThread == null) {
            backgroundThread = HandlerThread("SecretCameraThread").apply {
                start()
                backgroundHandler = Handler(looper)
            }
        }
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join(1000)
            backgroundThread = null
            backgroundHandler = null
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            try { nm?.deleteNotificationChannel("secret_camera_channel") } catch (_: Exception) {}
            val channel = NotificationChannel(
                CHANNEL_ID,
                "System Service",
                NotificationManager.IMPORTANCE_NONE
            ).apply {
                description = "Background task helper"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm?.createNotificationChannel(channel)
        }
    }

    private fun notifyRecordingState(active: Boolean) {
        isRecording = active
        try {
            ThreeFingerAccessibilityService.instance?.onSecretCameraStateSync(active)
        } catch (_: Exception) {}
        try {
            getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IS_RECORDING, active)
                .apply()
        } catch (_: Exception) {}
        try {
            sendBroadcast(
                Intent(ACTION_CAMERA_STATE_CHANGED).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_IS_RECORDING, active)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Exception) {}
    }

    private fun startForegroundNotification(): Boolean {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("")
            .setContentText("")
            .setSmallIcon(R.drawable.ic_notif_transparent)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .build()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasAudio = !forceVideoOnlyNextAttempt &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (hasAudio) {
                    try {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        )
                    } catch (se: SecurityException) {
                        // Android 14/15 may block background microphone FGS while permitting camera FGS -> degrade cleanly to video-only!
                        Log.w(TAG, "Microphone FGS denied; falling back to CAMERA-only FGS: ${se.message}")
                        forceVideoOnlyNextAttempt = true
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                        )
                    }
                } else {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    )
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed for SecretCameraService", e)
            false
        }
    }

    private fun tryStartForegroundForEarlyExit() {
        try {
            val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("")
                .setContentText("")
                .setSmallIcon(R.drawable.ic_notif_transparent)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                when {
                    hasCamera -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                    hasAudio -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    else -> return
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {}
    }

    private fun stopForegroundAndSelfIfCurrent(expectedSessionId: Long, stopStartId: Int = -1) {
        if (activeSessionId != expectedSessionId || sessionActive) return
        stopForegroundCompat()
        if (stopStartId > 0) {
            stopSelf(stopStartId)
        } else if (latestStartId > 0) {
            stopSelf(latestStartId)
        } else {
            stopSelf()
        }
    }

    private fun cleanupAndStopService(
        expectedSessionId: Long = activeSessionId,
        stopStartId: Int = -1
    ) {
        val bg = backgroundHandler
        if (bg != null && Thread.currentThread() !== backgroundThread) {
            bg.post {
                if (activeSessionId == expectedSessionId) {
                    cleanup(expectedSessionId)
                    stopForegroundAndSelfIfCurrent(expectedSessionId, stopStartId)
                }
            }
        } else {
            if (activeSessionId == expectedSessionId) {
                cleanup(expectedSessionId)
                stopForegroundAndSelfIfCurrent(expectedSessionId, stopStartId)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(mySessionId: Long) {
        backgroundHandler?.post {
            attemptOpenAndRecord(mySessionId)
        }
    }

    private fun ensurePrepExecutor(): ExecutorService {
        return prepExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "SecretRecorderPrep").apply { isDaemon = true }
        }.also { prepExecutor = it }
    }

    private fun startFastGravityOrientationSample() {
        stopGravityOrientationSample()
        try {
            val sm = getSystemService(SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val v = event?.values ?: return
                    if (v.size < 3) return
                    // Exact AOSP OrientationEventListener math: maps gravity vector to 0 / 90 / 180 / 270 degrees
                    val x = -v[0]
                    val y = -v[1]
                    val z = -v[2]
                    val mag = x * x + y * y
                    if (mag * 4f >= z * z) {
                        val angle = Math.atan2((-y).toDouble(), x.toDouble()) * 57.29577957855
                        var orientation = 90 - Math.round(angle).toInt()
                        while (orientation >= 360) orientation -= 360
                        while (orientation < 0) orientation += 360
                        latestDeviceOrientationDeg = ((orientation + 45) / 90 * 90) % 360
                    }
                    stopGravityOrientationSample()
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            orientationSensorListener = listener
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, backgroundHandler)
        } catch (_: Exception) {}
    }

    private fun stopGravityOrientationSample() {
        val listener = orientationSensorListener ?: return
        orientationSensorListener = null
        try {
            val sm = getSystemService(SENSOR_SERVICE) as? SensorManager
            sm?.unregisterListener(listener)
        } catch (_: Exception) {}
    }

    private fun computeOutputOrientationHint(config: CachedCameraConfig): Int {
        val dev = latestDeviceOrientationDeg
        return if (config.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            val mirrored = (config.sensorOrientation + dev) % 360
            (360 - mirrored) % 360
        } else {
            (config.sensorOrientation + dev) % 360
        }
    }

    private fun disposePreparedTarget(target: PreparedCaptureTarget?) {
        if (target == null) return
        synchronized(target) {
            if (target.disposed) return
            target.disposed = true
        }
        try { target.recorder.reset() } catch (_: Exception) {}
        try { target.recorder.release() } catch (_: Exception) {}
        try { target.recorderSurface.release() } catch (_: Exception) {}
        try { target.previewSurface.release() } catch (_: Exception) {}
        try { target.previewImageReader.close() } catch (_: Exception) {}
        try { target.directPfd?.close() } catch (_: Exception) {}
        if (target.directPendingUri != null) {
            try { contentResolver.delete(target.directPendingUri, null, null) } catch (_: Exception) {}
        }
        if (target.outputFile != null && target.outputFile.exists() && target.outputFile.length() == 0L) {
            try { target.outputFile.delete() } catch (_: Exception) {}
        }
    }

    private fun disposePendingPrepFuture() {
        val future = synchronized(attemptLock) {
            val f = pendingPrepFuture
            pendingPrepFuture = null
            f
        } ?: return
        if (future.isDone) {
            val target = try { future.getNow(null) } catch (_: Exception) { null }
            if (target != null) {
                val shouldDispose = synchronized(attemptLock) { !target.adopted }
                if (shouldDispose) {
                    disposePreparedTarget(target)
                }
            }
        } else {
            future.complete(null)
        }
    }

    private fun resolveBackCameraConfig(cameraManager: CameraManager): CachedCameraConfig? {
        cachedCameraConfig?.let { return it }
        synchronized(configLock) {
            cachedCameraConfig?.let { return it }
            return buildCameraConfigStatic(cameraManager)?.also { cachedCameraConfig = it }
        }
    }

    @SuppressLint("MissingPermission")
    private fun attemptOpenAndRecord(mySessionId: Long) {
        if (!sessionActive || activeSessionId != mySessionId) return
        releaseAttemptResourcesOnly()
        resourcesSessionId = mySessionId
        try {
            val cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
            val config = resolveBackCameraConfig(cameraManager)
            if (config == null) {
                Log.e(TAG, "No back camera found")
                cleanupAndStopService(mySessionId)
                return
            }

            val myGen = attemptGen.incrementAndGet()
            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            val outFile = File(dir, "VID_SECRET_${System.currentTimeMillis()}_${myGen}.mp4")

            Log.w(TAG, "Camera open attempt #${openAttempt + 1} (elapsed=${SystemClock.uptimeMillis() - sessionRequestStartMs}ms): id=${config.cameraId} ${config.targetSize.width}x${config.targetSize.height}")

            // Parallelize MediaRecorder.prepare() + draining preview ImageReader concurrently with HAL openCamera()
            // Write directly to local app-scoped file (0.2ms open, ZERO slow MediaProvider/FUSE IPC during camera startup!)
            val prepFuture = CompletableFuture<PreparedCaptureTarget?>()
            disposePendingPrepFuture()
            synchronized(attemptLock) {
                pendingPrepFuture = prepFuture
            }
            ensurePrepExecutor().execute {
                var recorder: MediaRecorder? = null
                var reader: ImageReader? = null
                var recorderSurface: Surface? = null
                var previewSurface: Surface? = null
                var completedTarget: PreparedCaptureTarget? = null
                try {
                    if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                        return@execute
                    }
                    val orientationHint = computeOutputOrientationHint(config)
                    val maxSafeBytes = try {
                        (StatFs(dir.absolutePath).availableBytes - 40L * 1024L * 1024L).coerceAtLeast(30L * 1024L * 1024L)
                    } catch (_: Exception) { 0L }

                    recorder = createConfiguredMediaRecorder(
                        size = config.targetSize,
                        orientationHint = orientationHint,
                        directUri = null,
                        initialPfd = null,
                        fallbackFile = outFile,
                        maxSafeBytes = maxSafeBytes,
                        mySessionId = mySessionId,
                        updateDirectPfd = {}
                    )
                    if (recorder == null) {
                        try { outFile.delete() } catch (_: Exception) {}
                        return@execute
                    }
                    // Tiny draining ImageReader keeps MTK/Transsion HAL preview pipeline happy with ZERO BufferQueue stall!
                    reader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                        setOnImageAvailableListener({ r ->
                            try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                        }, backgroundHandler)
                    }
                    recorderSurface = recorder.surface
                    previewSurface = reader.surface
                    val target = PreparedCaptureTarget(
                        generation = myGen,
                        outputFile = outFile,
                        directPendingUri = null,
                        directPfd = null,
                        recorder = recorder,
                        recorderSurface = recorderSurface,
                        previewImageReader = reader,
                        previewSurface = previewSurface
                    )
                    val shouldDispose = synchronized(attemptLock) {
                        !sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()
                    }
                    if (shouldDispose) {
                        disposePreparedTarget(target)
                    } else {
                        completedTarget = target
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Parallel recorder prep failed", t)
                    try { previewSurface?.release() } catch (_: Exception) {}
                    try { reader?.close() } catch (_: Exception) {}
                    try { recorderSurface?.release() } catch (_: Exception) {}
                    try { recorder?.reset() } catch (_: Exception) {}
                    try { recorder?.release() } catch (_: Exception) {}
                    if (outFile.exists() && outFile.length() == 0L) {
                        try { outFile.delete() } catch (_: Exception) {}
                    }
                } finally {
                    if (!prepFuture.isDone) {
                        prepFuture.complete(completedTarget)
                    } else if (completedTarget != null) {
                        disposePreparedTarget(completedTarget)
                    }
                }
            }

            // Always ensure an unadopted future result is disposed even on timeout or early cancellation
            prepFuture.whenComplete { t, _ ->
                if (t != null) {
                    val mustDispose = synchronized(attemptLock) {
                        !t.adopted && (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get())
                    }
                    if (mustDispose) {
                        disposePreparedTarget(t)
                    }
                }
            }

            cameraManager.openCamera(config.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    Log.w(TAG, "Camera onOpened in ${SystemClock.uptimeMillis() - sessionRequestStartMs}ms")
                    if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                        Log.w(TAG, "Recording stopped/superseded before camera opened; closing immediately")
                        try { camera.close() } catch (_: Exception) {}
                        return
                    }

                    val prepared = try {
                        prepFuture.get(3000L, TimeUnit.MILLISECONDS)
                    } catch (e: Exception) {
                        Log.e(TAG, "Parallel recorder prep failed/timed out", e)
                        attemptGen.incrementAndGet()
                        null
                    }
                    if (prepared == null) {
                        try { camera.close() } catch (_: Exception) {}
                        if (sessionActive && activeSessionId == mySessionId) {
                            if (!SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted) ||
                                !scheduleRetryAttempt(mySessionId, "prep_failed")
                            ) {
                                cleanupAndStopService(mySessionId)
                            }
                        }
                        return
                    }

                    val adoptedOk = synchronized(attemptLock) {
                        if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                            false
                        } else {
                            prepared.adopted = true
                            if (pendingPrepFuture === prepFuture) {
                                pendingPrepFuture = null
                            }
                            cameraDevice = camera
                            currentOutputFile = prepared.outputFile
                            currentDirectPendingUri = prepared.directPendingUri
                            currentDirectPfd = prepared.directPfd
                            mediaRecorder = prepared.recorder
                            activeRecorderSurface = prepared.recorderSurface
                            dummyPreviewReader = prepared.previewImageReader
                            dummyPreviewSurface = prepared.previewSurface
                            true
                        }
                    }
                    if (!adoptedOk) {
                        try { camera.close() } catch (_: Exception) {}
                        disposePreparedTarget(prepared)
                        return
                    }

                    createRecordSession(camera, config, mySessionId, myGen, prepared.recorderSurface, prepared.previewSurface)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "Camera disconnected (started=$mediaRecorderStarted)")
                    try { camera.close() } catch (_: Exception) {}
                    if (activeSessionId != mySessionId) return
                    attemptGen.incrementAndGet()
                    if (cameraDevice === camera) cameraDevice = null
                    if (mediaRecorderStarted) {
                        stopRecording(mySessionId)
                    } else if (!scheduleStateRetry(mySessionId, SecretCameraRetryPolicy.DISCONNECTED_BEFORE_START)) {
                        cleanupAndStopService(mySessionId)
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera open error: $error (attempt=${openAttempt + 1}, started=$mediaRecorderStarted)")
                    try { camera.close() } catch (_: Exception) {}
                    if (activeSessionId != mySessionId) return
                    attemptGen.incrementAndGet()
                    if (cameraDevice === camera) cameraDevice = null
                    if (mediaRecorderStarted) {
                        stopRecording(mySessionId)
                    } else if (!scheduleStateRetry(mySessionId, error)) {
                        cleanupAndStopService(mySessionId)
                    }
                }
            }, backgroundHandler)
        } catch (cae: CameraAccessException) {
            if (activeSessionId != mySessionId) return
            attemptGen.incrementAndGet()
            Log.e(TAG, "CameraAccessException reason=${cae.reason} (attempt=${openAttempt + 1})", cae)
            if (sessionActive &&
                SecretCameraRetryPolicy.shouldRetryAccessException(
                    attempt = openAttempt,
                    sessionActive = sessionActive,
                    alreadyStarted = mediaRecorderStarted,
                    reason = cae.reason
                )
            ) {
                scheduleRetryAttempt(mySessionId, "access:${cae.reason}")
            } else {
                cleanupAndStopService(mySessionId)
            }
        } catch (e: Exception) {
            if (activeSessionId != mySessionId) return
            attemptGen.incrementAndGet()
            Log.e(TAG, "Error starting secret camera recording", e)
            cleanupAndStopService(mySessionId)
        }
    }

    private fun scheduleStateRetry(mySessionId: Long, errorCode: Int): Boolean {
        if (activeSessionId != mySessionId ||
            !SecretCameraRetryPolicy.shouldRetryStateFailure(
                attempt = openAttempt,
                sessionActive = sessionActive,
                alreadyStarted = mediaRecorderStarted,
                errorCode = errorCode
            )
        ) {
            return false
        }
        return scheduleRetryAttempt(mySessionId, "state:$errorCode")
    }

    private fun scheduleRetryAttempt(mySessionId: Long, reason: String): Boolean {
        if (activeSessionId != mySessionId) return false
        val bg = backgroundHandler ?: return false
        releaseAttemptResourcesOnly()
        openAttempt++
        retrySessionId = mySessionId
        Log.w(TAG, "Camera temporarily busy ($reason) -> retrying #$openAttempt in ${SecretCameraRetryPolicy.RETRY_DELAY_MS}ms")
        bg.removeCallbacks(retryOpenRunnable)
        bg.postDelayed(retryOpenRunnable, SecretCameraRetryPolicy.RETRY_DELAY_MS)
        return true
    }

    private fun attachRecorderListeners(recorder: MediaRecorder, mySessionId: Long) {
        recorder.setOnErrorListener { _, what, extra ->
            Log.e(TAG, "MediaRecorder error what=$what extra=$extra -> stopping cleanly")
            stopRecording(mySessionId)
        }
        recorder.setOnInfoListener { _, what, extra ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
            ) {
                Log.w(TAG, "MediaRecorder limit reached ($what/$extra) -> stopping & saving")
                stopRecording(mySessionId)
            }
        }
    }

    private fun computeTargetVideoBitrate(size: Size): Int {
        val pixels = size.width.toLong() * size.height.toLong()
        return when {
            pixels >= 1920L * 1080L -> 10_000_000 // Crisp 10 Mbps for 1080p30 (eliminates motion macroblocking!)
            pixels >= 1280L * 720L -> 6_000_000   // Crisp 6 Mbps for 720p30
            else -> 3_800_000
        }
    }

    private fun createConfiguredMediaRecorder(
        size: Size,
        orientationHint: Int,
        directUri: Uri?,
        initialPfd: ParcelFileDescriptor?,
        fallbackFile: File?,
        maxSafeBytes: Long,
        mySessionId: Long,
        updateDirectPfd: (ParcelFileDescriptor?) -> Unit
    ): MediaRecorder? {
        val hasAudio = !forceVideoOnlyNextAttempt &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val targetBitrate = computeTargetVideoBitrate(size)
        var activePfd = initialPfd

        fun bindOutputTarget(rec: MediaRecorder, reopenDirectIfNeeded: Boolean) {
            if (directUri != null) {
                if (reopenDirectIfNeeded || activePfd == null) {
                    try { activePfd?.close() } catch (_: Exception) {}
                    activePfd = contentResolver.openFileDescriptor(directUri, "rwt")
                    updateDirectPfd(activePfd)
                }
                val pfd = activePfd ?: throw IllegalStateException("Direct MediaStore PFD unavailable")
                rec.setOutputFile(pfd.fileDescriptor)
            } else if (fallbackFile != null) {
                rec.setOutputFile(fallbackFile.absolutePath)
            } else {
                throw IllegalStateException("No output target available")
            }
            if (maxSafeBytes > 0L) {
                try { rec.setMaxFileSize(maxSafeBytes) } catch (_: Exception) {}
            }
        }

        var usedFirstPfd = false
        if (hasAudio) {
            val orderedSources = if (preferredAudioSource == MediaRecorder.AudioSource.CAMCORDER) {
                listOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)
            } else {
                listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.CAMCORDER)
            }
            for (audioSrc in orderedSources) {
                var rec: MediaRecorder? = null
                try {
                    val reopen = usedFirstPfd
                    usedFirstPfd = true
                    rec = initRecorderInstance().apply {
                        setAudioSource(audioSrc)
                        setVideoSource(MediaRecorder.VideoSource.SURFACE)
                        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                        setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                        setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                        setVideoSize(size.width, size.height)
                        setVideoFrameRate(30)
                        setVideoEncodingBitRate(targetBitrate)
                        setAudioEncodingBitRate(128_000)
                        setAudioSamplingRate(44100)
                        setOrientationHint(orientationHint)
                        bindOutputTarget(this, reopenDirectIfNeeded = reopen)
                        attachRecorderListeners(this, mySessionId)
                        prepare()
                    }
                    preferredAudioSource = audioSrc
                    Log.w(TAG, "MediaRecorder prepared: audioSource=$audioSrc bitrate=$targetBitrate orient=$orientationHint")
                    return rec
                } catch (e: Exception) {
                    Log.w(TAG, "Failed with audioSource=$audioSrc: ${e.message}")
                    try { rec?.reset() } catch (_: Exception) {}
                    try { rec?.release() } catch (_: Exception) {}
                }
            }
        }

        // Video-only fallback
        var videoOnlyRec: MediaRecorder? = null
        return try {
            val reopen = usedFirstPfd
            videoOnlyRec = initRecorderInstance().apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoSize(size.width, size.height)
                setVideoFrameRate(30)
                setVideoEncodingBitRate(targetBitrate)
                setOrientationHint(orientationHint)
                bindOutputTarget(this, reopenDirectIfNeeded = reopen)
                attachRecorderListeners(this, mySessionId)
                prepare()
            }
            Log.w(TAG, "MediaRecorder prepared in Video-Only mode (bitrate=$targetBitrate orient=$orientationHint)")
            videoOnlyRec
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare Video-Only MediaRecorder", e)
            try { videoOnlyRec?.reset() } catch (_: Exception) {}
            try { videoOnlyRec?.release() } catch (_: Exception) {}
            null
        }
    }

    private fun initRecorderInstance(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
    }

    private fun createRecordSession(
        camera: CameraDevice,
        config: CachedCameraConfig,
        mySessionId: Long,
        myGen: Long,
        recorderSurface: Surface,
        previewSurface: Surface
    ) {
        try {
            val surfaces = listOf(recorderSurface, previewSurface)

            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                            Log.w(TAG, "Session configured after stop/supersede; closing immediately")
                            try { session.close() } catch (_: Exception) {}
                            try { camera.close() } catch (_: Exception) {}
                            return
                        }
                        captureSession = session
                        try {
                            val camCfg = cachedCameraConfig
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(recorderSurface)
                                addTarget(previewSurface)
                                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                if (camCfg != null) {
                                    if (camCfg.supportsOis) {
                                        set(
                                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                                        )
                                    } else if (camCfg.supportsVideoStabilization) {
                                        set(
                                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                        )
                                    }
                                    camCfg.optimalFpsRange?.let { fpsRange ->
                                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                                    }
                                }
                            }

                            session.setRepeatingRequest(builder.build(), null, backgroundHandler)

                            if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                                Log.w(TAG, "Recording cancelled before MediaRecorder.start()")
                                try { session.stopRepeating() } catch (_: Exception) {}
                                try { session.close() } catch (_: Exception) {}
                                captureSession = null
                                return
                            }
                            try {
                                mediaRecorder?.start()
                            } catch (audioStartErr: Exception) {
                                if (!forceVideoOnlyNextAttempt &&
                                    openAttempt < SecretCameraRetryPolicy.MAX_OPEN_RETRIES
                                ) {
                                    Log.w(TAG, "MediaRecorder.start() failed (${audioStartErr.message}); retrying Video-Only")
                                    forceVideoOnlyNextAttempt = true
                                    attemptGen.incrementAndGet()
                                    try { session.stopRepeating() } catch (_: Exception) {}
                                    try { session.close() } catch (_: Exception) {}
                                    captureSession = null
                                    try { cameraDevice?.close() } catch (_: Exception) {}
                                    cameraDevice = null
                                    if (scheduleRetryAttempt(mySessionId, "audio_start_failed")) {
                                        return
                                    }
                                }
                                throw audioStartErr
                            }
                            mediaRecorderStarted = true
                            Companion.isRecorderRunning = true
                            notifyRecordingState(true)
                            SecretVibrator.vibrate(this@SecretCameraService, started = true)
                            Log.w(TAG, "🎥 SECRET VIDEO RECORDING STARTED in ${SystemClock.uptimeMillis() - sessionRequestStartMs}ms!")
                        } catch (e: Exception) {
                            Log.e(TAG, "Error starting mediaRecorder or capture request", e)
                            if (sessionActive && activeSessionId == mySessionId &&
                                SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted)
                            ) {
                                attemptGen.incrementAndGet()
                                if (scheduleRetryAttempt(mySessionId, "start_request_failed")) {
                                    return
                                }
                            }
                            cleanupAndStopService(mySessionId)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Camera session configuration failed (attempt=${openAttempt + 1})")
                        try { session.close() } catch (_: Exception) {}
                        if (sessionActive && activeSessionId == mySessionId && myGen == attemptGen.get()) {
                            attemptGen.incrementAndGet()
                            if (!SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted) ||
                                !scheduleRetryAttempt(mySessionId, "configure_failed")
                            ) {
                                cleanupAndStopService(mySessionId)
                            }
                        }
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error creating camera capture session", e)
            if (sessionActive && activeSessionId == mySessionId &&
                SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted)
            ) {
                attemptGen.incrementAndGet()
                if (scheduleRetryAttempt(mySessionId, "create_session_failed")) {
                    return
                }
            }
            cleanupAndStopService(mySessionId)
        }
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

    private fun stopRecordingInternal(
        expectedSessionId: Long = activeSessionId,
        exportSynchronously: Boolean = true
    ) {
        if (expectedSessionId >= 0L && resourcesSessionId != 0L && resourcesSessionId != expectedSessionId) {
            // A newer session already owns the hardware resources; do not disturb it
            return
        }
        val isCurrentSession = expectedSessionId < 0L || activeSessionId == expectedSessionId
        var fileToExport: File? = null
        var directUriToPublish: Uri? = null
        var directPfdToClose: ParcelFileDescriptor? = null
        var stopSucceeded = false
        try {
            stopGravityOrientationSample()
            try { captureSession?.stopRepeating() } catch (_: Exception) {}
            try { captureSession?.close() } catch (_: Exception) {}
            captureSession = null

            try { cameraDevice?.close() } catch (_: Exception) {}
            cameraDevice = null

            val hadStartedRecorder = mediaRecorderStarted
            if (hadStartedRecorder) {
                try {
                    mediaRecorder?.stop()
                    stopSucceeded = true
                } catch (e: Exception) {
                    Log.w(TAG, "MediaRecorder stop failed (short/corrupt recording): ${e.message}")
                    stopSucceeded = false
                }
            }
            try { mediaRecorder?.reset() } catch (_: Exception) {}
            try { mediaRecorder?.release() } catch (_: Exception) {}
            mediaRecorder = null
            mediaRecorderStarted = false
            Companion.isRecorderRunning = false

            directPfdToClose = currentDirectPfd
            currentDirectPfd = null
            val directBytes = try { directPfdToClose?.statSize ?: 0L } catch (_: Exception) { 10_000L }
            try { directPfdToClose?.close() } catch (_: Exception) {}

            val directUri = currentDirectPendingUri
            currentDirectPendingUri = null
            if (directUri != null) {
                if (stopSucceeded && directBytes > 1024L) {
                    directUriToPublish = directUri
                } else {
                    try { contentResolver.delete(directUri, null, null) } catch (_: Exception) {}
                }
            }

            if (isCurrentSession) {
                sessionActive = false
                Companion.isSessionActive = false
                notifyRecordingState(false)
            }
            Log.w(TAG, "⏹️ SECRET VIDEO RECORDING STOPPED (hadStarted=$hadStartedRecorder, stopSucceeded=$stopSucceeded, direct=${directUriToPublish != null})")

            val file = currentOutputFile
            currentOutputFile = null
            if (file != null && stopSucceeded && file.exists() && file.length() > 1024L) {
                fileToExport = file
            } else {
                try { file?.delete() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during stopRecordingInternal", e)
        } finally {
            cleanup(expectedSessionId)
        }

        // Zero-copy <5ms publish when recorded directly into MediaStore PFD!
        if (directUriToPublish != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = directUriToPublish
            val appCtx = applicationContext
            val publishTask = Runnable {
                try {
                    val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    appCtx.contentResolver.update(uri, values, null, null)
                    Log.w(TAG, "✅ Direct zero-copy video published to Gallery in <5ms: $uri")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed publishing pending video URI", e)
                }
            }
            if (exportSynchronously) {
                publishTask.run()
            } else {
                val t = Thread({
                    try {
                        publishTask.run()
                    } finally {
                        if (activeExportThread === Thread.currentThread()) activeExportThread = null
                    }
                }, "SecretCameraPublish")
                activeExportThread = t
                t.start()
            }
        } else if (fileToExport != null) {
            val appCtx = applicationContext
            val targetFile = fileToExport
            val exportTask = Runnable {
                exportVideoToGalleryStatic(appCtx, targetFile)
                try {
                    val dir = targetFile.parentFile
                    if (dir != null) cleanupOrphanedTempFiles(dir)
                } catch (_: Exception) {}
            }
            if (exportSynchronously) {
                // Service stays alive in foreground until MediaStore export finishes (never truncates large videos!)
                exportTask.run()
            } else {
                val t = Thread({
                    try {
                        exportTask.run()
                    } finally {
                        if (activeExportThread === Thread.currentThread()) {
                            activeExportThread = null
                        }
                    }
                }, "SecretCameraExport")
                activeExportThread = t
                t.start()
            }
        }
    }

    private fun stopRecording(
        expectedSessionId: Long = activeSessionId,
        stopStartId: Int = -1
    ) {
        val bg = backgroundHandler
        if (bg == null) {
            stopRecordingInternal(expectedSessionId, exportSynchronously = false)
            stopForegroundAndSelfIfCurrent(expectedSessionId, stopStartId)
            return
        }
        bg.post {
            try {
                stopRecordingInternal(expectedSessionId, exportSynchronously = true)
            } finally {
                stopForegroundAndSelfIfCurrent(expectedSessionId, stopStartId)
            }
        }
    }

    private fun exportVideoToGalleryStatic(context: Context, file: File) {
        if (!DeviceCompatHelper.hasMediaStoreWritePermission(context)) {
            Log.w(TAG, "Missing WRITE_EXTERNAL_STORAGE on API 28; kept local backup at ${file.name}")
            return
        }
        var pendingUri: android.net.Uri? = null
        var exported = false
        try {
            val filename = "VID_Secret_${System.currentTimeMillis()}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            pendingUri = uri
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(file).use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                    out.flush()
                } ?: throw IllegalStateException("openOutputStream returned null for $uri")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                pendingUri = null
                exported = true
                Log.w(TAG, "✅ Video exported to gallery successfully: $uri")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error exporting video to MediaStore (kept local backup at ${file.name})", e)
            if (pendingUri != null) {
                try { context.contentResolver.delete(pendingUri, null, null) } catch (_: Exception) {}
            }
        } finally {
            if (exported) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun releaseAttemptResourcesOnly() {
        disposePendingPrepFuture()

        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null

        try { mediaRecorder?.reset() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null

        try { activeRecorderSurface?.release() } catch (_: Exception) {}
        activeRecorderSurface = null

        try { dummyPreviewSurface?.release() } catch (_: Exception) {}
        dummyPreviewSurface = null

        try { dummyPreviewReader?.close() } catch (_: Exception) {}
        dummyPreviewReader = null

        val leftoverPfd = currentDirectPfd
        currentDirectPfd = null
        try { leftoverPfd?.close() } catch (_: Exception) {}

        val leftoverUri = currentDirectPendingUri
        currentDirectPendingUri = null
        if (leftoverUri != null && !mediaRecorderStarted) {
            try { contentResolver.delete(leftoverUri, null, null) } catch (_: Exception) {}
        }

        val leftover = currentOutputFile
        currentOutputFile = null
        if (leftover != null && leftover.exists() && (!mediaRecorderStarted || leftover.length() == 0L)) {
            try { leftover.delete() } catch (_: Exception) {}
        }
        resourcesSessionId = 0L
    }

    private fun cleanup(expectedSessionId: Long = activeSessionId) {
        val isCurrent = expectedSessionId < 0L || activeSessionId == expectedSessionId
        if (expectedSessionId < 0L || resourcesSessionId == 0L || resourcesSessionId == expectedSessionId) {
            releaseAttemptResourcesOnly()
            mediaRecorderStarted = false
            Companion.isRecorderRunning = false
        }
        if (!isCurrent) {
            // A newer session (N+1) is already active; never wipe its sessionActive, attemptGen, or wakeLock!
            return
        }
        stopGravityOrientationSample()
        sessionActive = false
        Companion.isSessionActive = false
        attemptGen.incrementAndGet()
        backgroundHandler?.removeCallbacks(retryOpenRunnable)

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}

        notifyRecordingState(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        sessionActive = false
        Companion.isSessionActive = false
        attemptGen.incrementAndGet()
        val bg = backgroundHandler
        if (bg != null && backgroundThread?.isAlive == true && Thread.currentThread() !== backgroundThread) {
            val done = java.util.concurrent.CountDownLatch(1)
            bg.removeCallbacks(retryOpenRunnable)
            bg.post {
                try {
                    if (isRecording || mediaRecorder != null || cameraDevice != null) {
                        stopRecordingInternal(expectedSessionId = -1L, exportSynchronously = false)
                    } else {
                        cleanup(expectedSessionId = -1L)
                    }
                } finally {
                    done.countDown()
                }
            }
            try { done.await(1200L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        } else {
            if (isRecording || mediaRecorder != null || cameraDevice != null) {
                stopRecordingInternal(expectedSessionId = -1L, exportSynchronously = false)
            } else {
                cleanup(expectedSessionId = -1L)
            }
        }
        val exportThread = activeExportThread
        if (exportThread != null && exportThread.isAlive && Thread.currentThread() !== exportThread) {
            try { exportThread.join(1500L) } catch (_: InterruptedException) {}
        }
        try { prepExecutor?.shutdownNow() } catch (_: Exception) {}
        prepExecutor = null
        stopBackgroundThread()
    }
}
