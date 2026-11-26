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
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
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
import android.os.Process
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
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        const val EXTRA_EARLY_PREP_ID = "early_prep_id"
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

        private class PreparedCaptureTarget(
            val generation: Long,
            val outputFile: File?,
            val directPendingUri: Uri?,
            val directPfd: ParcelFileDescriptor?,
            val recorder: MediaRecorder,
            val recorderSurface: Surface,
            val previewImageReader: ImageReader,
            val previewSurface: Surface,
            val hasAudio: Boolean,
            @Volatile var adopted: Boolean = false,
            @Volatile var disposed: Boolean = false
        )

        private val configLock = Any()
        @Volatile private var cachedCameraConfig: CachedCameraConfig? = null

        // Shared URGENT_DISPLAY Camera2 thread + auto-timeout Prep pool (0% idle CPU, 0ms cold-spawn lag!)
        private val workerLock = Any()
        @Volatile private var sharedCameraThread: HandlerThread? = null
        @Volatile private var sharedCameraHandler: Handler? = null
        @Volatile private var sharedPrepExecutor: ExecutorService? = null

        private val channelCreated = AtomicBoolean(false)
        @Volatile private var cachedSilentNotification: Notification? = null
        @Volatile private var cachedStorageOk: Boolean = true
        @Volatile private var cachedStorageCheckElapsedMs: Long = 0L

        @Volatile private var sharedDeviceOrientationDeg: Int = 0
        @Volatile private var sharedOrientationSampledElapsedMs: Long = 0L
        private val orientationLock = Any()
        private var sharedOrientationListener: SensorEventListener? = null
        private var sharedOrientationSensorManager: SensorManager? = null
        private var sharedOrientationStopRunnable: Runnable? = null

        private val earlyPrepLock = Any()
        private val earlyPrepSeq = AtomicLong(0L)
        @Volatile private var activeEarlyPrepId: Long = 0L
        @Volatile private var activeEarlyPrepFuture: CompletableFuture<PreparedCaptureTarget?>? = null
        @Volatile private var activeEarlyPrepCancelled: AtomicBoolean? = null
        private var earlyPrepExpireRunnable: Runnable? = null

        fun isSessionOrRecordingActive(): Boolean = isSessionActive || isRecording

        /** Returns fast cached storage availability (0ms on Main Thread; refreshed off-thread on Tap #2 / prep). */
        fun hasCachedStorageForQuickStart(): Boolean = cachedStorageOk

        private fun ensureSharedCameraHandler(): Handler {
            sharedCameraHandler?.let { h ->
                if (sharedCameraThread?.isAlive == true) return h
            }
            synchronized(workerLock) {
                sharedCameraHandler?.let { h ->
                    if (sharedCameraThread?.isAlive == true) return h
                }
                val thread = HandlerThread("SecretCameraThread", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
                    isDaemon = true
                    start()
                }
                val handler = Handler(thread.looper)
                sharedCameraThread = thread
                sharedCameraHandler = handler
                return handler
            }
        }

        private fun ensureSharedPrepExecutor(): ExecutorService {
            sharedPrepExecutor?.let { exec ->
                if (!exec.isShutdown) return exec
            }
            synchronized(workerLock) {
                sharedPrepExecutor?.let { exec ->
                    if (!exec.isShutdown) return exec
                }
                val exec = ThreadPoolExecutor(
                    1, 1, 60L, TimeUnit.SECONDS,
                    LinkedBlockingQueue(),
                    { r ->
                        Thread({
                            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Throwable) {}
                            r.run()
                        }, "SecretRecorderPrep").apply {
                            isDaemon = true
                            priority = Thread.NORM_PRIORITY + 2
                        }
                    }
                ).apply { allowCoreThreadTimeOut(true) }
                sharedPrepExecutor = exec
                return exec
            }
        }

        private fun ensureNotificationChannelOnce(context: Context) {
            if (channelCreated.get()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val nm = context.getSystemService(NotificationManager::class.java)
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
                    channelCreated.set(true)
                } catch (_: Exception) {}
            } else {
                channelCreated.set(true)
            }
        }

        private fun getOrBuildSilentNotification(context: Context): Notification {
            cachedSilentNotification?.let { return it }
            val notif = NotificationCompat.Builder(context.applicationContext ?: context, CHANNEL_ID)
                .setContentTitle("")
                .setContentText("")
                .setSmallIcon(R.drawable.ic_notif_transparent)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .build()
            cachedSilentNotification = notif
            return notif
        }

        private fun hasEnoughStorageStatic(dir: File): Boolean {
            val ok = try {
                dir.mkdirs()
                val stats = StatFs(dir.absolutePath)
                stats.availableBytes >= MIN_FREE_STORAGE_BYTES
            } catch (_: Exception) {
                true
            }
            cachedStorageOk = ok
            cachedStorageCheckElapsedMs = SystemClock.elapsedRealtime()
            return ok
        }

        private fun startSharedOrientationSample(context: Context) {
            val now = SystemClock.elapsedRealtime()
            if (sharedOrientationSampledElapsedMs > 0L && now - sharedOrientationSampledElapsedMs < 1500L) {
                return
            }
            val appCtx = context.applicationContext ?: context
            val camHandler = ensureSharedCameraHandler()
            synchronized(orientationLock) {
                if (sharedOrientationListener != null) return
                try {
                    val sm = appCtx.getSystemService(SENSOR_SERVICE) as? SensorManager ?: return
                    val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
                        ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                        ?: return
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent?) {
                            val v = event?.values ?: return
                            if (v.size < 3) return
                            val x = -v[0]
                            val y = -v[1]
                            val z = -v[2]
                            val mag = x * x + y * y
                            if (mag * 4f >= z * z) {
                                val angle = Math.atan2((-y).toDouble(), x.toDouble()) * 57.29577957855
                                var orientation = 90 - Math.round(angle).toInt()
                                while (orientation >= 360) orientation -= 360
                                while (orientation < 0) orientation += 360
                                sharedDeviceOrientationDeg = ((orientation + 45) / 90 * 90) % 360
                            }
                            sharedOrientationSampledElapsedMs = SystemClock.elapsedRealtime()
                            stopSharedOrientationSample()
                        }

                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                    }
                    sharedOrientationListener = listener
                    sharedOrientationSensorManager = sm
                    val stopTask = Runnable { stopSharedOrientationSample() }
                    sharedOrientationStopRunnable = stopTask
                    camHandler.postDelayed(stopTask, 1500L)
                    sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, camHandler)
                } catch (_: Exception) {
                    stopSharedOrientationSample()
                }
            }
        }

        private fun stopSharedOrientationSample() {
            synchronized(orientationLock) {
                sharedOrientationStopRunnable?.let { sharedCameraHandler?.removeCallbacks(it) }
                sharedOrientationStopRunnable = null
                val listener = sharedOrientationListener
                sharedOrientationListener = null
                val sm = sharedOrientationSensorManager
                sharedOrientationSensorManager = null
                if (listener != null && sm != null) {
                    try { sm.unregisterListener(listener) } catch (_: Exception) {}
                }
            }
        }

        private fun computeOutputOrientationHintStatic(config: CachedCameraConfig): Int {
            val dev = sharedDeviceOrientationDeg
            return if (config.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                val mirrored = (config.sensorOrientation + dev) % 360
                (360 - mirrored) % 360
            } else {
                (config.sensorOrientation + dev) % 360
            }
        }

        private fun computeTargetVideoBitrateStatic(size: Size): Int {
            val pixels = size.width.toLong() * size.height.toLong()
            return when {
                pixels >= 1920L * 1080L -> 10_000_000
                pixels >= 1280L * 720L -> 6_000_000
                else -> 3_800_000
            }
        }

        private fun initRecorderInstanceStatic(context: Context): MediaRecorder {
            val appCtx = context.applicationContext ?: context
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(appCtx)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        }

        private fun disposePreparedTargetStatic(context: Context, target: PreparedCaptureTarget?) {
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
                try { context.contentResolver.delete(target.directPendingUri, null, null) } catch (_: Exception) {}
            }
            if (target.outputFile != null && target.outputFile.exists() && target.outputFile.length() == 0L) {
                try { target.outputFile.delete() } catch (_: Exception) {}
            }
        }

        private fun prepareCaptureTargetStatic(
            context: Context,
            config: CachedCameraConfig,
            generation: Long,
            allowAudio: Boolean,
            camHandler: Handler
        ): PreparedCaptureTarget? {
            val appCtx = context.applicationContext ?: context
            val dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appCtx.filesDir
            if (!hasEnoughStorageStatic(dir)) return null
            val outFile = File(dir, "VID_SECRET_${System.currentTimeMillis()}_${generation}.mp4")
            val orientationHint = computeOutputOrientationHintStatic(config)
            val maxSafeBytes = try {
                (StatFs(dir.absolutePath).availableBytes - 40L * 1024L * 1024L).coerceAtLeast(30L * 1024L * 1024L)
            } catch (_: Exception) { 0L }
            val hasAudioPerm = allowAudio &&
                ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val targetBitrate = computeTargetVideoBitrateStatic(config.targetSize)

            var recorder: MediaRecorder? = null
            var recorderHasAudio = false
            if (hasAudioPerm) {
                val orderedSources = if (preferredAudioSource == MediaRecorder.AudioSource.CAMCORDER) {
                    listOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)
                } else {
                    listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.CAMCORDER)
                }
                for (audioSrc in orderedSources) {
                    var rec: MediaRecorder? = null
                    try {
                        rec = initRecorderInstanceStatic(appCtx).apply {
                            setAudioSource(audioSrc)
                            setVideoSource(MediaRecorder.VideoSource.SURFACE)
                            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                            setVideoSize(config.targetSize.width, config.targetSize.height)
                            setVideoFrameRate(30)
                            setVideoEncodingBitRate(targetBitrate)
                            setAudioEncodingBitRate(128_000)
                            setAudioSamplingRate(44100)
                            setOrientationHint(orientationHint)
                            setOutputFile(outFile.absolutePath)
                            if (maxSafeBytes > 0L) {
                                try { setMaxFileSize(maxSafeBytes) } catch (_: Exception) {}
                            }
                            prepare()
                        }
                        preferredAudioSource = audioSrc
                        recorder = rec
                        recorderHasAudio = true
                        Log.w(TAG, "MediaRecorder prepared: audioSource=$audioSrc bitrate=$targetBitrate orient=$orientationHint")
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed with audioSource=$audioSrc: ${e.message}")
                        try { rec?.reset() } catch (_: Exception) {}
                        try { rec?.release() } catch (_: Exception) {}
                    }
                }
            }

            if (recorder == null) {
                var videoOnlyRec: MediaRecorder? = null
                try {
                    videoOnlyRec = initRecorderInstanceStatic(appCtx).apply {
                        setVideoSource(MediaRecorder.VideoSource.SURFACE)
                        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                        setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                        setVideoSize(config.targetSize.width, config.targetSize.height)
                        setVideoFrameRate(30)
                        setVideoEncodingBitRate(targetBitrate)
                        setOrientationHint(orientationHint)
                        setOutputFile(outFile.absolutePath)
                        if (maxSafeBytes > 0L) {
                            try { setMaxFileSize(maxSafeBytes) } catch (_: Exception) {}
                        }
                        prepare()
                    }
                    recorder = videoOnlyRec
                    recorderHasAudio = false
                    Log.w(TAG, "MediaRecorder prepared in Video-Only mode (bitrate=$targetBitrate orient=$orientationHint)")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to prepare Video-Only MediaRecorder", e)
                    try { videoOnlyRec?.reset() } catch (_: Exception) {}
                    try { videoOnlyRec?.release() } catch (_: Exception) {}
                    try { outFile.delete() } catch (_: Exception) {}
                    return null
                }
            }

            var reader: ImageReader? = null
            var recorderSurface: Surface? = null
            var previewSurface: Surface? = null
            return try {
                // Tiny draining ImageReader keeps MTK/Transsion HAL preview pipeline happy with ZERO BufferQueue stall!
                reader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ r ->
                        try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                    }, camHandler)
                }
                recorderSurface = recorder.surface
                previewSurface = reader.surface
                PreparedCaptureTarget(
                    generation = generation,
                    outputFile = outFile,
                    directPendingUri = null,
                    directPfd = null,
                    recorder = recorder,
                    recorderSurface = recorderSurface,
                    previewImageReader = reader,
                    previewSurface = previewSurface,
                    hasAudio = recorderHasAudio
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed creating capture surfaces", t)
                try { previewSurface?.release() } catch (_: Exception) {}
                try { reader?.close() } catch (_: Exception) {}
                try { recorderSurface?.release() } catch (_: Exception) {}
                try { recorder.reset() } catch (_: Exception) {}
                try { recorder.release() } catch (_: Exception) {}
                if (outFile.exists() && outFile.length() == 0L) {
                    try { outFile.delete() } catch (_: Exception) {}
                }
                null
            }
        }

        /**
         * Zero-privacy-impact speculative prewarm invoked on Vol-Up Tap #2 (~200ms before Tap #3):
         * warms URGENT_DISPLAY worker threads, camera characteristics cache, notification channel,
         * cached notification object, gravity orientation sample, and storage check — WITHOUT touching
         * camera hardware, microphone, or creating any files!
         */
        fun warmPipelineForImminentStart(context: Context) {
            if (isSessionOrRecordingActive()) return
            val appCtx = context.applicationContext ?: context
            try {
                ensureSharedPrepExecutor().execute {
                    try {
                        ensureSharedCameraHandler()
                        prewarmCameraConfig(appCtx)
                        ensureNotificationChannelOnce(appCtx)
                        getOrBuildSilentNotification(appCtx)
                        startSharedOrientationSample(appCtx)
                        val dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appCtx.filesDir
                        hasEnoughStorageStatic(dir)
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }

        /**
         * Starts MediaRecorder.prepare() + ImageReader IMMEDIATELY at T=0ms when Tap #3 fires,
         * running in full parallel with startForegroundService() -> AMS -> onStartCommand() -> openCamera()!
         * Automatically self-disposes after 4s if unclaimed so zero resources can ever leak.
         */
        fun beginEarlyRecorderPrep(context: Context): Long {
            val appCtx = context.applicationContext ?: context
            val ticketId = earlyPrepSeq.incrementAndGet()
            val camHandler = ensureSharedCameraHandler()
            val future = CompletableFuture<PreparedCaptureTarget?>()
            val cancelled = AtomicBoolean(false)

            cancelEarlyRecorderPrep(appCtx, expectedTicketId = -1L)
            synchronized(earlyPrepLock) {
                activeEarlyPrepId = ticketId
                activeEarlyPrepFuture = future
                activeEarlyPrepCancelled = cancelled
                val expireTask = Runnable { cancelEarlyRecorderPrep(appCtx, expectedTicketId = ticketId) }
                earlyPrepExpireRunnable = expireTask
                camHandler.postDelayed(expireTask, 4_000L)
            }

            try {
                ensureSharedPrepExecutor().execute {
                    var target: PreparedCaptureTarget? = null
                    try {
                        if (cancelled.get()) return@execute
                        val cm = appCtx.getSystemService(CAMERA_SERVICE) as? CameraManager ?: return@execute
                        val config = resolveBackCameraConfigStatic(cm) ?: return@execute
                        target = prepareCaptureTargetStatic(
                            context = appCtx,
                            config = config,
                            generation = ticketId,
                            allowAudio = true,
                            camHandler = camHandler
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "Early MediaRecorder prep failed", t)
                    } finally {
                        if (target != null && cancelled.get()) {
                            disposePreparedTargetStatic(appCtx, target)
                            target = null
                        }
                        if (!future.isDone) {
                            future.complete(target)
                        } else if (target != null) {
                            disposePreparedTargetStatic(appCtx, target)
                        }
                    }
                }
            } catch (_: Throwable) {
                future.complete(null)
            }

            return ticketId
        }

        private fun claimEarlyRecorderPrep(ticketId: Long): CompletableFuture<PreparedCaptureTarget?>? {
            if (ticketId <= 0L) return null
            synchronized(earlyPrepLock) {
                if (activeEarlyPrepId != ticketId) return null
                val f = activeEarlyPrepFuture
                activeEarlyPrepFuture = null
                activeEarlyPrepCancelled = null
                activeEarlyPrepId = 0L
                earlyPrepExpireRunnable?.let { sharedCameraHandler?.removeCallbacks(it) }
                earlyPrepExpireRunnable = null
                return f
            }
        }

        fun cancelEarlyRecorderPrep(context: Context, expectedTicketId: Long = -1L) {
            val appCtx = context.applicationContext ?: context
            val staleFuture: CompletableFuture<PreparedCaptureTarget?>?
            val staleCancelled: AtomicBoolean?
            synchronized(earlyPrepLock) {
                if (expectedTicketId > 0L && activeEarlyPrepId != expectedTicketId) return
                staleFuture = activeEarlyPrepFuture
                staleCancelled = activeEarlyPrepCancelled
                activeEarlyPrepFuture = null
                activeEarlyPrepCancelled = null
                activeEarlyPrepId = 0L
                earlyPrepExpireRunnable?.let { sharedCameraHandler?.removeCallbacks(it) }
                earlyPrepExpireRunnable = null
            }
            staleCancelled?.set(true)
            if (staleFuture != null) {
                if (staleFuture.isDone) {
                    val t = try { staleFuture.getNow(null) } catch (_: Exception) { null }
                    if (t != null && !t.adopted) {
                        disposePreparedTargetStatic(appCtx, t)
                    }
                } else {
                    staleFuture.complete(null)
                }
            }
        }

        private fun resolveBackCameraConfigStatic(cameraManager: CameraManager): CachedCameraConfig? {
            cachedCameraConfig?.let { return it }
            synchronized(configLock) {
                cachedCameraConfig?.let { return it }
                return buildCameraConfigStatic(cameraManager)?.also { cachedCameraConfig = it }
            }
        }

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

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var activeRecorderSurface: Surface? = null
    private var dummyPreviewReader: ImageReader? = null
    private var dummyPreviewSurface: Surface? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var backgroundHandler: Handler? = null
    @Volatile private var pendingPrepFuture: CompletableFuture<PreparedCaptureTarget?>? = null
    @Volatile private var reusableRetryTarget: PreparedCaptureTarget? = null
    @Volatile private var activeExportThread: Thread? = null

    private var currentOutputFile: File? = null
    private var currentDirectPendingUri: Uri? = null
    private var currentDirectPfd: ParcelFileDescriptor? = null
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
    @Volatile private var isForegroundActive = false
    private var openAttempt = 0
    @Volatile private var retrySessionId = 0L
    private val retryOpenRunnable = Runnable {
        val targetSessionId = retrySessionId
        if (sessionActive && !mediaRecorderStarted && targetSessionId == activeSessionId) {
            attemptOpenAndRecord(targetSessionId, earlyPrepTicketId = 0L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannelOnce(this)
        backgroundHandler = ensureSharedCameraHandler()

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
                val earlyPrepId = intent.getLongExtra(EXTRA_EARLY_PREP_ID, 0L)
                if (!sessionActive) {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        Log.e(TAG, "Missing CAMERA permission; aborting cleanly")
                        cancelEarlyRecorderPrep(this, earlyPrepId)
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
                    // Enter foreground IMMEDIATELY using cached notification (0 channel Binder IPC!)
                    if (!startForegroundNotification()) {
                        Log.e(TAG, "startForeground failed for SecretCameraService; aborting cleanly")
                        cancelEarlyRecorderPrep(this, earlyPrepId)
                        tryStartForegroundForEarlyExit()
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
                    // Fast in-memory state sync immediately (0ms); SharedPrefs + broadcast deferred off critical path
                    isRecording = true
                    try { ThreeFingerAccessibilityService.instance?.onSecretCameraStateSync(true) } catch (_: Exception) {}

                    // Dispatch openCamera() AT FRONT OF QUEUE on hot URGENT_DISPLAY Camera2 thread!
                    val bg = backgroundHandler ?: ensureSharedCameraHandler().also { backgroundHandler = it }
                    bg.postAtFrontOfQueue {
                        try {
                            attemptOpenAndRecord(mySessionId, earlyPrepTicketId = earlyPrepId)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Uncaught error in attemptOpenAndRecord", t)
                            cleanupAndStopService(mySessionId)
                        }
                    }

                    // Defer non-critical bookkeeping (WakeLock, orientation refresh, broadcast, 45m safety cap)
                    bg.post {
                        try {
                            if (!sessionActive || activeSessionId != mySessionId) return@post
                            startSharedOrientationSample(this@SecretCameraService)
                            val maxDurationMs = 45L * 60L * 1000L
                            try { wakeLock?.acquire(maxDurationMs + 60_000L) } catch (_: Exception) {}
                            bg.postDelayed({
                                if (sessionActive && activeSessionId == mySessionId) {
                                    Log.w(TAG, "Max safety recording duration (45 min) reached -> stopping cleanly")
                                    sessionActive = false
                                    Companion.isSessionActive = false
                                    stopRecording(mySessionId, startId)
                                }
                            }, maxDurationMs)
                            persistAndBroadcastRecordingState(true)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Error in SecretCamera bookkeeping", t)
                        }
                    }
                } else {
                    if (!isForegroundActive) {
                        if (!startForegroundNotification()) {
                            tryStartForegroundForEarlyExit()
                        }
                    }
                    cancelEarlyRecorderPrep(this, earlyPrepId)
                }
            }
            ACTION_STOP -> {
                cancelEarlyRecorderPrep(this, expectedTicketId = -1L)
                val alreadyVibrated = intent.getBooleanExtra(EXTRA_ALREADY_VIBRATED, false)
                val wasActive = sessionActive || isRecording || mediaRecorderStarted
                val stoppingSessionId = activeSessionId
                if (!wasActive && !isForegroundActive) {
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

    private fun persistAndBroadcastRecordingState(active: Boolean) {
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

    private fun notifyRecordingState(active: Boolean) {
        isRecording = active
        try {
            ThreeFingerAccessibilityService.instance?.onSecretCameraStateSync(active)
        } catch (_: Exception) {}
        persistAndBroadcastRecordingState(active)
    }

    private fun startForegroundNotification(): Boolean {
        val notification = getOrBuildSilentNotification(this)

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
            isForegroundActive = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed for SecretCameraService", t)
            false
        }
    }

    private fun tryStartForegroundForEarlyExit(): Boolean {
        return try {
            val notification = getOrBuildSilentNotification(this)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                try {
                    when {
                        hasCamera -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                        hasAudio -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        else -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    }
                } catch (_: Throwable) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                try {
                    when {
                        hasCamera -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                        hasAudio -> startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        else -> startForeground(NOTIFICATION_ID, notification, 0)
                    }
                } catch (_: Throwable) {
                    startForeground(NOTIFICATION_ID, notification, 0)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
            true
        } catch (_: Throwable) {
            false
        }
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
        if (bg != null && Thread.currentThread() !== sharedCameraThread) {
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

    private fun disposePreparedTarget(target: PreparedCaptureTarget?) {
        disposePreparedTargetStatic(this, target)
    }

    private fun disposeReusableRetryTarget() {
        val stale = synchronized(attemptLock) {
            val t = reusableRetryTarget
            reusableRetryTarget = null
            t
        }
        if (stale != null && !stale.adopted) {
            disposePreparedTarget(stale)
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

    @SuppressLint("MissingPermission")
    private fun attemptOpenAndRecord(mySessionId: Long, earlyPrepTicketId: Long = 0L) {
        if (!sessionActive || activeSessionId != mySessionId) {
            cancelEarlyRecorderPrep(this, earlyPrepTicketId)
            return
        }
        val preservedTarget = synchronized(attemptLock) {
            val t = reusableRetryTarget
            reusableRetryTarget = null
            t
        }
        releaseAttemptResourcesOnly(keepReusableTarget = false)
        resourcesSessionId = mySessionId
        try {
            val cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
            val config = resolveBackCameraConfigStatic(cameraManager)
            if (config == null) {
                Log.e(TAG, "No back camera found")
                cancelEarlyRecorderPrep(this, earlyPrepTicketId)
                disposePreparedTarget(preservedTarget)
                cleanupAndStopService(mySessionId)
                return
            }

            val myGen = attemptGen.incrementAndGet()
            val camHandler = backgroundHandler ?: ensureSharedCameraHandler().also { backgroundHandler = it }
            Log.w(TAG, "Camera open attempt #${openAttempt + 1} (elapsed=${SystemClock.uptimeMillis() - sessionRequestStartMs}ms): id=${config.cameraId} ${config.targetSize.width}x${config.targetSize.height}")

            // 1. First prefer an already-prepared reusable target from a transient CAMERA_IN_USE retry (0ms prep!)
            // 2. Next adopt the T=0ms early MediaRecorder prep started in parallel with startForegroundService()!
            // 3. Otherwise prepare MediaRecorder in parallel with openCamera() on hot URGENT_DISPLAY prep thread.
            val prepFuture: CompletableFuture<PreparedCaptureTarget?> = when {
                preservedTarget != null && !preservedTarget.disposed && (!forceVideoOnlyNextAttempt || !preservedTarget.hasAudio) -> {
                    CompletableFuture.completedFuture(preservedTarget)
                }
                else -> {
                    if (preservedTarget != null) disposePreparedTarget(preservedTarget)
                    val claimed = if (!forceVideoOnlyNextAttempt) claimEarlyRecorderPrep(earlyPrepTicketId) else {
                        cancelEarlyRecorderPrep(this, earlyPrepTicketId)
                        null
                    }
                    claimed ?: CompletableFuture<PreparedCaptureTarget?>().also { freshFuture ->
                        ensureSharedPrepExecutor().execute {
                            var completedTarget: PreparedCaptureTarget? = null
                            try {
                                if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                                    return@execute
                                }
                                val built = prepareCaptureTargetStatic(
                                    context = this@SecretCameraService,
                                    config = config,
                                    generation = myGen,
                                    allowAudio = !forceVideoOnlyNextAttempt,
                                    camHandler = camHandler
                                )
                                if (built != null) {
                                    val shouldDispose = synchronized(attemptLock) {
                                        !sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()
                                    }
                                    if (shouldDispose) {
                                        disposePreparedTarget(built)
                                    } else {
                                        completedTarget = built
                                    }
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "Parallel recorder prep failed", t)
                            } finally {
                                if (!freshFuture.isDone) {
                                    freshFuture.complete(completedTarget)
                                } else if (completedTarget != null) {
                                    disposePreparedTarget(completedTarget)
                                }
                            }
                        }
                    }
                }
            }

            synchronized(attemptLock) {
                pendingPrepFuture = prepFuture
            }

            // Always ensure an unadopted future result is disposed even on timeout or early cancellation
            prepFuture.whenComplete { t, _ ->
                if (t != null) {
                    val mustDispose = synchronized(attemptLock) {
                        !t.adopted && t !== reusableRetryTarget &&
                            (!sessionActive || activeSessionId != mySessionId || (myGen != attemptGen.get() && pendingPrepFuture !== prepFuture))
                    }
                    if (mustDispose) {
                        disposePreparedTarget(t)
                    }
                }
            }

            cameraManager.openCamera(config.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    try {
                        Log.w(TAG, "Camera onOpened in ${SystemClock.uptimeMillis() - sessionRequestStartMs}ms (prepDone=${prepFuture.isDone})")
                        if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                            Log.w(TAG, "Recording stopped/superseded before camera opened; closing immediately")
                            try { camera.close() } catch (_: Exception) {}
                            return
                        }

                        val rawPrepared = try {
                            prepFuture.get(3000L, TimeUnit.MILLISECONDS)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Parallel recorder prep failed/timed out", t)
                            attemptGen.incrementAndGet()
                            null
                        }
                        val prepared = if (rawPrepared != null && forceVideoOnlyNextAttempt && rawPrepared.hasAudio) {
                            disposePreparedTarget(rawPrepared)
                            prepareCaptureTargetStatic(
                                context = this@SecretCameraService,
                                config = config,
                                generation = myGen,
                                allowAudio = false,
                                camHandler = camHandler
                            )
                        } else {
                            rawPrepared
                        }

                        if (prepared == null) {
                            try { camera.close() } catch (_: Exception) {}
                            if (!cachedStorageOk) {
                                Log.e(TAG, "Insufficient storage space (<50MB) for camera recording")
                                cleanupAndStopService(mySessionId)
                                return
                            }
                            if (sessionActive && activeSessionId == mySessionId) {
                                if (!SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted) ||
                                    !scheduleRetryAttempt(mySessionId, "prep_failed", keepPreparedTarget = false)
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

                        attachRecorderListeners(prepared.recorder, mySessionId)
                        createRecordSession(camera, config, mySessionId, myGen, prepared.recorderSurface, prepared.previewSurface)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Unhandled error in CameraDevice.onOpened", t)
                        try { camera.close() } catch (_: Throwable) {}
                        if (activeSessionId == mySessionId) {
                            cleanupAndStopService(mySessionId)
                        }
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    try {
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
                    } catch (t: Throwable) {
                        Log.e(TAG, "Unhandled error in CameraDevice.onDisconnected", t)
                        if (activeSessionId == mySessionId) {
                            cleanupAndStopService(mySessionId)
                        }
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    try {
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
                    } catch (t: Throwable) {
                        Log.e(TAG, "Unhandled error in CameraDevice.onError", t)
                        if (activeSessionId == mySessionId) {
                            cleanupAndStopService(mySessionId)
                        }
                    }
                }
            }, camHandler)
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
                scheduleRetryAttempt(mySessionId, "access:${cae.reason}", keepPreparedTarget = true)
            } else {
                cleanupAndStopService(mySessionId)
            }
        } catch (t: Throwable) {
            if (activeSessionId != mySessionId) return
            attemptGen.incrementAndGet()
            Log.e(TAG, "Error starting secret camera recording", t)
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
        val keepPrep = (mediaRecorder == null) &&
            (errorCode == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                errorCode == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ||
                errorCode == SecretCameraRetryPolicy.DISCONNECTED_BEFORE_START)
        return scheduleRetryAttempt(mySessionId, "state:$errorCode", keepPreparedTarget = keepPrep)
    }

    private fun scheduleRetryAttempt(
        mySessionId: Long,
        reason: String,
        keepPreparedTarget: Boolean = false
    ): Boolean {
        if (activeSessionId != mySessionId) return false
        val bg = backgroundHandler ?: return false
        if (keepPreparedTarget) {
            // Preserve an already-prepared MediaRecorder across transient Face Unlock / CAMERA_IN_USE retries!
            val ready = synchronized(attemptLock) {
                val f = pendingPrepFuture
                if (f != null && f.isDone) {
                    val t = try { f.getNow(null) } catch (_: Exception) { null }
                    if (t != null && !t.adopted && !t.disposed) {
                        pendingPrepFuture = null
                        reusableRetryTarget = t
                        true
                    } else false
                } else false
            }
            releaseAttemptResourcesOnly(keepReusableTarget = ready)
        } else {
            releaseAttemptResourcesOnly(keepReusableTarget = false)
        }
        openAttempt++
        retrySessionId = mySessionId
        Log.w(TAG, "Camera temporarily busy ($reason) -> retrying #$openAttempt in ${SecretCameraRetryPolicy.RETRY_DELAY_MS}ms (reusedPrep=${reusableRetryTarget != null})")
        bg.removeCallbacks(retryOpenRunnable)
        bg.postDelayed(retryOpenRunnable, SecretCameraRetryPolicy.RETRY_DELAY_MS)
        return true
    }

    private fun attachRecorderListeners(recorder: MediaRecorder, mySessionId: Long) {
        recorder.setOnErrorListener { _, what, extra ->
            try {
                Log.e(TAG, "MediaRecorder error what=$what extra=$extra -> stopping cleanly")
                stopRecording(mySessionId)
            } catch (t: Throwable) {
                Log.e(TAG, "Error handling MediaRecorder error callback", t)
            }
        }
        recorder.setOnInfoListener { _, what, extra ->
            try {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                ) {
                    Log.w(TAG, "MediaRecorder limit reached ($what/$extra) -> stopping & saving")
                    stopRecording(mySessionId)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error handling MediaRecorder info callback", t)
            }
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
            val camHandler = backgroundHandler ?: ensureSharedCameraHandler().also { backgroundHandler = it }
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!sessionActive || activeSessionId != mySessionId || myGen != attemptGen.get()) {
                        Log.w(TAG, "Session configured after stop/supersede; closing immediately")
                        try { session.close() } catch (_: Exception) {}
                        try { camera.close() } catch (_: Exception) {}
                        return
                    }
                    captureSession = session
                    try {
                        val camCfg = cachedCameraConfig ?: config
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(recorderSurface)
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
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

                        session.setRepeatingRequest(builder.build(), null, camHandler)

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
                                if (scheduleRetryAttempt(mySessionId, "audio_start_failed", keepPreparedTarget = false)) {
                                    return
                                }
                            }
                            throw audioStartErr
                        }
                        mediaRecorderStarted = true
                        Companion.isRecorderRunning = true
                        SecretVibrator.vibrate(this@SecretCameraService, started = true)
                        Log.w(TAG, "🎥 SECRET VIDEO RECORDING STARTED in ${SystemClock.uptimeMillis() - sessionRequestStartMs}ms!")
                    } catch (e: Exception) {
                        Log.e(TAG, "Error starting mediaRecorder or capture request", e)
                        if (sessionActive && activeSessionId == mySessionId &&
                            SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted)
                        ) {
                            attemptGen.incrementAndGet()
                            if (scheduleRetryAttempt(mySessionId, "start_request_failed", keepPreparedTarget = false)) {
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
                            !scheduleRetryAttempt(mySessionId, "configure_failed", keepPreparedTarget = false)
                        ) {
                            cleanupAndStopService(mySessionId)
                        }
                    }
                }
            }

            val outputConfigs = listOf(
                OutputConfiguration(recorderSurface),
                OutputConfiguration(previewSurface)
            )
            val callbackExecutor = Executor { command ->
                if (Thread.currentThread() === sharedCameraThread) {
                    command.run()
                } else {
                    camHandler.postAtFrontOfQueue(command)
                }
            }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                callbackExecutor,
                sessionCallback
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e(TAG, "Error creating camera capture session", e)
            if (sessionActive && activeSessionId == mySessionId &&
                SecretCameraRetryPolicy.shouldRetrySessionFailure(openAttempt, sessionActive, mediaRecorderStarted)
            ) {
                attemptGen.incrementAndGet()
                if (scheduleRetryAttempt(mySessionId, "create_session_failed", keepPreparedTarget = false)) {
                    return
                }
            }
            cleanupAndStopService(mySessionId)
        }
    }

    private fun stopForegroundCompat() {
        isForegroundActive = false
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
            stopSharedOrientationSample()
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
        } catch (t: Throwable) {
            Log.e(TAG, "Error during stopRecordingInternal", t)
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
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed publishing pending video URI", t)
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
        } catch (t: Throwable) {
            Log.e(TAG, "Error exporting video to MediaStore (kept local backup at ${file.name})", t)
            if (pendingUri != null) {
                try { context.contentResolver.delete(pendingUri, null, null) } catch (_: Exception) {}
            }
        } finally {
            if (exported) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun releaseAttemptResourcesOnly(keepReusableTarget: Boolean = false) {
        disposePendingPrepFuture()
        if (!keepReusableTarget) {
            disposeReusableRetryTarget()
        }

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
            releaseAttemptResourcesOnly(keepReusableTarget = false)
            mediaRecorderStarted = false
            Companion.isRecorderRunning = false
        }
        if (!isCurrent) {
            // A newer session (N+1) is already active; never wipe its sessionActive, attemptGen, or wakeLock!
            return
        }
        stopSharedOrientationSample()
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
        isForegroundActive = false
        cancelEarlyRecorderPrep(this, expectedTicketId = -1L)
        sessionActive = false
        Companion.isSessionActive = false
        attemptGen.incrementAndGet()
        val bg = backgroundHandler
        if (bg != null && sharedCameraThread?.isAlive == true && Thread.currentThread() !== sharedCameraThread) {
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
        backgroundHandler = null
    }
}
