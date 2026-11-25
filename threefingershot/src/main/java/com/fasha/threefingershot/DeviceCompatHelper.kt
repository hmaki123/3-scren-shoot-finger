package com.fasha.threefingershot

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Cross-OEM compatibility helpers so 3-Finger Shot works reliably across ALL Android devices
 * (Samsung, Xiaomi/Redmi/POCO, Pixel/AOSP, Oppo/Realme/OnePlus, Vivo, Huawei/Honor, Motorola,
 * Infinix/Tecno/Itel) rather than assuming Transsion/Infinix hardware.
 */
object DeviceCompatHelper {

    /** Known Transsion manufacturers that ship proprietary ITranGestureListener in IInputManager. */
    private val TRANSSION_BRANDS = setOf("infinix", "tecno", "itel", "transsion")

    /** Known OEM In-Call UI package names across major Android vendors. */
    val KNOWN_INCALL_PACKAGES: Set<String> = setOf(
        "com.sh.smart.caller",             // Infinix / Tecno / Itel (Transsion)
        "com.google.android.dialer",       // Pixel / Motorola / Nokia / stock Android
        "com.samsung.android.incallui",    // Samsung One UI
        "com.android.incallui",            // Xiaomi MIUI/HyperOS, Vivo, AOSP
        "com.android.dialer",              // AOSP / LineageOS
        "com.oplus.dialer",                // Oppo / OnePlus / Realme (ColorOS/OxygenOS)
        "com.coloros.incallui",            // Older ColorOS
        "com.oneplus.dialer",              // Older OxygenOS
        "com.huawei.contacts",             // Huawei / Honor EMUI/MagicOS
        "com.android.server.telecom"       // Android Telecom fallback
    )

    /** Dedicated view IDs for native in-call Record buttons across major OEM dialers. */
    val INCALL_RECORD_BUTTON_IDS: List<String> = listOf(
        // Transsion (Infinix / Tecno / Itel)
        "com.sh.smart.caller:id/record_button",
        "com.sh.smart.caller:id/voice_recording_button",
        "com.sh.smart.caller:id/voice_recording_button_flip",
        "com.sh.smart.caller:id/tv_recorder",
        "com.sh.smart.caller:id/record_icon",
        // Google Dialer
        "com.google.android.dialer:id/call_recording_button",
        // Samsung One UI
        "com.samsung.android.incallui:id/record_button",
        "com.samsung.android.incallui:id/voice_call_record_button",
        // Xiaomi / AOSP / ColorOS / OPlus
        "com.android.incallui:id/recordButton",
        "com.android.incallui:id/record_button",
        "com.oplus.dialer:id/record_button"
    )

    /** Generic slot IDs that must ALSO match a visible Record/Stop/Timer label before clicking. */
    val INCALL_LABEL_VERIFIED_SLOT_IDS: List<String> = listOf(
        "com.sh.smart.caller:id/incall_sixth_button",
        "com.sh.smart.caller:id/incall_fifth_button",
        "com.sh.smart.caller:id/incall_fourth_button",
        "com.sh.smart.caller:id/incall_third_button",
        "com.sh.smart.caller:id/incall_first_button",
        "com.sh.smart.caller:id/one_button",
        "com.sh.smart.caller:id/four_a_button",
        "com.sh.smart.caller:id/eight_button",
        "com.google.android.dialer:id/incall_fourth_button"
    )

    /** Returns true if the current device reports a Transsion OEM brand/manufacturer. */
    fun isTranssionDevice(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean {
        val m = manufacturer.trim().lowercase()
        val b = brand.trim().lowercase()
        return TRANSSION_BRANDS.any { m.contains(it) || b.contains(it) }
    }

    /** Returns true if a given package name belongs to a known OEM or AOSP In-Call UI. */
    fun isInCallPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (packageName in KNOWN_INCALL_PACKAGES) return true
        val lower = packageName.lowercase()
        return lower.contains("incallui") ||
            lower.contains("smart.caller") ||
            lower.endsWith(".dialer") ||
            lower.contains(".telecom")
    }

    /**
     * Checks whether saving into shared MediaStore folders requires legacy WRITE_EXTERNAL_STORAGE
     * (Android 9 / API 28). Android 10+ (API 29+) uses Scoped Storage without that permission.
     */
    fun hasMediaStoreWritePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Builds ordered list of OEM Autostart / Background Activity settings intents across all
     * major Android manufacturers, always ending with standard App Details Settings as fallback.
     */
    fun buildAutostartIntents(packageName: String): List<Intent> {
        val components = listOf(
            // Infinix / Tecno / Itel (Transsion XOS / HiOS)
            ComponentName("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"),
            ComponentName("com.transsion.phonemaster", "com.transsion.phonemaster.autostart.AutoStartActivity"),
            ComponentName("com.transsion.smartpanel", "com.transsion.smartpanel.autostart.AutoStartActivity"),
            // Xiaomi / Redmi / POCO (MIUI / HyperOS)
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            // Samsung One UI (Device Care / Battery)
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            ComponentName("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            // Oppo / Realme / OnePlus (ColorOS / OxygenOS)
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            // Vivo / iQOO
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            // Huawei / Honor
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            // Asus / Lenovo
            ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"),
            ComponentName("com.lenovo.security", "com.lenovo.security.purebackground.PureBackgroundActivity")
        )

        val result = ArrayList<Intent>(components.size + 1)
        for (cn in components) {
            result.add(
                Intent().apply {
                    component = cn
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        // Universal AOSP / Pixel / Motorola fallback: standard App Info screen
        result.add(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return result
    }

    /** Opens the first resolvable OEM Autostart / Background Settings screen on this device. */
    fun openAutostartSettings(context: Context): Boolean {
        val pm = context.packageManager
        for (intent in buildAutostartIntents(context.packageName)) {
            try {
                if (intent.resolveActivity(pm) != null) {
                    context.startActivity(intent)
                    return true
                }
            } catch (_: Throwable) {}
        }
        return false
    }
}
