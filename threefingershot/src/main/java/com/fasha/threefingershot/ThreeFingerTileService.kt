package com.fasha.threefingershot

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import java.util.concurrent.Executors

class ThreeFingerTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ThreeFingerTileWorker").apply { isDaemon = true }
    }

    override fun onStartListening() {
        super.onStartListening()
        // Update UI immediately on main thread without blocking Quick Settings pull-down
        updateTileState()

        // Run UsageStats / auto-restore check strictly off the Main Thread
        val appCtx = applicationContext
        try {
            if (!bgExecutor.isShutdown) {
                bgExecutor.execute {
                    try {
                        val watchActive = AccessibilityHelper.isWatchdogActive(appCtx)
                        val bound = AccessibilityHelper.isServiceBound(appCtx)
                        if (!bound) {
                            if (watchActive) {
                                val intent = Intent(appCtx, InstaPayWatchdogService::class.java).apply {
                                    action = InstaPayWatchdogService.ACTION_HEARTBEAT_TICK
                                }
                                try {
                                    appCtx.startForegroundService(intent)
                                } catch (_: Throwable) {}
                            } else if (!AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
                                !AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx) &&
                                AccessibilityHelper.hasSecureSettingsPermission(appCtx)
                            ) {
                                if (AccessibilityHelper.isServiceInSecureSettings(appCtx)) {
                                    AccessibilityHelper.forceResetAndEnable(appCtx) {
                                        handler.post { updateTileState() }
                                    }
                                } else {
                                    AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
                                    handler.post { updateTileState() }
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    override fun onStopListening() {
        handler.removeCallbacksAndMessages(null)
        super.onStopListening()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val currentlyActive = AccessibilityHelper.isServiceBound(this)
        val targetActive = !currentlyActive
        AccessibilityHelper.setUserManuallyDisabled(this, !targetActive)
        if (!targetActive) {
            AccessibilityHelper.cancelPendingReset()
        } else {
            AccessibilityHelper.setWatchdogActive(this, false)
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
            AccessibilityHelper.forceResetAndEnable(this, ignoreInstaPayCheck = true)
            Toast.makeText(this, getString(R.string.toast_service_enabled), Toast.LENGTH_SHORT).show()
        } else {
            val handled = AccessibilityHelper.setServiceEnabled(this, targetActive, openSettingsFallback = false)
            if (!targetActive) {
                try {
                    ThreeFingerAccessibilityService.instance?.disableSelf()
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
                startActivityAndCollapseLegacy(settingsIntent)
            }
        } catch (_: Exception) {
            try { startActivity(settingsIntent) } catch (_: Exception) {}
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun updateTileState() {
        val isServiceRunning = AccessibilityHelper.isServiceBound(this)
        qsTile?.state = if (isServiceRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile?.label = getString(R.string.app_name)
        qsTile?.updateTile()
    }
}
