package com.fasha.threefingershot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Ephemeral, on-demand gesture dispatcher (`canPerformGestures="true"` ONLY while scrolling).
 *
 * Keeping `canPerformGestures="false"` on [ThreeFingerAccessibilityService] prevents Android's
 * AccessibilityManagerService from permanently installing `MotionEventInjector` into
 * `AccessibilityInputFilter` on `system_server`'s `android.ui` thread during normal phone use.
 *
 * This bridge is enabled via `WRITE_SECURE_SETTINGS` ONLY for the few seconds a Scroll Screenshot
 * or Smart Lens Scroll step runs, and immediately calls [disableSelf] + removes itself from
 * `Settings.Secure` the moment scrolling completes (or after a bounded idle safety timeout).
 */
class GestureBridgeAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "GestureBridge"
        private const val DEFAULT_IDLE_LEASE_MS = 12_000L

        @Volatile
        var instance: GestureBridgeAccessibilityService? = null
            private set

        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingCallbacks = mutableListOf<(GestureBridgeAccessibilityService?) -> Unit>()
        private var pendingTimeoutRunnable: Runnable? = null
        private var idleShutdownRunnable: Runnable? = null

        /**
         * Ensures this gesture bridge is bound and passes its live instance to [onReady] on the
         * Main Thread. If `WRITE_SECURE_SETTINGS` is unavailable or binding times out, passes `null`
         * so callers can fall back cleanly without hanging.
         */
        fun acquireAndRun(
            context: Context,
            timeoutMs: Long = 1500L,
            leaseMs: Long = DEFAULT_IDLE_LEASE_MS,
            onReady: (GestureBridgeAccessibilityService?) -> Unit
        ) {
            val appCtx = context.applicationContext
            mainHandler.post {
                val active = instance
                if (active != null) {
                    touchIdleLeaseLocked(appCtx, leaseMs)
                    onReady(active)
                    return@post
                }
                if (AccessibilityHelper.isWatchdogActive(appCtx) ||
                    AccessibilityHelper.isInstaPayRecentlyInForeground(appCtx) ||
                    !AccessibilityHelper.hasSecureSettingsPermission(appCtx)
                ) {
                    onReady(null)
                    return@post
                }

                pendingCallbacks.add(onReady)
                val isFirstWaiter = pendingCallbacks.size == 1
                if (isFirstWaiter) {
                    AccessibilityHelper.setGestureBridgeEnabled(appCtx, true)
                    pendingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    val timeout = Runnable {
                        pendingTimeoutRunnable = null
                        val waiters = ArrayList(pendingCallbacks)
                        pendingCallbacks.clear()
                        val bound = instance
                        if (bound == null) {
                            Log.w(TAG, "Timed out waiting for GestureBridge bind -> cleaning up")
                            AccessibilityHelper.setGestureBridgeEnabled(appCtx, false)
                        } else {
                            touchIdleLeaseLocked(appCtx, leaseMs)
                        }
                        waiters.forEach { cb ->
                            try { cb(bound) } catch (_: Throwable) {}
                        }
                    }
                    pendingTimeoutRunnable = timeout
                    mainHandler.postDelayed(timeout, timeoutMs.coerceIn(300L, 3000L))
                }
            }
        }

        /** Extends the idle auto-shutdown safety timer while a multi-step scroll capture is active. */
        fun touchIdleLease(context: Context, leaseMs: Long = DEFAULT_IDLE_LEASE_MS) {
            val appCtx = context.applicationContext
            mainHandler.post {
                if (instance != null) {
                    touchIdleLeaseLocked(appCtx, leaseMs)
                }
            }
        }

        /** Immediately tears down the gesture bridge so `MotionEventInjector` is uninstalled with 0ms delay. */
        fun releaseNow(context: Context) {
            val appCtx = context.applicationContext
            mainHandler.post {
                pendingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingTimeoutRunnable = null
                idleShutdownRunnable?.let { mainHandler.removeCallbacks(it) }
                idleShutdownRunnable = null

                if (pendingCallbacks.isNotEmpty()) {
                    val waiters = ArrayList(pendingCallbacks)
                    pendingCallbacks.clear()
                    waiters.forEach { cb ->
                        try { cb(null) } catch (_: Throwable) {}
                    }
                }

                val active = instance
                instance = null
                if (active != null) {
                    try { active.disableSelf() } catch (_: Throwable) {}
                }
                AccessibilityHelper.setGestureBridgeEnabled(appCtx, false)
            }
        }

        private fun touchIdleLeaseLocked(appCtx: Context, leaseMs: Long) {
            idleShutdownRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                idleShutdownRunnable = null
                Log.d(TAG, "Idle lease expired -> auto-disabling GestureBridge for 0-lag native touch")
                releaseNow(appCtx)
            }
            idleShutdownRunnable = r
            mainHandler.postDelayed(r, leaseMs.coerceIn(1000L, 30_000L))
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (AccessibilityHelper.isWatchdogActive(this) ||
            AccessibilityHelper.isInstaPayRecentlyInForeground(this)
        ) {
            releaseNow(this)
            return
        }
        instance = this
        Log.d(TAG, "GestureBridge connected on-demand")
        mainHandler.post {
            pendingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingTimeoutRunnable = null
            val waiters = ArrayList(pendingCallbacks)
            pendingCallbacks.clear()
            if (waiters.isEmpty()) {
                // Bound unexpectedly without an active scroll consumer -> auto-disable right away
                touchIdleLeaseLocked(applicationContext, 1500L)
            } else {
                touchIdleLeaseLocked(applicationContext, DEFAULT_IDLE_LEASE_MS)
                waiters.forEach { cb ->
                    try { cb(this@GestureBridgeAccessibilityService) } catch (_: Throwable) {}
                }
            }
        }
    }

    fun dispatchGestureSafe(
        gesture: GestureDescription,
        callback: GestureResultCallback?,
        cbHandler: Handler?
    ): Boolean {
        return try {
            touchIdleLease(this, DEFAULT_IDLE_LEASE_MS)
            dispatchGesture(gesture, callback, cbHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGestureSafe failed: ${t.message}")
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}
