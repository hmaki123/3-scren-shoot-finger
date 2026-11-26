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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manifest-registered receiver in :watchdog process so AlarmManager wakes up :watchdog
 * even if the OEM memory reclaimer kills the process or Android 14/15 blocks FGS start
 * during an InstaPay session. Directly restores AccessibilityService via Settings.Secure
 * without requiring startForegroundService()!
 */
class WatchdogHeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        try {
            if (!AccessibilityHelper.isWatchdogActive(appCtx) ||
                AccessibilityHelper.isUserManuallyDisabled(appCtx)
            ) {
                InstaPayWatchdogService.cancelHeartbeatAlarm(appCtx)
                return
            }

            // If InstaPayWatchdogService is actively polling in this process right now, just
            // keep the safety alarm armed and let the fast 500ms poller handle restoration.
            if (InstaPayWatchdogService.isServiceAliveInProcess &&
                (SystemClock.elapsedRealtime() - InstaPayWatchdogService.lastActivePollElapsedMs) < 3500L
            ) {
                InstaPayWatchdogService.scheduleHeartbeatAlarm(appCtx, delayMs = 15_000L, allowWakeup = true)
                return
            }

            val nowWall = System.currentTimeMillis()
            val triggerWall = AccessibilityHelper.getWatchdogTriggerTime(appCtx)
            val elapsedWall = if (triggerWall > 0L) (nowWall - triggerWall).coerceAtLeast(0L) else 10_000L

            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) {
                if (elapsedWall < InstaPayWatchdogService.MAX_WATCH_DURATION_MS) {
                    // Keep non-wakeup alarm armed so the chain never dies across brief screen locks
                    InstaPayWatchdogService.scheduleHeartbeatAlarm(appCtx, delayMs = 30_000L, allowWakeup = false)
                } else {
                    AccessibilityHelper.setWatchdogActive(appCtx, false)
                    InstaPayWatchdogService.cancelHeartbeatAlarm(appCtx)
                }
                return
            }

            val hasUsage = AccessibilityHelper.hasUsageStatsPermission(appCtx)
            val hasSecure = AccessibilityHelper.hasSecureSettingsPermission(appCtx)

            // Direct zero-FGS restore check whenever Usage Access + WRITE_SECURE_SETTINGS are granted
            if (hasUsage && hasSecure) {
                val timedOut = elapsedWall >= InstaPayWatchdogService.MAX_WATCH_DURATION_MS
                val dynamicLookbackMs = (elapsedWall + 15_000L)
                    .coerceIn(5 * 60_000L, InstaPayWatchdogService.MAX_WATCH_DURATION_MS + 60_000L)
                val instaExited = elapsedWall >= 2500L &&
                    !AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx, lookbackMs = dynamicLookbackMs)
                if (timedOut || instaExited) {
                    Log.w("InstaPayWatchdog", "WatchdogHeartbeatReceiver directly restoring Accessibility (timedOut=$timedOut, elapsed=${elapsedWall}ms)")
                    AccessibilityHelper.setWatchdogActive(appCtx, false)
                    InstaPayWatchdogService.cancelHeartbeatAlarm(appCtx)
                    try { appCtx.stopService(Intent(appCtx, InstaPayWatchdogService::class.java)) } catch (_: Throwable) {}

                    val pendingResult = goAsync()
                    val finished = AtomicBoolean(false)
                    val finishOnce = {
                        if (finished.compareAndSet(false, true)) {
                            try { pendingResult.finish() } catch (_: Throwable) {}
                        }
                    }
                    val mainHandler = Handler(Looper.getMainLooper())
                    mainHandler.postDelayed({ finishOnce() }, 8500L)

                    val restoreStartWall = System.currentTimeMillis()
                    AccessibilityHelper.wakeMainProcess(appCtx)
                    if (AccessibilityHelper.isServiceInSecureSettings(appCtx) &&
                        !AccessibilityHelper.isServiceBound(appCtx)
                    ) {
                        AccessibilityHelper.forceResetAndEnable(appCtx, ignoreInstaPayCheck = true) {
                            finishOnce()
                        }
                    } else {
                        AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
                        mainHandler.postDelayed({
                            try {
                                val confirmedLive = AccessibilityHelper.getServiceConnectedMarkerTime(appCtx) >= restoreStartWall
                                if (!confirmedLive && !AccessibilityHelper.isUserManuallyDisabled(appCtx)) {
                                    AccessibilityHelper.wakeMainProcess(appCtx)
                                    AccessibilityHelper.forceResetAndEnable(appCtx, ignoreInstaPayCheck = true) {
                                        finishOnce()
                                    }
                                } else {
                                    finishOnce()
                                }
                            } catch (_: Throwable) {
                                finishOnce()
                            }
                        }, 3800L)
                    }
                    return
                }
            }

            // InstaPay is still active (or permissions missing): keep alarm armed every 5s
            if (elapsedWall < InstaPayWatchdogService.MAX_WATCH_DURATION_MS) {
                InstaPayWatchdogService.scheduleHeartbeatAlarm(appCtx, delayMs = 5_000L, allowWakeup = true)
            } else {
                AccessibilityHelper.setWatchdogActive(appCtx, false)
                InstaPayWatchdogService.cancelHeartbeatAlarm(appCtx)
                return
            }

            // Best-effort revival of fast-polling service (never required for direct restore above)
            try {
                val svcIntent = Intent(appCtx, InstaPayWatchdogService::class.java).apply {
                    action = InstaPayWatchdogService.ACTION_HEARTBEAT_TICK
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(svcIntent)
                } else {
                    appCtx.startService(svcIntent)
                }
            } catch (t: Throwable) {
                Log.w("InstaPayWatchdog", "Heartbeat FGS revival skipped/denied (direct restore remains active): ${t.message}")
            }
        } catch (t: Throwable) {
            Log.w("InstaPayWatchdog", "WatchdogHeartbeatReceiver error: ${t.message}")
        }
    }
}

/**
 * Isolated (:watchdog process) InstaPay Guardian Service:
 * 1. Runs in a dedicated ":watchdog" process so unbinding ThreeFingerAccessibilityService
 *    never kills or freezes the guardian on Android 12-16 / Infinix XOS (Usf_Hiber).
 * 2. Uses cross-process disk marker flags (never conflicting SharedPreferences) and pauses
 *    polling while screen is OFF to keep battery impact near zero.
 * 3. Uses a strictly capped 3-minute zero-volume keep-alive AudioTrack on Transsion devices
 *    plus an AlarmManager zero-FGS direct-restore failsafe in WatchdogHeartbeatReceiver.
 * 4. Restores ThreeFingerAccessibilityService immediately as soon as InstaPay exits.
 */
class InstaPayWatchdogService : Service() {

    companion object {
        private const val TAG = "InstaPayWatchdog"
        private const val NOTIF_CHANNEL_ID = "fasha_instapay_watchdog"
        private const val NOTIF_MANUAL_RESUME_CHANNEL_ID = "fasha_instapay_manual_resume"
        private const val NOTIF_ID = 7701
        const val NOTIF_RESUME_PROMPT_ID = 7702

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

        const val MAX_WATCH_DURATION_MS = 30 * 60 * 1000L // 30 minutes safety cap
        private const val SILENT_AUDIO_CAP_MS = 3 * 60 * 1000L // Strict 3-minute Transsion Usf_Hiber cap
        private const val POLL_INTERVAL_MS = 500L
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
        private const val USAGE_QUERY_WINDOW_MS = MAX_WATCH_DURATION_MS + 60_000L

        @Volatile var isServiceAliveInProcess = false
        @Volatile var lastActivePollElapsedMs = 0L

        fun scheduleHeartbeatAlarm(
            context: Context,
            delayMs: Long = HEARTBEAT_INTERVAL_MS,
            allowWakeup: Boolean = true
        ) {
            val appCtx = context.applicationContext
            if (!AccessibilityHelper.hasUsageStatsPermission(appCtx)) return
            try {
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val intent = Intent(appCtx, WatchdogHeartbeatReceiver::class.java).apply {
                    action = ACTION_HEARTBEAT_TICK
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                }
                val pi = PendingIntent.getBroadcast(
                    appCtx,
                    8821,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(2_000L)
                val alarmType = if (allowWakeup) {
                    AlarmManager.ELAPSED_REALTIME_WAKEUP
                } else {
                    AlarmManager.ELAPSED_REALTIME
                }
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                if (canExact) {
                    am.setExactAndAllowWhileIdle(alarmType, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(alarmType, triggerAt, pi)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Heartbeat schedule warning: ${e.message}")
            }
        }

        fun cancelHeartbeatAlarm(context: Context) {
            val appCtx = context.applicationContext
            try {
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val intent = Intent(appCtx, WatchdogHeartbeatReceiver::class.java).apply {
                    action = ACTION_HEARTBEAT_TICK
                }
                val pi = PendingIntent.getBroadcast(
                    appCtx,
                    8821,
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            } catch (_: Throwable) {}
        }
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
            lastActivePollElapsedMs = SystemClock.elapsedRealtime()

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

            if (!isInstaPayStillActive(usagePermissionAlreadyVerified = true)) {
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
        isServiceAliveInProcess = true
        Log.w(TAG, "InstaPayWatchdog (:watchdog) onCreate")
        ensurePoller()
        startForegroundNotification(hasUsageAccess = AccessibilityHelper.hasUsageStatsPermission(this))
        registerWatchdogReceivers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasUsage = AccessibilityHelper.hasUsageStatsPermission(this)
        val hasSecureSettings = AccessibilityHelper.hasSecureSettingsPermission(this)
        // Attempt foreground promotion; if Android 14/15 denies FGS from background, NEVER wipe
        // out the watchdog flag or stop polling — keep polling & arm WatchdogHeartbeatReceiver!
        if (!isForegroundStarted ||
            lastForegroundHasUsage != hasUsage ||
            lastForegroundHasSecureSettings != hasSecureSettings
        ) {
            val fgOk = startForegroundNotification(hasUsageAccess = hasUsage)
            if (!fgOk) {
                Log.w(TAG, "FGS notification denied in onStartCommand — handing off to AlarmManager direct restorer cleanly")
                if (action == ACTION_START_WATCH) {
                    val trigger = intent.getLongExtra(EXTRA_TRIGGER_WALL_TIME, System.currentTimeMillis())
                    AccessibilityHelper.setWatchdogActive(this, true)
                    AccessibilityHelper.saveWatchdogTriggerTime(this, trigger)
                }
                if (hasUsage && AccessibilityHelper.isWatchdogActive(this)) {
                    scheduleHeartbeatAlarm(this, delayMs = 4_000L, allowWakeup = true)
                }
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (!receiversRegistered) {
                registerWatchdogReceivers()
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
            AccessibilityHelper.saveWatchdogTriggerTime(this, triggerWallTime)
            prefs.edit()
                .putLong(KEY_TRIGGER_WALL_TIME, triggerWallTime)
                .putLong(KEY_START_WALL_TIME, nowWall)
                .putBoolean(KEY_SEEN_INSTA_ACTIVE, hasSeenInstaPayActive)
                .apply()

            if (hasUsage) {
                if (DeviceCompatHelper.isTranssionDevice()) {
                    startKeepAliveSilentAudioOnce()
                }
                scheduleNextHeartbeat(delayMs = if (isForegroundStarted) HEARTBEAT_INTERVAL_MS else 5_000L)
            }

            Log.w(
                TAG,
                "Watchdog session active (reason=$reason, fg=$isForegroundStarted, hasUsage=$hasUsage, seenInsta=$hasSeenInstaPayActive)"
            )
            lastActivePollElapsedMs = nowElapsed
            ensurePoller().postDelayed(checkRunnable, POLL_INTERVAL_MS)
            return START_STICKY
        }

        // Sticky restart (intent == null) or ACTION_HEARTBEAT_TICK
        if (isCleaningUp) {
            isForegroundStarted = false
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (_: Throwable) {}
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (isRestoring) return START_NOT_STICKY

        val watchActive = AccessibilityHelper.isWatchdogActive(this)
        if (!watchActive || AccessibilityHelper.isUserManuallyDisabled(this)) {
            cleanupAndStop()
            return START_NOT_STICKY
        }

        if (triggerWallTime == 0L) {
            val diskTrigger = AccessibilityHelper.getWatchdogTriggerTime(this)
            triggerWallTime = if (diskTrigger > 0L) {
                diskTrigger
            } else {
                prefs.getLong(KEY_TRIGGER_WALL_TIME, nowWall - 15_000L)
            }
        }
        if (serviceStartElapsedMs == 0L) {
            val savedStartWall = prefs.getLong(KEY_START_WALL_TIME, triggerWallTime.takeIf { it > 0L } ?: nowWall)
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
                scheduleNextHeartbeat(delayMs = if (isForegroundStarted) HEARTBEAT_INTERVAL_MS else 5_000L)
            }
        }
        val poller = ensurePoller()
        poller.removeCallbacks(checkRunnable)
        poller.post(checkRunnable)
        return START_STICKY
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

            notifBuilder
                .setSmallIcon(R.drawable.ic_tile_screenshot)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                notifBuilder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            val notification = notifBuilder.build()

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
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to startForeground watchdog notification", t)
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

    /**
     * Bounded zero-volume 48kHz static AudioTrack active ONLY on Transsion/Infinix devices during
     * an active InstaPay watch session (strict <= 3 min cap, 0% idle battery) so Transsion's
     * Usf_Hiber never freezes :watchdog mid-session.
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
        } catch (t: Throwable) {
            Log.w(TAG, "Watchdog silent keep-alive unavailable: ${t.message}")
            stopKeepAliveSilentAudio()
        }
    }

    private fun stopKeepAliveSilentAudio() {
        mainHandler.removeCallbacks(stopSilentAudioRunnable)
        val track = keepAliveAudioTrack ?: return
        keepAliveAudioTrack = null
        try { track.pause() } catch (_: Throwable) {}
        try { track.stop() } catch (_: Throwable) {}
        try { track.release() } catch (_: Throwable) {}
    }

    private fun scheduleNextHeartbeat(delayMs: Long = HEARTBEAT_INTERVAL_MS) {
        if (isRestoring || isCleaningUp) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val interactive = pm == null || pm.isInteractive
        scheduleHeartbeatAlarm(
            context = this,
            delayMs = if (interactive) delayMs else 30_000L,
            allowWakeup = interactive
        )
    }

    private fun cancelHeartbeat() {
        cancelHeartbeatAlarm(this)
    }

    private var receiversRegistered = false
    private val watchdogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isRestoring || isCleaningUp) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    pollerHandler?.removeCallbacks(checkRunnable)
                    stopKeepAliveSilentAudio()
                    scheduleNextHeartbeat(delayMs = 30_000L)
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
        return AccessibilityHelper.isOverlayOrTransientEvent(pkg, cls, packageName)
    }

    /**
     * Bounded rolling UsageEvents scan (5-minute window) with ACTIVITY_PAUSED fallback so
     * Recents swipe-kills, stale SplashActivity counts, or direct switches to MainActivity /
     * Accessibility Settings ALWAYS trigger reliable restore when InstaPay exits.
     */
    private fun isInstaPayStillActive(usagePermissionAlreadyVerified: Boolean = false): Boolean {
        if (!usagePermissionAlreadyVerified && !AccessibilityHelper.hasUsageStatsPermission(this)) {
            return true
        }

        try {
            val now = System.currentTimeMillis()
            val elapsedSinceStart = (SystemClock.elapsedRealtime() - serviceStartElapsedMs).coerceAtLeast(0L)
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return true

            val queryStart = (triggerWallTime - 10_000L)
                .coerceAtLeast(now - USAGE_QUERY_WINDOW_MS)
                .coerceAtMost(now)

            val events = usm.queryEvents(queryStart, now)
            val activeInstaCounts = HashMap<String, Int>()
            val activeOverlayActivities = HashSet<String>()
            var latestInstaResumedTime = 0L
            var latestInstaPausedTime = 0L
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
                            UsageEvents.Event.ACTIVITY_PAUSED -> {
                                if (ts >= latestInstaPausedTime) {
                                    latestInstaPausedTime = ts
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
                        if (ts >= triggerWallTime - 1500L && ts >= latestOtherAppResumedTime) {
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
                (activeInstaCounts.isEmpty() ||
                    latestInstaStoppedTime >= latestOtherAppResumedTime - 1500L ||
                    latestInstaPausedTime >= latestInstaResumedTime ||
                    (now - latestOtherAppResumedTime) >= 1000L) &&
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

            val instaExitedWhileUnlocked = hasSeenInstaPayActive && (
                (activeInstaCounts.isEmpty() &&
                    latestInstaStoppedTime > latestInstaResumedTime &&
                    (now - latestInstaStoppedTime) >= 650L) ||
                (latestInstaPausedTime > latestInstaResumedTime &&
                    (now - latestInstaPausedTime) >= 1800L)
            )
            if (instaExitedWhileUnlocked && elapsedSinceStart >= 1200L) {
                Log.w(TAG, "All InstaPay activities stopped/paused while unlocked -> InstaPay closed!")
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
        val restoreStartWall = System.currentTimeMillis()
        AccessibilityHelper.wakeMainProcess(applicationContext)

        if (AccessibilityHelper.isServiceInSecureSettings(applicationContext) &&
            !AccessibilityHelper.isServiceBound(applicationContext)
        ) {
            AccessibilityHelper.forceResetAndEnable(applicationContext, ignoreInstaPayCheck = true)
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
                val confirmedLive = AccessibilityHelper.getServiceConnectedMarkerTime(applicationContext) >= restoreStartWall
                if (confirmedLive) {
                    Log.w(TAG, "ThreeFingerAccessibilityService confirmed LIVE in :main!")
                    cleanupAndStop()
                    return
                }

                if (pollTick >= 40) {
                    Log.e(TAG, "Restore bind verification timed out after 10s; leaving enabled in Settings.Secure")
                    AccessibilityHelper.setServiceEnabled(applicationContext, true, openSettingsFallback = false)
                    cleanupAndStop()
                    return
                }

                // Wait ~4.5s (pollTick=18) before issuing a fallback OFF->ON reset so we NEVER abort
                // a legitimate cold process startup & onServiceConnected() mid-bind on Android 15/16!
                if (pollTick == 18) {
                    Log.w(TAG, "Service not yet confirmed live at tick=$pollTick -> forcing wake + OFF->ON reset")
                    AccessibilityHelper.wakeMainProcess(applicationContext)
                    AccessibilityHelper.forceResetAndEnable(applicationContext, ignoreInstaPayCheck = true)
                }

                mainHandler.postDelayed(this, 250L)
            }
        }
        mainHandler.postDelayed(verifyBindRunnable, 200L)
    }

    private fun releaseLocalResources() {
        mainHandler.removeCallbacksAndMessages(null)
        stopPoller()
        stopKeepAliveSilentAudio()
        if (receiversRegistered) {
            try {
                unregisterReceiver(watchdogReceiver)
            } catch (_: Exception) {}
            receiversRegistered = false
        }
        releaseWakeLock()
    }

    private fun cleanupAndStop() {
        if (isCleaningUp) return
        isCleaningUp = true
        isForegroundStarted = false
        isServiceAliveInProcess = false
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
        isServiceAliveInProcess = false
        val stillWatching = !isRestoring &&
            !isCleaningUp &&
            AccessibilityHelper.isWatchdogActive(this) &&
            !AccessibilityHelper.isUserManuallyDisabled(this)
        releaseLocalResources()
        if (stillWatching) {
            scheduleNextHeartbeat(delayMs = 5_000L)
        } else {
            cancelHeartbeat()
        }
        Log.w(TAG, "InstaPayWatchdog (:watchdog) onDestroy (isRestoring=$isRestoring, stillWatching=$stillWatching)")
    }
}
