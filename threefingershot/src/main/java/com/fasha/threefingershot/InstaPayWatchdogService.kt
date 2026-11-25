package com.fasha.threefingershot

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * Manifest-registered receiver in :watchdog process so AlarmManager wakes up :watchdog
 * even if the OEM memory reclaimer ever kills the process during a long InstaPay session.
 */
class WatchdogHeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!AccessibilityHelper.isWatchdogActive(context) ||
            AccessibilityHelper.isUserManuallyDisabled(context)
        ) {
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            return
        }

        try {
            val svcIntent = Intent(context, InstaPayWatchdogService::class.java).apply {
                action = InstaPayWatchdogService.ACTION_HEARTBEAT_TICK
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
        } catch (e: Exception) {
            Log.w("InstaPayWatchdog", "Heartbeat FGS revival skipped/denied: ${e.message}")
        }
    }
}

/**
 * Isolated (:watchdog process) InstaPay Guardian Service:
 * 1. Runs in a dedicated ":watchdog" process so unbinding ThreeFingerAccessibilityService
 *    never kills or freezes the guardian on Android 12-16 / Infinix XOS (Usf_Hiber).
 * 2. Uses cross-process disk marker flags (never conflicting SharedPreferences) and pauses
 *    polling/alarms while screen is OFF to keep battery impact near zero.
 * 3. Uses a strictly capped 3-minute zero-volume keep-alive AudioTrack (never reset by heartbeats)
 *    plus monotonic elapsedRealtime() caps immune to wall-clock/NTP jumps.
 * 4. Restores ThreeFingerAccessibilityService in <250ms as soon as InstaPay exits.
 */
class InstaPayWatchdogService : Service() {

    companion object {
        private const val TAG = "InstaPayWatchdog"
        private const val NOTIF_CHANNEL_ID = "fasha_instapay_watchdog"
        private const val NOTIF_MANUAL_RESUME_CHANNEL_ID = "fasha_instapay_manual_resume"
        private const val NOTIF_ID = 7701
        private const val NOTIF_RESUME_PROMPT_ID = 7702

        const val PREFS_NAME = "instapay_watchdog_prefs"
        const val KEY_WATCH_ACTIVE = "watch_active"
        private const val KEY_TRIGGER_WALL_TIME = "trigger_wall_time"
        private const val KEY_START_WALL_TIME = "start_wall_time"
        private const val KEY_SEEN_INSTA_ACTIVE = "seen_insta_active"

        const val ACTION_START_WATCH = "com.fasha.threefingershot.ACTION_START_WATCH"
        const val ACTION_FORCE_RESTORE = "com.fasha.threefingershot.ACTION_FORCE_RESTORE"
        const val ACTION_CANCEL_WATCH = "com.fasha.threefingershot.ACTION_CANCEL_WATCH"
        const val ACTION_HEARTBEAT_TICK = "com.fasha.threefingershot.WATCHDOG_HEARTBEAT_TICK"
        const val EXTRA_TRIGGER_WALL_TIME = "extra_trigger_wall_time"
        const val EXTRA_TRIGGER_REASON = "extra_trigger_reason"

        private const val MAX_WATCH_DURATION_MS = 30 * 60 * 1000L // 30 minutes safety cap
        private const val SILENT_AUDIO_CAP_MS = 3 * 60 * 1000L   // Strict 3-minute AudioTrack cap
        private const val POLL_INTERVAL_MS = 450L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollerThread: HandlerThread? = null
    @Volatile private var pollerHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepAliveAudioTrack: AudioTrack? = null
    private val stopSilentAudioRunnable = Runnable { stopKeepAliveSilentAudio() }

    @Volatile private var serviceStartElapsedMs = 0L
    @Volatile private var triggerWallTime = 0L
    private var isForegroundStarted = false
    private var lastForegroundHasUsage = false
    private var lastForegroundHasSecureSettings = false

    @Volatile private var hasSeenInstaPayActive = false
    @Volatile private var persistedSeenInstaActive = false
    @Volatile private var isRestoring = false
    @Volatile private var isCleaningUp = false

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (isRestoring || isCleaningUp) return

            if (!AccessibilityHelper.isWatchdogActive(this@InstaPayWatchdogService) ||
                AccessibilityHelper.isUserManuallyDisabled(this@InstaPayWatchdogService)
            ) {
                mainHandler.post { cleanupAndStop() }
                return
            }

            val elapsed = (SystemClock.elapsedRealtime() - serviceStartElapsedMs).coerceAtLeast(0L)
            if (elapsed >= MAX_WATCH_DURATION_MS) {
                Log.w(TAG, "Watchdog max duration reached -> restoring service.")
                mainHandler.post { restoreAccessibilityService() }
                return
            }

            // Pause polling completely while screen is OFF to save CPU & battery;
            // watchdogReceiver wakes checkRunnable immediately on ACTION_SCREEN_ON / ACTION_USER_PRESENT.
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) {
                return
            }

            if (!AccessibilityHelper.hasUsageStatsPermission(this@InstaPayWatchdogService)) {
                // Without Usage Access we cannot poll exit events; wait for manual notification tap or safety cap
                pollerHandler?.postDelayed(this, 10_000L)
                return
            }

            if (!isInstaPayStillActive()) {
                Log.w(TAG, "InstaPay exited! Restoring 3-Finger Shot NOW...")
                mainHandler.post { restoreAccessibilityService() }
                return
            }

            pollerHandler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private fun ensurePoller(): Handler {
        val existing = pollerHandler
        if (existing != null && pollerThread?.isAlive == true) {
            return existing
        }
        val thread = HandlerThread("WatchdogPoller").apply { start() }
        pollerThread = thread
        return Handler(thread.looper).also { pollerHandler = it }
    }

    private fun stopPoller() {
        pollerHandler?.removeCallbacksAndMessages(null)
        pollerHandler = null
        pollerThread?.quitSafely()
        pollerThread = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.w(TAG, "InstaPayWatchdog (:watchdog) onCreate")
        ensurePoller()
        if (!startForegroundNotification(hasUsageAccess = AccessibilityHelper.hasUsageStatsPermission(this))) {
            Log.e(TAG, "Unable to enter foreground in onCreate; stopping cleanly")
            stopSelf()
            return
        }
        registerWatchdogReceivers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasUsage = AccessibilityHelper.hasUsageStatsPermission(this)
        val hasSecureSettings = AccessibilityHelper.hasSecureSettingsPermission(this)
        // Only invoke startForeground() if not already started (avoids duplicate cold-start call)
        // or if notification text/intent needs updating due to permission changes.
        if (!isForegroundStarted ||
            lastForegroundHasUsage != hasUsage ||
            lastForegroundHasSecureSettings != hasSecureSettings
        ) {
            if (!startForegroundNotification(hasUsageAccess = hasUsage)) {
                Log.e(TAG, "Unable to enter foreground in onStartCommand; stopping cleanly")
                cleanupAndStop()
                return START_NOT_STICKY
            }
        }

        if (action == ACTION_CANCEL_WATCH) {
            AccessibilityHelper.setWatchdogActive(this, false)
            cleanupAndStop()
            return START_NOT_STICKY
        }

        if (action == ACTION_FORCE_RESTORE) {
            Log.w(TAG, "User tapped notification -> forcing immediate restore")
            AccessibilityHelper.setWatchdogActive(this, false)
            if (!hasSecureSettings) {
                try {
                    sendBroadcast(
                        Intent(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT).apply {
                            setPackage(packageName)
                        },
                        AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                    )
                } catch (_: Exception) {}
                if (!AccessibilityHelper.isServiceBound(applicationContext)) {
                    showManualResumeNotification()
                }
                cleanupAndStop()
                return START_NOT_STICKY
            }
            restoreAccessibilityService()
            return START_NOT_STICKY
        }

        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()

        if (action == ACTION_START_WATCH) {
            // Fresh watch session initiated right as InstaPay opened
            mainHandler.removeCallbacksAndMessages(null)
            ensurePoller().removeCallbacksAndMessages(null)
            isRestoring = false
            isCleaningUp = false

            serviceStartElapsedMs = nowElapsed
            triggerWallTime = intent.getLongExtra(EXTRA_TRIGGER_WALL_TIME, nowWall)
            val reason = intent.getStringExtra(EXTRA_TRIGGER_REASON) ?: "start"
            // Include "connect:" so services paused from onServiceConnected never hit the 5s false-alarm restore loop!
            hasSeenInstaPayActive = reason.startsWith("pkg:") ||
                reason.startsWith("poller:") ||
                reason.startsWith("connect:")
            persistedSeenInstaActive = hasSeenInstaPayActive

            AccessibilityHelper.setWatchdogActive(this, true)
            prefs.edit()
                .putLong(KEY_TRIGGER_WALL_TIME, triggerWallTime)
                .putLong(KEY_START_WALL_TIME, nowWall)
                .putBoolean(KEY_SEEN_INSTA_ACTIVE, hasSeenInstaPayActive)
                .apply()

            // Start strictly capped 3-minute keep-alive ONLY when Usage Access is granted and a fresh session starts
            if (hasUsage) {
                startKeepAliveSilentAudioOnce()
                scheduleNextHeartbeat()
            }

            Log.w(
                TAG,
                "Watchdog session active (reason=$reason, hasUsage=$hasUsage, seenInsta=$hasSeenInstaPayActive)"
            )
            ensurePoller().postDelayed(checkRunnable, POLL_INTERVAL_MS)
            return START_STICKY
        }

        // Sticky restart (intent == null) or ACTION_HEARTBEAT_TICK
        if (isRestoring || isCleaningUp) return START_NOT_STICKY

        val watchActive = AccessibilityHelper.isWatchdogActive(this)
        if (!watchActive || AccessibilityHelper.isUserManuallyDisabled(this)) {
            cleanupAndStop()
            return START_NOT_STICKY
        }

        if (triggerWallTime == 0L) {
            triggerWallTime = prefs.getLong(KEY_TRIGGER_WALL_TIME, nowWall - 15_000L)
        }
        if (serviceStartElapsedMs == 0L) {
            val savedStartWall = prefs.getLong(KEY_START_WALL_TIME, nowWall)
            val alreadyElapsed = (nowWall - savedStartWall).coerceIn(0L, MAX_WATCH_DURATION_MS)
            serviceStartElapsedMs = (nowElapsed - alreadyElapsed).coerceAtLeast(0L)
        }
        if (!hasSeenInstaPayActive) {
            hasSeenInstaPayActive = prefs.getBoolean(KEY_SEEN_INSTA_ACTIVE, true)
            persistedSeenInstaActive = hasSeenInstaPayActive
        }

        if (hasUsage) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm == null || pm.isInteractive) {
                scheduleNextHeartbeat()
            }
        }
        val poller = ensurePoller()
        poller.removeCallbacks(checkRunnable)
        poller.post(checkRunnable)
        return START_STICKY
    }

    /**
     * Bounded zero-volume 48kHz static AudioTrack active ONLY once per session (<= 3 min strict cap)
     * so Transsion's Usf_Hiber never freezes :watchdog mid-session, and NEVER reset by heartbeats.
     */
    private fun startKeepAliveSilentAudioOnce() {
        stopKeepAliveSilentAudio()
        mainHandler.postDelayed(stopSilentAudioRunnable, SILENT_AUDIO_CAP_MS)
        try {
            val sampleRate = 48000
            val numFrames = sampleRate / 2
            val byteCount = numFrames * 4
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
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
            keepAliveAudioTrack = track
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog silent keep-alive unavailable: ${e.message}")
            stopKeepAliveSilentAudio()
        }
    }

    private fun stopKeepAliveSilentAudio() {
        mainHandler.removeCallbacks(stopSilentAudioRunnable)
        val track = keepAliveAudioTrack ?: return
        keepAliveAudioTrack = null
        try { track.pause() } catch (_: Exception) {}
        try { track.stop() } catch (_: Exception) {}
        try { track.release() } catch (_: Exception) {}
    }

    private fun acquireRestoreWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Fasha:InstaPayWatchdogLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(10_000L)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire watchdog WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
    }

    private fun startForegroundNotification(hasUsageAccess: Boolean): Boolean {
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    getString(R.string.notif_watchdog_channel),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.notif_watchdog_desc)
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }

            val hasSecureSettings = AccessibilityHelper.hasSecureSettingsPermission(this)
            val contentPi = if (hasSecureSettings) {
                val restoreIntent = Intent(this, InstaPayWatchdogService::class.java).apply {
                    action = ACTION_FORCE_RESTORE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(
                        this,
                        7702,
                        restoreIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                } else {
                    PendingIntent.getService(
                        this,
                        7702,
                        restoreIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                }
            } else {
                // Direct Activity PendingIntent avoids Android 12-16 notification trampoline restrictions
                val settingsIntent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                PendingIntent.getActivity(
                    this,
                    7703,
                    settingsIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            val notifBuilder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, NOTIF_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }

            val text = if (hasUsageAccess) {
                getString(R.string.notif_watchdog_active_auto)
            } else {
                getString(R.string.notif_watchdog_active_manual)
            }

            val notification = notifBuilder
                .setSmallIcon(R.drawable.ic_tile_screenshot)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, 0)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            isForegroundStarted = true
            lastForegroundHasUsage = hasUsageAccess
            lastForegroundHasSecureSettings = hasSecureSettings
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to startForeground watchdog notification", e)
            false
        }
    }

    private fun showManualResumeNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NOTIF_MANUAL_RESUME_CHANNEL_ID,
                    getString(R.string.notif_watchdog_resume_title),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = getString(R.string.notif_watchdog_resume_text)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
            val settingsIntent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                this,
                7704,
                settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, NOTIF_MANUAL_RESUME_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notif = builder
                .setSmallIcon(R.drawable.ic_tile_screenshot)
                .setContentTitle(getString(R.string.notif_watchdog_resume_title))
                .setContentText(getString(R.string.notif_watchdog_resume_text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_RESUME_PROMPT_ID, notif)
        } catch (e: Exception) {
            Log.w(TAG, "Failed posting manual resume notification: ${e.message}")
        }
    }

    private fun scheduleNextHeartbeat() {
        if (isRestoring || isCleaningUp) return
        if (!AccessibilityHelper.hasUsageStatsPermission(this)) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(this, WatchdogHeartbeatReceiver::class.java).apply {
                action = ACTION_HEARTBEAT_TICK
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            }
            val pi = PendingIntent.getBroadcast(
                this,
                8821,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // Schedule 25s heartbeat while screen is ON
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 25_000L,
                    pi
                )
            } else {
                am.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 25_000L,
                    pi
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Heartbeat schedule warning: ${e.message}")
        }
    }

    private fun cancelHeartbeat() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(this, WatchdogHeartbeatReceiver::class.java).apply {
                action = ACTION_HEARTBEAT_TICK
            }
            val pi = PendingIntent.getBroadcast(
                this,
                8821,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                am.cancel(pi)
                pi.cancel()
            }
        } catch (_: Exception) {}
    }

    private var receiversRegistered = false
    private val watchdogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isRestoring || isCleaningUp) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    pollerHandler?.removeCallbacks(checkRunnable)
                    stopKeepAliveSilentAudio()
                    cancelHeartbeat()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    scheduleNextHeartbeat()
                    val poller = ensurePoller()
                    poller.removeCallbacks(checkRunnable)
                    poller.post(checkRunnable)
                }
            }
        }
    }

    private fun registerWatchdogReceivers() {
        if (receiversRegistered) return
        try {
            val sysFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(watchdogReceiver, sysFilter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(watchdogReceiver, sysFilter)
            }
            receiversRegistered = true
        } catch (e: Exception) {
            Log.e(TAG, "Error registering watchdog receivers", e)
        }
    }

    private fun isSystemOrOverlayEvent(pkg: String, cls: String?): Boolean {
        val l = pkg.lowercase()
        val c = cls?.lowercase() ?: ""

        if (l == "android") {
            return c.contains("chooser") ||
                c.contains("resolver") ||
                c.contains("biometric") ||
                c.contains("credential") ||
                c.contains("confirm") ||
                c.contains("grant") ||
                c.contains("applock")
        }

        if (l == packageName.lowercase() ||
            l == "com.android.systemui" ||
            l == "com.google.android.gms" ||
            l == "com.fasha.keyboard"
        ) {
            return true
        }

        if (l == "com.android.settings" && (
                c.contains("confirmdevicecredential") ||
                c.contains("confirmlock") ||
                c.contains("biometric") ||
                c.contains("fingerprint") ||
                c.contains("password") ||
                c.contains("credential") ||
                c.contains("chooselock") ||
                c.contains("applock") ||
                c.contains("usbdialog") ||
                c.contains("usbmtp") ||
                c.contains("chooser") ||
                c.contains("dialog")
            )
        ) {
            return true
        }

        return l.contains("biometric") ||
            l.contains("fingerprint") ||
            l.contains("facelock") ||
            l.contains("faceunlock") ||
            l.contains("faceid") ||
            l.contains("applock") ||
            l.contains("keyguard") ||
            l.contains("permissioncontroller") ||
            l.contains("packageinstaller") ||
            l.contains("intentresolver") ||
            l.contains("credentialmanager") ||
            l.contains("autofill") ||
            l.contains("documentsui") ||
            l.contains("photopicker") ||
            l.contains("mediaprovider") ||
            l.contains("inputmethod") ||
            l.contains("keyboard") ||
            l.contains("latinime") ||
            l.contains("gboard") ||
            l.contains("securitycenter") ||
            c.contains("confirmdevicecredential") ||
            c.contains("biometricprompt")
    }

    /**
     * Bounded rolling UsageEvents scan (capped to recent 3 minutes max so Binder cost stays minimal)
     * with per-activity reference counting so Activity recreations never trigger premature restores.
     */
    private fun isInstaPayStillActive(): Boolean {
        if (!AccessibilityHelper.hasUsageStatsPermission(this)) {
            return true
        }

        try {
            val now = System.currentTimeMillis()
            val elapsedSinceStart = (SystemClock.elapsedRealtime() - serviceStartElapsedMs).coerceAtLeast(0L)
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return true

            val queryStart = (triggerWallTime - 10_000L)
                .coerceAtLeast(now - 3 * 60_000L)
                .coerceAtMost(now)

            val events = usm.queryEvents(queryStart, now)
            val activeInstaCounts = HashMap<String, Int>()
            val activeOverlayActivities = HashSet<String>()
            var latestInstaResumedTime = 0L
            var latestInstaStoppedTime = 0L
            var latestOverlayResumedTime = 0L
            var latestOverlayStoppedTime = 0L
            var latestOtherAppPkg: String? = null
            var latestOtherAppResumedTime = 0L

            if (events != null) {
                val event = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    val pkg = event.packageName ?: continue
                    val cls = event.className
                    val ts = event.timeStamp

                    if (AccessibilityHelper.isInstaPayPackage(pkg)) {
                        val actKey = cls ?: pkg
                        when (event.eventType) {
                            UsageEvents.Event.ACTIVITY_RESUMED -> {
                                activeInstaCounts[actKey] = (activeInstaCounts[actKey] ?: 0) + 1
                                activeOverlayActivities.clear()
                                if (ts >= latestInstaResumedTime) {
                                    latestInstaResumedTime = ts
                                }
                                if (ts >= triggerWallTime - 5000L) {
                                    hasSeenInstaPayActive = true
                                }
                            }
                            UsageEvents.Event.ACTIVITY_STOPPED -> {
                                val next = ((activeInstaCounts[actKey] ?: 1) - 1).coerceAtLeast(0)
                                if (next == 0) activeInstaCounts.remove(actKey) else activeInstaCounts[actKey] = next
                                if (ts >= latestInstaStoppedTime) {
                                    latestInstaStoppedTime = ts
                                }
                            }
                        }
                    } else if (isSystemOrOverlayEvent(pkg, cls)) {
                        val ovKey = "$pkg/${cls ?: ""}"
                        when (event.eventType) {
                            UsageEvents.Event.ACTIVITY_RESUMED -> {
                                if (ts >= triggerWallTime - 2000L) {
                                    activeOverlayActivities.add(ovKey)
                                    if (ts >= latestOverlayResumedTime) {
                                        latestOverlayResumedTime = ts
                                    }
                                }
                            }
                            UsageEvents.Event.ACTIVITY_PAUSED,
                            UsageEvents.Event.ACTIVITY_STOPPED -> {
                                activeOverlayActivities.remove(ovKey)
                                if (ts >= latestOverlayStoppedTime) {
                                    latestOverlayStoppedTime = ts
                                }
                            }
                        }
                    } else if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                        activeOverlayActivities.clear()
                        if (ts > triggerWallTime && ts >= latestOtherAppResumedTime) {
                            latestOtherAppPkg = pkg
                            latestOtherAppResumedTime = ts
                        }
                    }
                }
            }

            if (hasSeenInstaPayActive && !persistedSeenInstaActive) {
                persistedSeenInstaActive = true
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SEEN_INSTA_ACTIVE, true)
                    .apply()
            }

            if (hasSeenInstaPayActive &&
                latestOtherAppPkg != null &&
                latestOtherAppResumedTime > latestInstaResumedTime &&
                latestOtherAppResumedTime >= latestOverlayResumedTime &&
                (activeInstaCounts.isEmpty() || latestInstaStoppedTime >= latestOtherAppResumedTime - 1500L) &&
                (now - latestOtherAppResumedTime) >= 350L &&
                elapsedSinceStart >= 900L
            ) {
                Log.w(TAG, "Foreground switched to '$latestOtherAppPkg' -> InstaPay closed!")
                return false
            }

            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val isScreenUnlocked = (pm?.isInteractive != false) && (km?.isKeyguardLocked != true)

            val isOverlayCurrentlyUp = activeOverlayActivities.isNotEmpty() &&
                latestOverlayResumedTime > latestOverlayStoppedTime &&
                latestOverlayResumedTime >= latestInstaResumedTime &&
                (now - latestOverlayResumedTime) < 45_000L
            if (isOverlayCurrentlyUp) {
                return true
            }

            if (!isScreenUnlocked) {
                return true
            }

            if (hasSeenInstaPayActive &&
                activeInstaCounts.isEmpty() &&
                latestInstaStoppedTime > latestInstaResumedTime &&
                (now - latestInstaStoppedTime) >= 650L &&
                elapsedSinceStart >= 1200L
            ) {
                Log.w(TAG, "All InstaPay activities stopped while unlocked -> InstaPay closed!")
                return false
            }

            if (!hasSeenInstaPayActive) {
                if (latestOtherAppPkg != null &&
                    latestOtherAppResumedTime > triggerWallTime + 1500L &&
                    (now - latestOtherAppResumedTime) >= 350L
                ) {
                    Log.w(TAG, "Another app '$latestOtherAppPkg' active without InstaPay launching -> restoring!")
                    return false
                }
                if (elapsedSinceStart >= 5_000L) {
                    Log.w(TAG, "5s launch grace expired without InstaPay resuming -> restoring!")
                    return false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error polling InstaPay foreground state", e)
        }
        return true
    }

    private fun restoreAccessibilityService() {
        if (isRestoring) return
        isRestoring = true
        acquireRestoreWakeLock()
        mainHandler.removeCallbacksAndMessages(null)
        pollerHandler?.removeCallbacksAndMessages(null)
        cancelHeartbeat()

        AccessibilityHelper.setWatchdogActive(this, false)

        if (AccessibilityHelper.isUserManuallyDisabled(applicationContext)) {
            cleanupAndStop()
            return
        }

        if (!AccessibilityHelper.hasSecureSettingsPermission(applicationContext)) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS not granted: Broadcasting resume + posting tap-to-resume prompt if unbound")
            try {
                sendBroadcast(
                    Intent(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT).apply {
                        setPackage(packageName)
                    },
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                )
            } catch (_: Exception) {}
            if (!AccessibilityHelper.isServiceBound(applicationContext)) {
                showManualResumeNotification()
            }
            cleanupAndStop()
            return
        }

        Log.w(TAG, "Restoring ThreeFingerAccessibilityService now...")
        AccessibilityHelper.wakeMainProcess(applicationContext)

        if (AccessibilityHelper.isServiceInSecureSettings(applicationContext) &&
            !AccessibilityHelper.isServiceBound(applicationContext)
        ) {
            AccessibilityHelper.forceResetAndEnable(applicationContext)
        } else {
            AccessibilityHelper.setServiceEnabled(applicationContext, true, openSettingsFallback = false)
        }
        try {
            sendBroadcast(
                Intent(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT).apply {
                    setPackage(packageName)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Exception) {}

        var pollTick = 0
        val verifyBindRunnable = object : Runnable {
            override fun run() {
                pollTick++
                val bound = AccessibilityHelper.isServiceBound(applicationContext)
                if (bound) {
                    Log.w(TAG, "ThreeFingerAccessibilityService confirmed BOUND and active!")
                    cleanupAndStop()
                    return
                }

                if (pollTick >= 32) {
                    Log.e(TAG, "Restore bind verification timed out after 8s; leaving enabled in Settings.Secure")
                    AccessibilityHelper.setServiceEnabled(applicationContext, true, openSettingsFallback = false)
                    cleanupAndStop()
                    return
                }

                if (pollTick == 12) {
                    AccessibilityHelper.forceResetAndEnable(applicationContext)
                }

                mainHandler.postDelayed(this, 250L)
            }
        }
        mainHandler.postDelayed(verifyBindRunnable, 200L)
    }

    private fun releaseLocalResources() {
        mainHandler.removeCallbacksAndMessages(null)
        stopPoller()
        if (receiversRegistered) {
            try {
                unregisterReceiver(watchdogReceiver)
            } catch (_: Exception) {}
            receiversRegistered = false
        }
        stopKeepAliveSilentAudio()
        releaseWakeLock()
    }

    private fun cleanupAndStop() {
        if (isCleaningUp) return
        isCleaningUp = true
        isForegroundStarted = false
        cancelHeartbeat()
        AccessibilityHelper.setWatchdogActive(this, false)
        releaseLocalResources()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        val stillWatching = !isRestoring &&
            !isCleaningUp &&
            AccessibilityHelper.isWatchdogActive(this) &&
            !AccessibilityHelper.isUserManuallyDisabled(this)
        releaseLocalResources()
        if (stillWatching) {
            scheduleNextHeartbeat()
        } else {
            cancelHeartbeat()
        }
        Log.w(TAG, "InstaPayWatchdog (:watchdog) onDestroy (isRestoring=$isRestoring, stillWatching=$stillWatching)")
    }
}
