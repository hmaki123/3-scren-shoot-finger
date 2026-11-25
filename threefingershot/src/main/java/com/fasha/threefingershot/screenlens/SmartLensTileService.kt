package com.fasha.threefingershot.screenlens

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
import com.fasha.threefingershot.AccessibilityHelper
import com.fasha.threefingershot.R
import com.fasha.threefingershot.ThreeFingerAccessibilityService

/**
 * 1-handed Quick Settings Tile to launch Smart Screen Lens without needing 3 fingers
 * (works on ALL Android brands including Samsung, Xiaomi, Pixel, Oppo, OnePlus, Motorola, Infinix).
 * Collapses the Quick Settings shade cleanly before taking the screen scan.
 */
class SmartLensTileService : TileService() {

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
        private var pendingTriggerRunnable: Runnable? = null

        private fun scheduleLensTrigger() {
            pendingTriggerRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                pendingTriggerRunnable = null
                ThreeFingerAccessibilityService.instance?.triggerSmartScreenLens("Quick Tile")
            }
            pendingTriggerRunnable = runnable
            mainHandler.postDelayed(runnable, 360L)
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val active = AccessibilityHelper.isServiceBound(this)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                if (active) R.string.lens_tile_subtitle_active else R.string.lens_tile_subtitle_inactive
            )
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { handleTileClick() }
        } else {
            handleTileClick()
        }
    }

    private fun handleTileClick() {
        val svc = ThreeFingerAccessibilityService.instance
        if (svc == null || !AccessibilityHelper.isServiceBound(this)) {
            Toast.makeText(this, getString(R.string.lens_toast_enable_service), Toast.LENGTH_SHORT).show()
            openAccessibilitySettingsSafely()
            return
        }
        if (svc.isPausedForBanking()) {
            Toast.makeText(this, getString(R.string.lens_toast_paused_banking), Toast.LENGTH_SHORT).show()
            return
        }

        // Collapse Quick Settings panel first without using restricted ACTION_CLOSE_SYSTEM_DIALOGS
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            } else {
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            }
        } catch (_: Throwable) {}

        scheduleLensTrigger()
    }

    override fun onDestroy() {
        // Do NOT cancel companion pendingTriggerRunnable here — Android unbinds/destroys TileService
        // immediately after the notification shade collapses, before the 360ms trigger delay fires.
        super.onDestroy()
    }

    private fun openAccessibilitySettingsSafely() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    7719,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                startActivityAndCollapseLegacy(intent)
            }
        } catch (_: Exception) {
            try { startActivity(intent) } catch (_: Exception) {}
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }
}
