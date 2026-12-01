package com.fasha.threefingershot.screenlens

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
import com.fasha.threefingershot.AccessibilityHelper
import com.fasha.threefingershot.R
import com.fasha.threefingershot.ThreeFingerAccessibilityService

/**
 * 1-handed Quick Settings Tile to launch Smart Screen Lens without needing 3 fingers.
 * Collapses the Quick Settings shade cleanly before taking the screen scan.
 */
@RequiresApi(Build.VERSION_CODES.N)
class SmartLensTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val active = AccessibilityHelper.isServiceBound(this)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(if (active) R.string.tile_lens_sub_active else R.string.tile_lens_sub_inactive)
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val svc = ThreeFingerAccessibilityService.instance
        if (svc == null || !AccessibilityHelper.isServiceBound(this)) {
            Toast.makeText(this, getString(R.string.tile_lens_enable_first), Toast.LENGTH_SHORT).show()
            openAccessibilitySettingsSafely()
            return
        }
        if (svc.isPausedForBanking()) {
            Toast.makeText(this, getString(R.string.tile_lens_paused_instapay), Toast.LENGTH_SHORT).show()
            return
        }

        // Collapse Quick Settings panel first, then trigger Smart Lens cleanly once the target screen is visible
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Close notification shade cleanly via AccessibilityService global action
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            } else {
                @Suppress("DEPRECATION")
                sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
            }
        } catch (_: Throwable) {}

        handler.postDelayed({
            ThreeFingerAccessibilityService.instance?.triggerSmartScreenLens("Quick Tile")
        }, 360L)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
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
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {
            try { startActivity(intent) } catch (_: Exception) {}
        }
    }
}
