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
                // Always clear any stale watchdog flag across reboot or app update
                AccessibilityHelper.setWatchdogActive(appCtx, false)

                if (AccessibilityHelper.isUserManuallyDisabled(appCtx) ||
                    !AccessibilityHelper.hasSecureSettingsPermission(appCtx)
                ) {
                    return
                }

                val pendingResult = goAsync()
                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                val finishOnce = {
                    if (finished.compareAndSet(false, true)) {
                        try { pendingResult.finish() } catch (_: Exception) {}
                    }
                }
                val mainHandler = Handler(Looper.getMainLooper())
                // Failsafe: guarantee BroadcastReceiver never leaks PendingResult -> ANR
                mainHandler.postDelayed({ finishOnce() }, 7000L)
                val delayMs = if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) 1600L else 250L
                mainHandler.postDelayed({
                    try {
                        if (!AccessibilityHelper.isUserManuallyDisabled(appCtx) &&
                            !AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx) &&
                            (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || !AccessibilityHelper.isServiceBound(appCtx))
                        ) {
                            AccessibilityHelper.forceResetAndEnable(appCtx) {
                                finishOnce()
                            }
                        } else {
                            finishOnce()
                        }
                    } catch (_: Exception) {
                        finishOnce()
                    }
                }, delayMs)
            }
        }
    }
}
