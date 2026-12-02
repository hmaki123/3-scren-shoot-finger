package com.fasha.threefingershot

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * 100% Notification-free InstaPay Watchdog Coordinator (Android 15+ background-safe).
 *
 * Replaces Foreground Service notifications with a silent JobScheduler + AlarmManager guardian
 * in `:watchdog` that NEVER posts a status-bar notification and NEVER throws
 * `ForegroundServiceStartNotAllowedException` when waking from OEM kills.
 */
object InstaPayWatchdogJobHelper {
    private const val TAG = "InstaPayWatchdogJob"
    private const val JOB_ID_WATCH = 9450
    private const val REQ_HEARTBEAT = 8821

    fun startWatch(context: Context, triggerWallTime: Long, reason: String) {
        val appCtx = context.applicationContext
        val nowWall = System.currentTimeMillis()
        val seenInsta = reason.startsWith("pkg:") ||
            reason.startsWith("poller:") ||
            reason.startsWith("connect:") ||
            reason.startsWith("launch:")
        AccessibilityHelper.setWatchdogActive(appCtx, true, wallTimeMs = nowWall)
        try {
            appCtx.getSharedPreferences(InstaPayWatchdogService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong("trigger_wall_time", triggerWallTime)
                .putLong("start_wall_time", nowWall)
                .putBoolean("seen_insta_active", seenInsta)
                .apply()
        } catch (_: Exception) {}
        scheduleImmediateJob(appCtx)
        scheduleHeartbeatAlarm(appCtx, delayMs = 25_000L)
    }

    fun scheduleImmediateJob(context: Context, minLatencyMs: Long = 0L) {
        val appCtx = context.applicationContext
        if (!AccessibilityHelper.isWatchdogActive(appCtx) ||
            AccessibilityHelper.isUserManuallyDisabled(appCtx)
        ) {
            return
        }
        try {
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val builder = JobInfo.Builder(
                JOB_ID_WATCH,
                ComponentName(appCtx, InstaPayWatchdogJobService::class.java)
            )
            if (minLatencyMs > 0L) {
                builder.setMinimumLatency(minLatencyMs)
                builder.setOverrideDeadline(minLatencyMs + 1500L)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        builder.setExpedited(true)
                    } catch (_: Exception) {
                        builder.setOverrideDeadline(200L)
                    }
                } else {
                    builder.setOverrideDeadline(200L)
                }
            }
            try {
                js.schedule(builder.build())
            } catch (_: Exception) {
                val fallback = JobInfo.Builder(
                    JOB_ID_WATCH,
                    ComponentName(appCtx, InstaPayWatchdogJobService::class.java)
                )
                if (minLatencyMs > 0L) {
                    fallback.setMinimumLatency(minLatencyMs)
                    fallback.setOverrideDeadline(minLatencyMs + 1500L)
                } else {
                    fallback.setOverrideDeadline(200L)
                }
                js.schedule(fallback.build())
            }
        } catch (e: Exception) {
            Log.w(TAG, "scheduleImmediateJob failed: ${e.message}")
        }
    }

    fun scheduleHeartbeatAlarm(context: Context, delayMs: Long = 30_000L) {
        val appCtx = context.applicationContext
        if (!AccessibilityHelper.isWatchdogActive(appCtx) ||
            AccessibilityHelper.isUserManuallyDisabled(appCtx)
        ) {
            return
        }
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(appCtx, WatchdogHeartbeatReceiver::class.java).apply {
                action = InstaPayWatchdogService.ACTION_HEARTBEAT_TICK
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                REQ_HEARTBEAT,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceIn(5_000L, 60_000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    am.setWindow(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, 2_000L, pi)
                } catch (_: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (e: Exception) {
            Log.w(TAG, "scheduleHeartbeatAlarm warning: ${e.message}")
        }
    }

    fun cancelHeartbeatAlarm(context: Context) {
        val appCtx = context.applicationContext
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(appCtx, WatchdogHeartbeatReceiver::class.java).apply {
                action = InstaPayWatchdogService.ACTION_HEARTBEAT_TICK
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                REQ_HEARTBEAT,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                am.cancel(pi)
                pi.cancel()
            }
        } catch (_: Exception) {}
    }

    fun cancelWatchJobOnly(context: Context) {
        val appCtx = context.applicationContext
        try {
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            js?.cancel(JOB_ID_WATCH)
        } catch (_: Exception) {}
    }

    fun cancelWatch(context: Context) {
        val appCtx = context.applicationContext
        AccessibilityHelper.setWatchdogActive(appCtx, false)
        cancelHeartbeatAlarm(appCtx)
        cancelWatchJobOnly(appCtx)
    }
}

/**
 * Manifest-registered receiver in :watchdog process so AlarmManager wakes up :watchdog
 * even if XOS kills the process during an InstaPay session — 100% notification-free and
 * Android 15 background-safe (uses JobScheduler / direct restore, NEVER startForegroundService!).
 */
class WatchdogHeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        if (!AccessibilityHelper.isWatchdogActive(appCtx) ||
            AccessibilityHelper.isUserManuallyDisabled(appCtx)
        ) {
            InstaPayWatchdogJobHelper.cancelWatch(appCtx)
            return
        }
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive != false

        // Fast-path: if InstaPay already closed while :watchdog was killed or frozen by XOS,
        // ALWAYS restore immediately even if the screen is currently OFF!
        val isSiblingExit = intent?.action == InstaPayWatchdogService.ACTION_SIBLING_INSTAPAY_EXIT
        val watchStart = AccessibilityHelper.getWatchdogStartWallTime(appCtx)
        val elapsed = if (watchStart > 0L) (System.currentTimeMillis() - watchStart).coerceAtLeast(0L) else 60_000L
        val lookbackMs = (elapsed + 60_000L).coerceIn(10 * 60_000L, 35 * 60_000L)
        val minElapsedMs = if (isSiblingExit) 1_200L else 6_000L
        val instaStillOpen = AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx, lookbackMs = lookbackMs)
        if (!instaStillOpen && elapsed >= minElapsedMs && AccessibilityHelper.hasSecureSettingsPermission(appCtx)) {
            val pending = goAsync()
            val wl = try {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fasha:HeartbeatRestore")?.apply {
                    setReferenceCounted(false)
                    acquire(6_000L)
                }
            } catch (_: Exception) { null }
            Log.w("InstaPayWatchdog", "Watchdog receiver detected InstaPay exited (sibling=$isSiblingExit) -> restoring NOW")
            InstaPayWatchdogJobHelper.cancelWatch(appCtx)
            try { appCtx.stopService(Intent(appCtx, InstaPayWatchdogService::class.java)) } catch (_: Exception) {}
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(7701)
            } catch (_: Exception) {}
            ServiceKeepAliveHelper.scheduleImmediateReviveCheck(appCtx, delayMs = 3500L)
            try {
                AccessibilityHelper.forceResetAndEnable(appCtx, ignoreInstaPayCheck = true) {
                    try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                    try { pending.finish() } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                try { pending.finish() } catch (_: Exception) {}
            }
            return
        }
        if (!isInteractive) {
            return
        }

        // Otherwise schedule the silent JobService (100% legal from background on Android 15, ZERO notifications!)
        InstaPayWatchdogJobHelper.scheduleImmediateJob(appCtx)
        InstaPayWatchdogJobHelper.scheduleHeartbeatAlarm(appCtx, delayMs = 25_000L)
    }
}

/**
 * Notification-free silent JobService in `:watchdog` that monitors InstaPay exit via UsageStats
 * and restores ThreeFingerAccessibilityService automatically with ZERO status-bar notifications.
 */
class InstaPayWatchdogJobService : JobService() {
    companion object {
        private const val TAG = "InstaPayWatchdogJob"
        private const val POLL_INTERVAL_MS = 1200L
        private const val MAX_WATCH_DURATION_MS = 30 * 60 * 1000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollerThread: HandlerThread? = null
    @Volatile private var pollerHandler: Handler? = null
    @Volatile private var activeParams: JobParameters? = null
    @Volatile private var isRestoring = false
    @Volatile private var isStopped = false
    private var watchStartWall = 0L
    private var receiversRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isRestoring || isStopped) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    pollerHandler?.removeCallbacks(pollRunnable)
                    InstaPayWatchdogJobHelper.cancelHeartbeatAlarm(applicationContext)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    InstaPayWatchdogJobHelper.scheduleHeartbeatAlarm(applicationContext, 25_000L)
                    pollerHandler?.removeCallbacks(pollRunnable)
                    pollerHandler?.post(pollRunnable)
                }
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isRestoring || isStopped) return
            val appCtx = applicationContext
            if (!AccessibilityHelper.isWatchdogActive(appCtx) ||
                AccessibilityHelper.isUserManuallyDisabled(appCtx)
            ) {
                mainHandler.post { finishCleanly(reschedule = false) }
                return
            }
            val nowWall = System.currentTimeMillis()
            val elapsed = (nowWall - watchStartWall).coerceAtLeast(0L)
            if (elapsed >= MAX_WATCH_DURATION_MS) {
                Log.w(TAG, "Silent watchdog 30m cap reached -> restoring")
                mainHandler.post { performSilentRestore() }
                return
            }
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isInteractive = pm?.isInteractive != false
            if (!AccessibilityHelper.hasUsageStatsPermission(appCtx)) {
                if (isInteractive) pollerHandler?.postDelayed(this, 10_000L)
                return
            }
            val lookbackMs = (elapsed + 60_000L).coerceIn(10 * 60_000L, 35 * 60_000L)
            val instaActive = AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx, lookbackMs = lookbackMs)
            if (!instaActive && elapsed >= 1500L) {
                Log.w(TAG, "InstaPay exited -> restoring ThreeFingerAccessibilityService silently!")
                mainHandler.post { performSilentRestore() }
                return
            }
            if (!isInteractive) {
                return
            }
            pollerHandler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val appCtx = applicationContext
        if (!AccessibilityHelper.isWatchdogActive(appCtx) ||
            AccessibilityHelper.isUserManuallyDisabled(appCtx)
        ) {
            InstaPayWatchdogJobHelper.cancelWatch(appCtx)
            return false
        }
        activeParams = params
        isRestoring = false
        isStopped = false
        val savedStart = AccessibilityHelper.getWatchdogStartWallTime(appCtx)
        watchStartWall = if (savedStart > 0L) savedStart else System.currentTimeMillis()
        registerScreenReceiver()
        InstaPayWatchdogJobHelper.scheduleHeartbeatAlarm(appCtx, 25_000L)
        val thread = HandlerThread("SilentInstaPayPoller").apply { start() }
        pollerThread = thread
        val h = Handler(thread.looper).also { pollerHandler = it }
        h.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        Log.w(TAG, "Silent InstaPay Watchdog Job started (0 notifications)")
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        isStopped = true
        cleanupThreads()
        val stillWatching = !isRestoring &&
            AccessibilityHelper.isWatchdogActive(applicationContext) &&
            !AccessibilityHelper.isUserManuallyDisabled(applicationContext)
        if (stillWatching) {
            InstaPayWatchdogJobHelper.scheduleHeartbeatAlarm(applicationContext, 10_000L)
        }
        return stillWatching
    }

    private fun performSilentRestore() {
        if (isRestoring) return
        isRestoring = true
        val appCtx = applicationContext
        pollerHandler?.removeCallbacksAndMessages(null)
        InstaPayWatchdogJobHelper.cancelHeartbeatAlarm(appCtx)
        AccessibilityHelper.setWatchdogActive(appCtx, false)

        if (AccessibilityHelper.isUserManuallyDisabled(appCtx)) {
            finishCleanly(reschedule = false)
            return
        }
        if (!AccessibilityHelper.hasSecureSettingsPermission(appCtx)) {
            try {
                sendBroadcast(
                    Intent(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT).apply {
                        setPackage(packageName)
                    },
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                )
            } catch (_: Exception) {}
            finishCleanly(reschedule = false)
            return
        }

        val restoreStartWall = System.currentTimeMillis()
        AccessibilityHelper.recordResetAttempt(appCtx, restoreStartWall)
        AccessibilityHelper.wakeMainProcess(appCtx)
        if (AccessibilityHelper.isServiceInSecureSettings(appCtx) &&
            !AccessibilityHelper.isServiceBound(appCtx)
        ) {
            AccessibilityHelper.forceResetAndEnable(appCtx, ignoreInstaPayCheck = true)
        } else {
            AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
        }
        try {
            sendBroadcast(
                Intent(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT).apply {
                    setPackage(packageName)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Exception) {}

        var tick = 0
        val verifier = object : Runnable {
            override fun run() {
                tick++
                val markerConfirmed = AccessibilityHelper.getServiceConnectedMarkerTime(appCtx) >= restoreStartWall
                if (markerConfirmed && AccessibilityHelper.isServiceInSecureSettings(appCtx)) {
                    Log.w(TAG, "Silent restore confirmed LIVE!")
                    finishCleanly(reschedule = false)
                    return
                }
                if (tick >= 4 &&
                    !AccessibilityHelper.isResetPending() &&
                    !AccessibilityHelper.isServiceInSecureSettings(appCtx)
                ) {
                    Log.w(TAG, "Silent restore: sibling overwrite detected at tick=$tick -> re-enabling Settings.Secure")
                    AccessibilityHelper.wakeMainProcess(appCtx)
                    AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
                }
                if (tick >= 40) {
                    AccessibilityHelper.wakeMainProcess(appCtx)
                    AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
                    ServiceKeepAliveHelper.scheduleImmediateReviveCheck(appCtx, delayMs = 3000L)
                    finishCleanly(reschedule = false)
                    return
                }
                if (tick == 18) {
                    AccessibilityHelper.wakeMainProcess(appCtx)
                    AccessibilityHelper.forceResetAndEnable(appCtx, ignoreInstaPayCheck = true)
                }
                mainHandler.postDelayed(this, 250L)
            }
        }
        mainHandler.postDelayed(verifier, 200L)
    }

    private fun registerScreenReceiver() {
        if (receiversRegistered) return
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, f, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(screenReceiver, f)
            }
            receiversRegistered = true
        } catch (_: Exception) {}
    }

    private fun cleanupThreads() {
        mainHandler.removeCallbacksAndMessages(null)
        pollerHandler?.removeCallbacksAndMessages(null)
        pollerHandler = null
        pollerThread?.quitSafely()
        pollerThread = null
        if (receiversRegistered) {
            try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
    }

    private fun finishCleanly(reschedule: Boolean) {
        isStopped = true
        cleanupThreads()
        val p = activeParams
        activeParams = null
        if (p != null) {
            try { jobFinished(p, reschedule) } catch (_: Exception) {}
        }
    }
}

/**
 * Isolated (:watchdog process) InstaPay Guardian Service:
 * 1. Runs in a dedicated ":watchdog" process so unbinding ThreeFingerAccessibilityService
 *    never kills or freezes the guardian on Android 12-16 / Infinix XOS (Usf_Hiber).
 * 2. Uses cross-process disk marker flags (never conflicting SharedPreferences) and pauses
 *    polling/alarms while screen is OFF to keep battery impact near zero.
 * 3. Uses lightweight AlarmManager heartbeats + monotonic elapsedRealtime() caps immune to
 *    wall-clock/NTP jumps without waking the Audio HAL.
 * 4. Restores ThreeFingerAccessibilityService cleanly as soon as InstaPay exits.
 */
class InstaPayWatchdogService : Service() {

    companion object {
        private const val TAG = "InstaPayWatchdog"
        private const val NOTIF_CHANNEL_ID = "fasha_instapay_watchdog"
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
        const val ACTION_SIBLING_INSTAPAY_EXIT = "com.fasha.threefingershot.ACTION_SIBLING_INSTAPAY_EXIT"
        const val EXTRA_TRIGGER_WALL_TIME = "extra_trigger_wall_time"
        const val EXTRA_TRIGGER_REASON = "extra_trigger_reason"

        private const val MAX_WATCH_DURATION_MS = 30 * 60 * 1000L // 30 minutes safety cap
        private const val POLL_INTERVAL_MS = 1200L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollerThread: HandlerThread? = null
    @Volatile private var pollerHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var serviceStartElapsedMs = 0L
    private var triggerWallTime = 0L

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

            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isInteractive = pm?.isInteractive != false

            if (!AccessibilityHelper.hasUsageStatsPermission(this@InstaPayWatchdogService)) {
                // Without Usage Access we cannot poll exit events; wait for manual notification tap or safety cap
                if (isInteractive) {
                    pollerHandler?.postDelayed(this, 10_000L)
                }
                return
            }

            // Always check whether InstaPay already exited/crashed BEFORE pausing for screen-off
            // so a sticky/OEM-kill restart while screen is sleeping restores immediately.
            if (!isInstaPayStillActive()) {
                Log.w(TAG, "InstaPay exited! Restoring 3-Finger Shot NOW...")
                mainHandler.post { restoreAccessibilityService() }
                return
            }

            // Pause polling completely while screen is OFF to save CPU & battery when InstaPay is genuinely active;
            // watchdogReceiver wakes checkRunnable immediately on ACTION_SCREEN_ON / ACTION_USER_PRESENT.
            if (!isInteractive) {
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
        startForegroundNotification(hasUsageAccess = AccessibilityHelper.hasUsageStatsPermission(this))
        registerWatchdogReceivers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasUsage = AccessibilityHelper.hasUsageStatsPermission(this)
        // Always satisfy startForegroundService() contract immediately before any branch can stopSelf()
        startForegroundNotification(hasUsageAccess = hasUsage)

        if (action == ACTION_CANCEL_WATCH) {
            AccessibilityHelper.setWatchdogActive(this, false)
            cleanupAndStop()
            return START_NOT_STICKY
        }

        if (action == ACTION_FORCE_RESTORE) {
            Log.w(TAG, "User tapped notification -> forcing immediate restore")
            AccessibilityHelper.setWatchdogActive(this, false)
            if (!AccessibilityHelper.hasSecureSettingsPermission(applicationContext)) {
                try {
                    sendBroadcast(
                        Intent(AccessibilityHelper.ACTION_RESUME_FROM_INSTAPAY_DORMANT).apply {
                            setPackage(packageName)
                        },
                        AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                    )
                } catch (_: Exception) {}
                if (!AccessibilityHelper.isServiceBound(applicationContext)) {
                    try {
                        startActivity(
                            Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    } catch (_: Exception) {}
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
            InstaPayWatchdogJobHelper.cancelWatchJobOnly(this)
            isRestoring = false
            isCleaningUp = false

            serviceStartElapsedMs = nowElapsed
            triggerWallTime = intent.getLongExtra(EXTRA_TRIGGER_WALL_TIME, nowWall)
            val reason = intent.getStringExtra(EXTRA_TRIGGER_REASON) ?: "start"
            // Include "connect:" and "launch:" so services paused cleanly never hit the 5s false-alarm restore loop!
            hasSeenInstaPayActive = reason.startsWith("pkg:") ||
                reason.startsWith("poller:") ||
                reason.startsWith("connect:") ||
                reason.startsWith("launch:")
            persistedSeenInstaActive = hasSeenInstaPayActive

            AccessibilityHelper.setWatchdogActive(this, true, wallTimeMs = nowWall)
            prefs.edit()
                .putLong(KEY_TRIGGER_WALL_TIME, triggerWallTime)
                .putLong(KEY_START_WALL_TIME, nowWall)
                .putBoolean(KEY_SEEN_INSTA_ACTIVE, hasSeenInstaPayActive)
                .apply()

            // Re-verify Settings.Secure twice so concurrent sibling BankGuard writes can never re-add us!
            val enforceStripped = Runnable {
                if (!isRestoring && !isCleaningUp &&
                    AccessibilityHelper.isWatchdogActive(this) &&
                    AccessibilityHelper.isServiceInSecureSettings(this)
                ) {
                    Log.w(TAG, "Sibling Settings.Secure race detected while InstaPay active -> re-stripping!")
                    AccessibilityHelper.setServiceEnabled(this, false, openSettingsFallback = false)
                    try {
                        sendBroadcast(
                            Intent(AccessibilityHelper.ACTION_DISABLE_SERVICE_SELF).apply { setPackage(packageName) },
                            AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                        )
                    } catch (_: Exception) {}
                }
            }
            mainHandler.postDelayed(enforceStripped, 80L)
            mainHandler.postDelayed(enforceStripped, 260L)

            // Schedule lightweight AlarmManager heartbeat as safety net
            if (hasUsage) {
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

    private fun startForegroundNotification(hasUsageAccess: Boolean) {
        try {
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

            val restoreIntent = Intent(this, InstaPayWatchdogService::class.java).apply {
                action = ACTION_FORCE_RESTORE
            }
            val restorePi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
                .setContentIntent(restorePi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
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
        } catch (e: Exception) {
            Log.e(TAG, "Failed to startForeground watchdog notification", e)
        }
    }

    private fun showManualResumeNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    getString(R.string.notif_watchdog_channel),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = getString(R.string.notif_watchdog_desc)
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
                Notification.Builder(this, NOTIF_CHANNEL_ID)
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
            // Schedule 45s heartbeat while screen is ON
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 45_000L,
                    pi
                )
            } else {
                am.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 45_000L,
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
                    cancelHeartbeat()
                    val poller = ensurePoller()
                    poller.removeCallbacks(checkRunnable)
                    // Run one final check on screen-off in case InstaPay crashed right as the screen locked;
                    // if InstaPay is still open, checkRunnable stops without re-posting while !isInteractive.
                    poller.post(checkRunnable)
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
                .coerceAtLeast(now - 90_000L)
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
                        // If InstaPay crashed (e.g. SplashActivity OOM without ACTIVITY_STOPPED), switching
                        // to another real app or Launcher invalidates stale activeInstaCounts!
                        activeInstaCounts.clear()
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
                (activeInstaCounts.isEmpty() || latestInstaStoppedTime >= latestOtherAppResumedTime - 1500L || (now - latestOtherAppResumedTime) >= 750L) &&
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

            // If the bounded 90s scan missed earlier launch/exit events (for example after an OEM freezer + kill > 90s),
            // verify against the full session lookback before assuming InstaPay is still in the foreground.
            if (hasSeenInstaPayActive &&
                latestInstaResumedTime == 0L &&
                latestOtherAppPkg == null &&
                elapsedSinceStart >= 1500L
            ) {
                val fullLookbackMs = (now - triggerWallTime + 60_000L).coerceIn(10 * 60_000L, 35 * 60_000L)
                if (!AccessibilityHelper.isInstaPayRecentlyInForeground(this, lookbackMs = fullLookbackMs)) {
                    Log.w(TAG, "Full-session UsageEvents fallback confirmed InstaPay exited -> restoring!")
                    return false
                }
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
        val restoreStartWall = System.currentTimeMillis()
        AccessibilityHelper.recordResetAttempt(applicationContext, restoreStartWall)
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
                val confirmedLive =
                    AccessibilityHelper.getServiceConnectedMarkerTime(applicationContext) >= restoreStartWall &&
                        AccessibilityHelper.isServiceInSecureSettings(applicationContext)
                if (confirmedLive) {
                    Log.w(TAG, "ThreeFingerAccessibilityService confirmed LIVE in :main!")
                    cleanupAndStop()
                    return
                }

                if (pollTick >= 4 &&
                    !AccessibilityHelper.isResetPending() &&
                    !AccessibilityHelper.isServiceInSecureSettings(applicationContext)
                ) {
                    Log.w(TAG, "Restore Settings.Secure overwrite detected at tick=$pollTick -> re-enabling!")
                    AccessibilityHelper.wakeMainProcess(applicationContext)
                    AccessibilityHelper.setServiceEnabled(applicationContext, true, openSettingsFallback = false)
                }

                if (pollTick >= 40) {
                    Log.e(TAG, "Restore bind verification timed out after 10s; scheduling follow-up check")
                    AccessibilityHelper.wakeMainProcess(applicationContext)
                    AccessibilityHelper.setServiceEnabled(applicationContext, true, openSettingsFallback = false)
                    ServiceKeepAliveHelper.scheduleImmediateReviveCheck(applicationContext, delayMs = 3000L)
                    cleanupAndStop()
                    return
                }

                // Wait ~4.5s (pollTick=18) before ONE fallback OFF->ON reset so we NEVER abort
                // a legitimate cold process startup & onServiceConnected() mid-bind on Android 15/16!
                if (pollTick == 18) {
                    Log.w(TAG, "Service not yet confirmed live at tick=$pollTick -> forcing wake + 750ms OFF->ON reset")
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
            InstaPayWatchdogJobHelper.scheduleImmediateJob(this, minLatencyMs = 1500L)
            scheduleNextHeartbeat()
        } else {
            cancelHeartbeat()
        }
        Log.w(TAG, "InstaPayWatchdog (:watchdog) onDestroy (isRestoring=$isRestoring, stillWatching=$stillWatching)")
    }
}
