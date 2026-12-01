package com.fasha.threefingershot

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.N)
class ThreeFingerTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        val watchActive = AccessibilityHelper.isWatchdogActive(this)
        val bound = AccessibilityHelper.isServiceBound(this)
        if (!bound) {
            if (watchActive) {
                InstaPayWatchdogJobHelper.scheduleImmediateJob(this)
            } else if (!AccessibilityHelper.isUserManuallyDisabled(this) &&
                !AccessibilityHelper.isInstaPayRecentlyInForeground(this) &&
                AccessibilityHelper.hasSecureSettingsPermission(this)
            ) {
                ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
                if (AccessibilityHelper.isServiceInSecureSettings(this)) {
                    AccessibilityHelper.forceResetAndEnable(this)
                } else {
                    AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = false)
                }
            }
        }
        updateTileState()
    }

    override fun onStopListening() {
        handler.removeCallbacksAndMessages(null)
        super.onStopListening()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val currentlyActive = AccessibilityHelper.isServiceBound(this)
        val targetActive = !currentlyActive
        AccessibilityHelper.setUserManuallyDisabled(this, !targetActive)
        if (!targetActive) {
            AccessibilityHelper.cancelPendingReset()
            ServiceKeepAliveHelper.cancelAllGuardians(this)
        } else {
            InstaPayWatchdogJobHelper.cancelWatch(this)
            ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
            try {
                stopService(Intent(this, InstaPayWatchdogService::class.java))
            } catch (_: Exception) {}
        }

        if (!AccessibilityHelper.hasSecureSettingsPermission(this) && targetActive) {
            openAccessibilitySettingsSafely()
            return
        }

        if (targetActive &&
            AccessibilityHelper.hasSecureSettingsPermission(this) &&
            AccessibilityHelper.isServiceInSecureSettings(this)
        ) {
            AccessibilityHelper.forceResetAndEnable(this)
            Toast.makeText(this, getString(R.string.toast_service_enabled), Toast.LENGTH_SHORT).show()
        } else {
            val handled = AccessibilityHelper.setServiceEnabled(this, targetActive, openSettingsFallback = false)
            if (!targetActive) {
                try {
                    ThreeFingerAccessibilityService.instance?.disableSelf()
                } catch (_: Exception) {}
                try {
                    sendBroadcast(
                        Intent(AccessibilityHelper.ACTION_DISABLE_SERVICE_SELF).apply {
                            setPackage(packageName)
                        },
                        AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
                    )
                } catch (_: Exception) {}
            }
            if (handled && AccessibilityHelper.hasSecureSettingsPermission(this)) {
                val msg = if (targetActive) {
                    getString(R.string.toast_service_enabled)
                } else {
                    getString(R.string.toast_service_paused)
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else if (!targetActive) {
                Toast.makeText(this, getString(R.string.toast_service_paused), Toast.LENGTH_SHORT).show()
            }
        }

        handler.postDelayed({ updateTileState() }, 350L)
        updateTileState()
    }

    private fun openAccessibilitySettingsSafely() {
        val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    7709,
                    settingsIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(settingsIntent)
            }
        } catch (_: Exception) {
            try { startActivity(settingsIntent) } catch (_: Exception) {}
        }
    }

    private fun updateTileState() {
        val isServiceRunning = AccessibilityHelper.isServiceBound(this)
        qsTile?.state = if (isServiceRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile?.label = getString(R.string.app_name)
        qsTile?.updateTile()
    }
}
