package com.fasha.threefingershot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Coordinates 1-tap developer permission setup through Shizuku when Shizuku is running on the device.
 */
object ShizukuSetupHelper {

    private const val TAG = "ShizukuSetupHelper"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val REQ_CODE_SHIZUKU = 7021

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var setupInFlight = false

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder() && !Shizuku.isPreV11()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuRunning()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission() {
        try {
            Shizuku.requestPermission(REQ_CODE_SHIZUKU)
        } catch (t: Throwable) {
            Log.w(TAG, "requestShizukuPermission failed: ${t.message}")
        }
    }

    fun openShizukuApp(context: Context): Boolean {
        return try {
            val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: return false
            context.startActivity(launch)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun activateAllViaShizuku(context: Context, onResult: (Boolean) -> Unit) {
        if (!hasShizukuPermission()) {
            onResult(false)
            return
        }
        if (setupInFlight) return
        setupInFlight = true

        val appCtx = context.applicationContext
        val args = Shizuku.UserServiceArgs(
            ComponentName(appCtx.packageName, ShizukuSetupService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_setup")
            .debuggable(false)
            .version(1)

        var completed = false
        lateinit var connection: ServiceConnection

        val timeoutRunnable = Runnable {
            if (!completed) {
                completed = true
                setupInFlight = false
                try { Shizuku.unbindUserService(args, connection, true) } catch (_: Throwable) {}
                onResult(AccessibilityHelper.hasSecureSettingsPermission(appCtx))
            }
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !binder.pingBinder()) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    if (!completed) {
                        completed = true
                        setupInFlight = false
                        mainHandler.post { onResult(false) }
                    }
                    return
                }
                worker.execute {
                    var ok = false
                    try {
                        val svc = IShizukuSetupService.Stub.asInterface(binder)
                        ok = svc.grantDeveloperPermissions(appCtx.packageName)
                    } catch (t: Throwable) {
                        Log.e(TAG, "grantDeveloperPermissions RPC failed", t)
                    } finally {
                        try { Shizuku.unbindUserService(args, connection, true) } catch (_: Throwable) {}
                    }

                    mainHandler.post {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        if (completed) return@post
                        completed = true
                        setupInFlight = false

                        val hasSecure = ok || AccessibilityHelper.hasSecureSettingsPermission(appCtx)
                        if (hasSecure) {
                            AccessibilityHelper.setUserManuallyDisabled(appCtx, false)
                            if (AccessibilityHelper.isServiceInSecureSettings(appCtx) &&
                                !AccessibilityHelper.isServiceBound(appCtx)
                            ) {
                                AccessibilityHelper.forceResetAndEnable(appCtx) {
                                    mainHandler.post { onResult(true) }
                                }
                            } else {
                                AccessibilityHelper.setServiceEnabled(appCtx, true, openSettingsFallback = false)
                                onResult(true)
                            }
                        } else {
                            onResult(false)
                        }
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        mainHandler.postDelayed(timeoutRunnable, 8000L)
        try {
            Shizuku.bindUserService(args, connection)
        } catch (t: Throwable) {
            Log.e(TAG, "bindUserService failed", t)
            mainHandler.removeCallbacks(timeoutRunnable)
            if (!completed) {
                completed = true
                setupInFlight = false
                onResult(false)
            }
        }
    }
}
