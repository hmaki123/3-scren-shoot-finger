package com.fasha.threefingershot

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Zero-battery 24/7 Self-Healing Guardian for ThreeFingerAccessibilityService on aggressive OEM ROMs
 * (Infinix / Tecno / Itel Transsion XOS manual_swipUpClean, TranPM, Usf_Hiber, and Android lmkd).
 *
 * Design principles:
 * - Runs exclusively in the isolated `:watchdog` process so `:main` stays lean and untouched.
 * - Uses ZERO wake locks, ZERO foreground notifications, and ZERO polling loops.
 * - Strictly respects manual user pause (`isUserManuallyDisabled`) and InstaPay Bank Mode
 *   (`isWatchdogActive` / `isInstaPayRecentlyInForeground`) so it NEVER fights the user or banking apps.
 */
object ServiceKeepAliveHelper {

    private const val TAG = "ServiceKeepAlive"
    const val ACTION_REVIVE_CHECK = "com.fasha.threefingershot.ACTION_SERVICE_REVIVE_CHECK"
    const val ACTION_SIBLING_INSTAPAY_ENTER = "com.fasha.threefingershot.ACTION_SIBLING_INSTAPAY_ENTER"

    private const val JOB_ID_PERIODIC_GUARD = 9401
    private const val REQ_ALARM_PRIMARY = 9411
    private const val REQ_ALARM_BACKUP = 9412
    private const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L // 15 min zero-battery guardian (minimum Android JobScheduler interval)
    private const val STALE_WATCHDOG_GRACE_MS = 12_000L
    private const val STALE_WATCHDOG_MAX_MS = 35L * 60L * 1000L

    /**
     * Checks whether the AccessibilityService was killed/unbound unexpectedly and should be restored.
     * Automatically detects & clears a stranded `fasha_watchdog_active.flag` if `:watchdog` was
     * SIGKILL'd by XOS after InstaPay closed, preventing permanent service lockouts.
     */
    fun shouldAttemptSelfHeal(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (AccessibilityHelper.isUserManuallyDisabled(appCtx)) return false
        if (AccessibilityHelper.isResetPending()) return false
        val strippedInSettings = !AccessibilityHelper.isServiceInSecureSettings(appCtx)
        if (!strippedInSettings && AccessibilityHelper.isResetCooldownActive(appCtx, cooldownMs = 20_000L)) return false
        if (AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx)) return false
        if (AccessibilityHelper.isWatchdogActive(appCtx)) {
            val watchStart = AccessibilityHelper.getWatchdogStartWallTime(appCtx)
            val elapsed = if (watchStart > 0L) (System.currentTimeMillis() - watchStart).coerceAtLeast(0L) else STALE_WATCHDOG_MAX_MS
            val hasUsage = AccessibilityHelper.hasUsageStatsPermission(appCtx)
            val isStale = elapsed >= STALE_WATCHDOG_MAX_MS || (hasUsage && elapsed >= STALE_WATCHDOG_GRACE_MS)
            if (!isStale) return false
            Log.w(TAG, "Clearing stranded watchdog flag (elapsed=${elapsed}ms, instaActive=false) -> allowing self-heal!")
            AccessibilityHelper.setWatchdogActive(appCtx, false)
            InstaPayWatchdogJobHelper.cancelWatch(appCtx)
        }
        if (AccessibilityHelper.isServiceBound(appCtx)) return false
        if (!AccessibilityHelper.hasSecureSettingsPermission(appCtx)) return false
        return true
    }

    /**
     * Ensures the persisted 15-minute JobScheduler watchdog is armed.
     * Survives SIGKILL, Transsion manual_swipUpClean, and device reboots with ~0% battery cost
     * and ZERO notifications in the notification shade.
     */
    fun ensurePeriodicGuardianScheduled(context: Context) {
        val appCtx = context.applicationContext
        if (AccessibilityHelper.isUserManuallyDisabled(appCtx)) return
        try {
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val existing = js.getPendingJob(JOB_ID_PERIODIC_GUARD)
            if (existing != null && existing.intervalMillis == PERIODIC_INTERVAL_MS) return
            val job = JobInfo.Builder(
                JOB_ID_PERIODIC_GUARD,
                ComponentName(appCtx, ServiceKeepAliveJobService::class.java)
            )
                .setPeriodic(PERIODIC_INTERVAL_MS)
                .setPersisted(true)
                .build()
            val res = js.schedule(job)
            Log.d(TAG, "Scheduled persisted 24/7 15m guardian job (result=$res)")
        } catch (e: Exception) {
            Log.w(TAG, "ensurePeriodicGuardianScheduled failed: ${e.message}")
        }
    }

    /**
     * Schedules a fast two-stage self-heal check (primary + backup) via AlarmManager without requiring
     * SCHEDULE_EXACT_ALARM. If the service is already bound when the alarm fires, it exits in <1ms.
     */
    fun scheduleImmediateReviveCheck(context: Context, delayMs: Long = 1600L) {
        val appCtx = context.applicationContext
        if (AccessibilityHelper.isUserManuallyDisabled(appCtx) ||
            AccessibilityHelper.isWatchdogActive(appCtx) ||
            !AccessibilityHelper.hasSecureSettingsPermission(appCtx)
        ) {
            return
        }
        val safeDelay = delayMs.coerceIn(2200L, 15_000L)
        scheduleAlarmAt(appCtx, REQ_ALARM_PRIMARY, safeDelay)
        // Space backup check well past cold-bind + 750ms reset so two alarms NEVER race and poison AMS
        scheduleAlarmAt(appCtx, REQ_ALARM_BACKUP, safeDelay + 12_000L)
    }

    /** Cancels pending immediate revive alarms once ThreeFingerAccessibilityService is cleanly bound. */
    fun cancelImmediateReviveChecks(context: Context) {
        val appCtx = context.applicationContext
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            for (req in intArrayOf(REQ_ALARM_PRIMARY, REQ_ALARM_BACKUP)) {
                val pi = buildRevivePendingIntent(appCtx, req, PendingIntent.FLAG_NO_CREATE)
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            }
        } catch (_: Exception) {}
    }

    /** Cancels both periodic job, immediate alarms, and main-process keep-alive FGS (used ONLY when user explicitly pauses the app). */
    fun cancelAllGuardians(context: Context) {
        val appCtx = context.applicationContext
        cancelImmediateReviveChecks(appCtx)
        ThreeFingerKeepAliveService.stop(appCtx)
        try {
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            js?.cancel(JOB_ID_PERIODIC_GUARD)
        } catch (_: Exception) {}
    }

    private fun scheduleAlarmAt(appCtx: Context, reqCode: Int, delayMs: Long) {
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildRevivePendingIntent(appCtx, reqCode, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    am.setWindow(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, 1200L, pi)
                } catch (_: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (e: Exception) {
            Log.w(TAG, "scheduleAlarmAt($reqCode) failed: ${e.message}")
        }
    }

    private fun buildRevivePendingIntent(appCtx: Context, reqCode: Int, baseFlags: Int): PendingIntent? {
        val intent = Intent(appCtx, ServiceKeepAliveReceiver::class.java).apply {
            action = ACTION_REVIVE_CHECK
        }
        val flags = baseFlags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(appCtx, reqCode, intent, flags)
    }
}

/**
 * Manifest-registered receiver in `:watchdog` that checks whether Transsion XOS / Recents swipe
 * killed ThreeFingerAccessibilityService and immediately rebinds it if needed.
 */
class ServiceKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        if (action == ServiceKeepAliveHelper.ACTION_SIBLING_INSTAPAY_ENTER) {
            // Sibling app (Falcon Notch) spotted InstaPay launch click first -> strip & pause immediately!
            ThreeFingerKeepAliveService.stop(appCtx)
            if (AccessibilityHelper.hasSecureSettingsPermission(appCtx)) {
                AccessibilityHelper.setServiceEnabled(appCtx, enabled = false, openSettingsFallback = false)
            }
            if (!AccessibilityHelper.isWatchdogActive(appCtx)) {
                InstaPayWatchdogJobHelper.startWatch(appCtx, System.currentTimeMillis(), "launch:sibling_falcon")
            }
            try {
                appCtx.sendBroadcast(
                    Intent(AccessibilityHelper.ACTION_DISABLE_SERVICE_SELF).apply {
                        setPackage(appCtx.packageName)
                        putExtra("pause_reason", "sibling:falcon_notch")
                    },
                    AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                )
            } catch (_: Exception) {}
            return
        }
        if (action != ServiceKeepAliveHelper.ACTION_REVIVE_CHECK) return
        if (AccessibilityHelper.isServiceBound(appCtx)) {
            ServiceKeepAliveHelper.cancelImmediateReviveChecks(appCtx)
            return
        }
        if (!ServiceKeepAliveHelper.shouldAttemptSelfHeal(appCtx)) return

        if (!AccessibilityHelper.isServiceInSecureSettings(appCtx)) {
            Log.w("ServiceKeepAlive", "AccessibilityService was stranded OFF in Settings.Secure -> re-enabling directly")
            AccessibilityHelper.wakeMainProcess(appCtx)
            AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
            return
        }

        val pendingResult = goAsync()
        Log.w("ServiceKeepAlive", "Detected unbound AccessibilityService after Recents/OEM kill -> restoring NOW")
        try {
            AccessibilityHelper.forceResetAndEnable(appCtx) {
                try { pendingResult.finish() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            try { pendingResult.finish() } catch (_: Exception) {}
        }
    }
}

/**
 * Persisted periodic JobService in `:watchdog` providing 24/7 zero-battery self-healing
 * even if the main process is silently SIGKILL'd by lmkd or PhoneMaster RAM Cleaner.
 */
class ServiceKeepAliveJobService : JobService() {
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var jobCancelled = false

    override fun onStartJob(params: JobParameters): Boolean {
        val appCtx = applicationContext
        if (!ServiceKeepAliveHelper.shouldAttemptSelfHeal(appCtx)) {
            return false
        }
        jobCancelled = false
        Log.w("ServiceKeepAlive", "Periodic 24/7 guard detected unbound service -> restoring cleanly")
        AccessibilityHelper.forceResetAndEnable(appCtx) {
            mainHandler.postDelayed({
                if (jobCancelled) return@postDelayed
                try {
                    if (!AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
                        !AccessibilityHelper.isWatchdogActive(appCtx) &&
                        !AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx) &&
                        !AccessibilityHelper.isServiceInSecureSettings(appCtx)
                    ) {
                        AccessibilityHelper.wakeMainProcess(appCtx)
                        AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
                    }
                } catch (_: Exception) {}
                try { jobFinished(params, false) } catch (_: Exception) {}
            }, 900L)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        jobCancelled = true
        mainHandler.removeCallbacksAndMessages(null)
        return false
    }
}
