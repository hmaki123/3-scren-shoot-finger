package com.fasha.threefingershot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Lightweight silent `specialUse` Foreground Service running in the main process (`:main`)
 * alongside [ThreeFingerAccessibilityService].
 *
 * Why this is essential on Infinix / Transsion XOS (Android 14–16):
 * - A standalone bound `AccessibilityService` gets downgraded (`downGrade service`) to `oom_adj=500`
 *   (`svc / BFGS`), causing `Usf_Hiber` to freeze the UID (`FrozenState`) and `reclaim_process_avail`
 *   to kill the process every 60–90 seconds, disconnecting `TranGestureListener`.
 * - Running a silent `IMPORTANCE_MIN` / `VISIBILITY_SECRET` `specialUse` FGS in `:main` keeps the
 *   process at `oom_adj=200` (`prcp / FGS`), preventing both `Usf_Hiber` freezing and RAM-threshold kills.
 * - Strictly Bank-Safe & pause-aware: immediately stops itself whenever InstaPay Bank Mode activates,
 *   the user pauses the app, or `ThreeFingerAccessibilityService` is unbound/disabled.
 */
class ThreeFingerKeepAliveService : Service() {

    companion object {
        private const val TAG = "ThreeFingerKeepAlive"
        const val CHANNEL_ID = "threefinger_keepalive_silent"
        const val NOTIF_ID = 9001
        const val ACTION_START = "com.fasha.threefingershot.ACTION_KEEPALIVE_START"
        const val ACTION_STOP = "com.fasha.threefingershot.ACTION_KEEPALIVE_STOP"

        fun shouldStayAlive(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (AccessibilityHelper.isUserManuallyDisabled(appCtx)) return false
            if (AccessibilityHelper.isWatchdogActive(appCtx)) return false
            if (AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx)) return false
            val isLiveInProcess = ThreeFingerAccessibilityService.instance?.let { !it.isPausedForBanking() } == true
            if (isLiveInProcess) return true
            return AccessibilityHelper.isServiceBound(appCtx) ||
                AccessibilityHelper.isServiceInSecureSettings(appCtx)
        }

        fun start(context: Context) {
            val appCtx = context.applicationContext
            if (!shouldStayAlive(appCtx)) {
                stop(appCtx)
                return
            }
            val intent = Intent(appCtx, ThreeFingerKeepAliveService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Unable to start keep-alive FGS: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            try {
                appCtx.stopService(Intent(appCtx, ThreeFingerKeepAliveService::class.java))
            } catch (_: Throwable) {}
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIF_ID)
            } catch (_: Throwable) {}
        }
    }

    private var screenReceiverRegistered = false

    private val screenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                Intent.ACTION_USER_UNLOCKED -> {
                    if (!shouldStayAlive(context)) {
                        stopSelf()
                        return
                    }
                    if (ThreeFingerAccessibilityService.instance == null &&
                        !AccessibilityHelper.isServiceBound(context)
                    ) {
                        ServiceKeepAliveHelper.scheduleImmediateReviveCheck(context, delayMs = 2200L)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startSilentForeground()
        registerScreenReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy Android 12–16 startForegroundService() contract before any stopSelf() branch.
        startSilentForeground()
        if (intent?.action == ACTION_STOP || !shouldStayAlive(this)) {
            stopForegroundCleanly()
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
        if (ThreeFingerAccessibilityService.instance == null &&
            !AccessibilityHelper.isServiceBound(this)
        ) {
            ServiceKeepAliveHelper.scheduleImmediateReviveCheck(this, delayMs = 5500L)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (shouldStayAlive(this)) {
            ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
            ServiceKeepAliveHelper.scheduleImmediateReviveCheck(this, delayMs = 2500L)
        }
    }

    override fun onDestroy() {
        unregisterScreenReceiver()
        stopForegroundCleanly()
        super.onDestroy()
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenWakeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(screenWakeReceiver, filter)
            }
            screenReceiverRegistered = true
        } catch (_: Throwable) {}
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenWakeReceiver)
        } catch (_: Throwable) {}
        screenReceiverRegistered = false
    }

    private fun startSilentForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_keepalive_channel),
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                }
                nm?.createNotificationChannel(channel)
            }

            val openAppPi = PendingIntent.getActivity(
                this,
                9002,
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_transparent)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_keepalive_text))
                .setContentIntent(openAppPi)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "startSilentForeground failed: ${e.message}")
        }
    }

    private fun stopForegroundCleanly() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
    }
}
