package com.fasha.threefingershot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Boot & wakeup receiver — wakes the main process out of OEM freezer (Usf_Hiber)
 * right before AccessibilityManagerService binds ThreeFingerAccessibilityService,
 * and restores the service automatically on device boot / app update when permitted.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AccessibilityHelper.ACTION_WAKE_MAIN_PROCESS -> {
                Log.d("BootReceiver", "Main process woken up for Accessibility bind")
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val appCtx = context.applicationContext
                // Always clear any stale watchdog flag & ephemeral gesture bridge across reboot or app update
                AccessibilityHelper.setWatchdogActive(appCtx, false)
                AccessibilityHelper.setGestureBridgeEnabled(appCtx, false)

                if (AccessibilityHelper.isUserManuallyDisabled(appCtx) ||
                    !AccessibilityHelper.hasSecureSettingsPermission(appCtx)
                ) {
                    return
                }

                ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(appCtx)

                val pendingResult = goAsync()
                val delayMs = if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) 1600L else 250L
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        if (!AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
                            !AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx) &&
                            (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || !AccessibilityHelper.isServiceBound(appCtx))
                        ) {
                            AccessibilityHelper.forceResetAndEnable(appCtx) {
                                try { pendingResult.finish() } catch (_: Exception) {}
                            }
                        } else {
                            try { pendingResult.finish() } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {
                        try { pendingResult.finish() } catch (_: Exception) {}
                    }
                }, delayMs)
            }
        }
    }
}
