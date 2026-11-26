package com.fasha.threefingershot

import androidx.annotation.Keep

/**
 * Pure Kotlin builder for the single-shell Shizuku developer setup script.
 * Holds zero Android framework/Looper/Handler state so it can be called safely from
 * Shizuku's isolated UserService (`app_process`) without touching UI-thread initializers.
 */
@Keep
object ShizukuScriptBuilder {

    fun buildDeveloperSetupScript(pkgName: String, enableService: Boolean = true): String {
        val svc = "$pkgName/com.fasha.threefingershot.ThreeFingerAccessibilityService"
        return buildString {
            append("appops set ").append(pkgName).append(" ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1\n")
            append("EXIT_SECURE=\$?\n")
            append("pm grant ").append(pkgName).append(" android.permission.CAMERA >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.RECORD_AUDIO >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.READ_PHONE_STATE >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.READ_EXTERNAL_STORAGE >/dev/null 2>&1\n")
            append("pm grant ").append(pkgName).append(" android.permission.WRITE_EXTERNAL_STORAGE >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" GET_USAGE_STATS allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1\n")
            append("appops set ").append(pkgName).append(" PROJECT_MEDIA allow >/dev/null 2>&1\n")
            append("dumpsys deviceidle whitelist +").append(pkgName).append(" >/dev/null 2>&1\n")
            append("am set-standby-bucket ").append(pkgName).append(" active >/dev/null 2>&1\n")
            append("EXIT_ACC=1\n")
            if (enableService) {
                append("CUR=\$(settings get secure enabled_accessibility_services 2>/dev/null)\n")
                append("case \":\$CUR:\" in\n")
                append("  *\":$svc:\"*) EXIT_ACC=0 ;;\n")
                append("  *)\n")
                append("    if [ -z \"\$CUR\" ] || [ \"\$CUR\" = \"null\" ]; then\n")
                append("      settings put secure enabled_accessibility_services \"$svc\" >/dev/null 2>&1 && EXIT_ACC=0\n")
                append("    else\n")
                append("      settings put secure enabled_accessibility_services \"\$CUR:$svc\" >/dev/null 2>&1 && EXIT_ACC=0\n")
                append("    fi\n")
                append("    ;;\n")
                append("esac\n")
                append("settings put secure accessibility_enabled 1 >/dev/null 2>&1\n")
            }
            append("if [ \"\$EXIT_SECURE\" -eq 0 ] || [ \"\$EXIT_ACC\" -eq 0 ]; then exit 0; else exit 1; fi\n")
        }
    }
}
