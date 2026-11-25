package com.fasha.threefingershot

import android.content.Context
import android.os.Build
import androidx.annotation.Keep
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Official Shizuku UserService running under the user-authorized ADB (UID 2000) context
 * to grant developer setup permissions (WRITE_SECURE_SETTINGS, Usage Access, Battery
 * Exemption, and runtime permissions) in one tap without requiring a PC cable.
 */
@Keep
class ShizukuSetupService : IShizukuSetupService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun grantDeveloperPermissions(pkgName: String?): Boolean {
        if (pkgName != "com.fasha.threefingershot") return false

        val commands = mutableListOf(
            listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.WRITE_SECURE_SETTINGS"),
            listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.CAMERA"),
            listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.RECORD_AUDIO"),
            listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.READ_PHONE_STATE"),
            listOf("/system/bin/cmd", "appops", "set", pkgName, "GET_USAGE_STATS", "allow"),
            listOf("/system/bin/cmd", "appops", "set", pkgName, "RUN_IN_BACKGROUND", "allow"),
            listOf("/system/bin/cmd", "appops", "set", pkgName, "RUN_ANY_IN_BACKGROUND", "allow"),
            listOf("/system/bin/cmd", "appops", "set", pkgName, "PROJECT_MEDIA", "allow"),
            listOf("/system/bin/cmd", "deviceidle", "whitelist", "+$pkgName"),
            listOf("/system/bin/am", "set-standby-bucket", pkgName, "active")
        )

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            commands.add(listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.WRITE_EXTERNAL_STORAGE"))
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            commands.add(listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.READ_EXTERNAL_STORAGE"))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            commands.add(listOf("/system/bin/cmd", "package", "grant", pkgName, "android.permission.POST_NOTIFICATIONS"))
            commands.add(listOf("/system/bin/cmd", "appops", "set", pkgName, "ACCESS_RESTRICTED_SETTINGS", "allow"))
        }

        var secureSettingsOk = false
        for ((index, args) in commands.withIndex()) {
            val ok = runCmd(args)
            if (index == 0) {
                secureSettingsOk = ok
            }
        }
        return secureSettingsOk
    }

    private fun runCmd(args: List<String>): Boolean {
        return try {
            val proc = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        }
    }
}
