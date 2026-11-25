package com.fasha.threefingershot

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Dedicated microphone foreground service for programmatic call recording.
 * Verifies RECORD_AUDIO permission before invoking startForeground(MICROPHONE) on API 30+.
 */
class CallRecorderService : Service() {

    companion object {
        private const val TAG = "CallRecorderService"
        private const val CHANNEL_ID = "call_recorder_active_channel"
        private const val NOTIFICATION_ID = 7703

        const val ACTION_START = "com.fasha.threefingershot.action.CALL_REC_START"
        const val ACTION_STOP = "com.fasha.threefingershot.action.CALL_REC_STOP"

        fun start(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "Missing RECORD_AUDIO permission; cannot start CallRecorderService")
                return false
            }
            val intent = Intent(appCtx, CallRecorderService::class.java).apply {
                action = ACTION_START
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
                true
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start CallRecorderService", t)
                false
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            try {
                appCtx.stopService(Intent(appCtx, CallRecorderService::class.java))
            } catch (_: Throwable) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!startForegroundCompat()) {
                    Log.e(TAG, "Unable to enter microphone foreground state; aborting call capture")
                    CallRecorderManager.onMicrophoneForegroundServiceFailed(applicationContext)
                    stopForegroundCompat()
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                CallRecorderManager.onMicrophoneForegroundServiceReady(applicationContext)
            }
            ACTION_STOP, null -> {
                startForegroundCompat()
                stopForegroundCompat()
                stopSelf(startId)
            }
            else -> {
                startForegroundCompat()
                stopForegroundCompat()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_call_rec_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_call_rec_text)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            ensureChannel()
            val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notif_call_rec_title))
                .setContentText(getString(R.string.notif_call_rec_text))
                .setSmallIcon(R.drawable.ic_tile_screenshot)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground(MICROPHONE) failed", t)
            false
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
        } catch (_: Throwable) {}
    }
}
