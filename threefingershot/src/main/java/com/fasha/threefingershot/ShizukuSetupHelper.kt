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
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Coordinates instant (<300ms) 1-tap developer permission setup and silent APK updates
 * through Shizuku when Shizuku is running on the device.
 */
object ShizukuSetupHelper {

    private const val TAG = "ShizukuSetupHelper"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val REQ_CODE_SHIZUKU = 7021

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newCachedThreadPool()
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

    fun buildDeveloperSetupScript(pkgName: String, enableService: Boolean = true): String {
        val svc = "$pkgName/com.fasha.threefingershot.ThreeFingerAccessibilityService"
        return buildString {
            append("pm grant ").append(pkgName).append(" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1\n")
            append("EXIT_SECURE=\$?\n")
            append("pm grant ").append(pkgName).append(" android.permission.CAMERA >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.RECORD_AUDIO >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.READ_PHONE_STATE >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.READ_EXTERNAL_STORAGE >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.WRITE_EXTERNAL_STORAGE >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" GET_USAGE_STATS allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" PROJECT_MEDIA allow >/dev/null 2>&1\n")
            append("dumpsys deviceidle whitelist +").append(pkgName).append(" >/dev/null 2>&1\n")
            append("am set-standby-bucket ").append(pkgName).append(" active >/dev/null 2>&1\n")
            if (enableService) {
                append("CUR=\$(settings get secure enabled_accessibility_services)\n")
                append("case \":\$CUR:\" in\n")
                append("  *\":$svc:\"*) ;;\n")
                append("  *)\n")
                append("    if [ -z \"\$CUR\" ] || [ \"\$CUR\" = \"null\" ]; then\n")
                append("      settings put secure enabled_accessibility_services \"$svc\"\n")
                append("    else\n")
                append("      settings put secure enabled_accessibility_services \"\$CUR:$svc\"\n")
                append("    fi\n")
                append("    ;;\n")
                append("esac\n")
                append("settings put secure accessibility_enabled 1 >/dev/null 2>&1\n")
            }
            append("exit \$EXIT_SECURE\n")
        }
    }

    private fun runViaNewProcess(script: String, timeoutSec: Long = 10L): Boolean {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val proc = method.invoke(null, arrayOf("sh", "-c", script), null, null) as Process
            try { proc.outputStream.close() } catch (_: Throwable) {}
            val drainOut = Thread {
                try { proc.inputStream.readBytes() } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }
            val drainErr = Thread {
                try { proc.errorStream.readBytes() } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                false
            } else {
                drainOut.join(300)
                drainErr.join(300)
                proc.exitValue() == 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "newProcess path unavailable, falling back to UserService: ${t.message}")
            false
        }
    }

    /**
     * Silently installs an updated APK via Shizuku ADB session (`pm install -r -g`) and
     * automatically relaunches MainActivity once replacement completes.
     */
    fun installApkSilently(apkFile: File, pkgName: String): Boolean {
        if (!hasShizukuPermission() || !apkFile.exists() || apkFile.length() < 100_000L) return false
        if (!Regex("""^[a-zA-Z0-9_.]+$""").matches(pkgName)) return false
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val tmpApk = "/data/local/tmp/threefingershot_update.apk"
            val script =
                "cat > $tmpApk && " +
                "(nohup sh -c 'pm install -r -g $tmpApk >/dev/null 2>&1 && rm -f $tmpApk && am start -n $pkgName/com.fasha.threefingershot.MainActivity >/dev/null 2>&1; rm -f $tmpApk' >/dev/null 2>&1 &) && " +
                "echo READY"
            val proc = method.invoke(null, arrayOf("sh", "-c", script), null, null) as Process
            val outSb = StringBuilder()
            val drainOut = Thread {
                try { outSb.append(proc.inputStream.bufferedReader().readText()) } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }
            val drainErr = Thread {
                try { proc.errorStream.readBytes() } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }

            apkFile.inputStream().buffered(65536).use { input ->
                proc.outputStream.buffered(65536).use { output ->
                    input.copyTo(output, 65536)
                    output.flush()
                }
            }
            val finished = proc.waitFor(25, TimeUnit.SECONDS)
            if (!finished) {
                try { proc.destroyForcibly() } catch (_: Throwable) {}
                return false
            }
            drainOut.join(500)
            drainErr.join(200)
            proc.exitValue() == 0 && outSb.contains("READY")
        } catch (t: Throwable) {
            Log.w(TAG, "Silent Shizuku APK install failed: ${t.message}")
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
        AccessibilityHelper.setUserManuallyDisabled(appCtx, false)

        // Fast primary path: direct single-shell execution inside shizuku_server (<300ms, avoids Android 14/15 UserService cold-start issues)
        worker.execute {
            val fastOk = runViaNewProcess(buildDeveloperSetupScript(appCtx.packageName, enableService = true))
            if (fastOk || AccessibilityHelper.hasSecureSettingsPermission(appCtx)) {
                mainHandler.post {
                    setupInFlight = false
                    finalizeAccessibilityBinding(appCtx, onResult)
                }
                return@execute
            }

            // Fallback path: Shizuku UserService AIDL
            mainHandler.post {
                activateViaUserServiceFallback(appCtx, onResult)
            }
        }
    }

    private fun finalizeAccessibilityBinding(appCtx: Context, onResult: (Boolean) -> Unit) {
        AccessibilityHelper.setUserManuallyDisabled(appCtx, false)
        if (AccessibilityHelper.hasSecureSettingsPermission(appCtx)) {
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
            onResult(true)
        }
    }

    private fun activateViaUserServiceFallback(appCtx: Context, onResult: (Boolean) -> Unit) {
        val args = Shizuku.UserServiceArgs(
            ComponentName(appCtx.packageName, ShizukuSetupService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_setup")
            .debuggable(false)
            .version(2)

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
                            finalizeAccessibilityBinding(appCtx, onResult)
                        } else {
                            onResult(false)
                        }
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        mainHandler.postDelayed(timeoutRunnable, 12000L)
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
