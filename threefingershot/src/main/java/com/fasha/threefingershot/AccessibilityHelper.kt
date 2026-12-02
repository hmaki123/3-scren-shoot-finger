package com.fasha.threefingershot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.accessibility.AccessibilityManager
import java.io.File

object AccessibilityHelper {

    private const val TAG = "AccessibilityHelper"
    const val ACTION_WAKE_MAIN_PROCESS = "com.fasha.threefingershot.ACTION_WAKE_MAIN_PROCESS"
    const val ACTION_RESUME_FROM_INSTAPAY_DORMANT = "com.fasha.threefingershot.ACTION_RESUME_FROM_INSTAPAY_DORMANT"
    const val ACTION_TRIGGER_SMART_LENS = "com.fasha.threefingershot.ACTION_TRIGGER_SMART_LENS"
    const val ACTION_DISABLE_SERVICE_SELF = "com.fasha.threefingershot.ACTION_DISABLE_SERVICE_SELF"
    const val ACTION_REFRESH_CALL_CALLBACK = "com.fasha.threefingershot.ACTION_REFRESH_CALL_CALLBACK"
    const val PERMISSION_INTERNAL_CONTROL = "com.fasha.threefingershot.permission.INTERNAL_CONTROL"

    private const val PREFS_CONTROL = "fasha_service_control"
    private const val KEY_USER_MANUALLY_DISABLED = "user_manually_disabled"
    private const val MARKER_WATCH_ACTIVE = "fasha_watchdog_active.flag"
    private const val MARKER_MANUAL_DISABLED = "fasha_manual_disabled.flag"
    private const val MARKER_SERVICE_CONNECTED = "fasha_service_connected.txt"
    private const val MARKER_LAST_RESET_TS = "fasha_last_reset_ts.txt"
    private const val LOCK_SECURE_SETTINGS = "fasha_secure_settings.lock"

    private val appHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val resetLock = Any()
    private var pendingResetRunnable: Runnable? = null
    private var pendingResetOnComplete: (() -> Unit)? = null
    private var pendingResetWakeLock: android.os.PowerManager.WakeLock? = null

    /**
     * Cross-process file lock serializing read-modify-write mutations to
     * `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` across `:main`, `:settings`, and `:watchdog`,
     * preventing races that drop sibling services (like FalconNotch) or corrupt AMS state.
     */
    private inline fun <T> withSecureSettingsLock(context: Context, block: () -> T): T {
        val appCtx = context.applicationContext
        val lockFile = try {
            File(appCtx.filesDir, LOCK_SECURE_SETTINGS)
        } catch (_: Throwable) {
            return block()
        }
        var raf: java.io.RandomAccessFile? = null
        var fileLock: java.nio.channels.FileLock? = null
        return try {
            raf = java.io.RandomAccessFile(lockFile, "rw")
            fileLock = raf.channel.lock()
            block()
        } catch (_: Throwable) {
            block()
        } finally {
            try { fileLock?.release() } catch (_: Throwable) {}
            try { raf?.close() } catch (_: Throwable) {}
        }
    }

    fun setServiceConnectedMarker(context: Context, connected: Boolean, wallTimeMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        try {
            val file = File(appCtx.filesDir, MARKER_SERVICE_CONNECTED)
            if (connected) {
                val pid = try { Process.myPid() } catch (_: Throwable) { 0 }
                file.writeText("$wallTimeMs:$pid")
            } else if (file.exists()) {
                file.delete()
            }
        } catch (_: Throwable) {}
    }

    fun getServiceConnectedMarkerTime(context: Context): Long {
        val appCtx = context.applicationContext
        return try {
            val file = File(appCtx.filesDir, MARKER_SERVICE_CONNECTED)
            if (!file.exists()) return 0L
            val raw = file.readText().trim()
            raw.substringBefore(':').toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun getServiceConnectedMarkerPid(context: Context): Int {
        val appCtx = context.applicationContext
        return try {
            val file = File(appCtx.filesDir, MARKER_SERVICE_CONNECTED)
            if (!file.exists()) return 0
            val raw = file.readText().trim()
            if (!raw.contains(':')) return 0
            raw.substringAfter(':').toIntOrNull() ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun isProcessPidAlive(context: Context, pid: Int): Boolean {
        if (pid <= 0) return true
        // Query ActivityManager first: on Android 15/16 (/proc mounted hidepid=invisible),
        // cross-process procfs lookups fail under SELinux even for the same UID,
        // whereas runningAppProcesses reliably returns every live process in our own UID.
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val procs = am?.runningAppProcesses
            if (!procs.isNullOrEmpty()) {
                return procs.any { it.pid == pid && it.processName == context.packageName }
            }
        } catch (_: Throwable) {}
        return true
    }

    fun hasServiceConnectedMarker(context: Context): Boolean {
        return getServiceConnectedMarkerTime(context) > 0L
    }

    fun isMainProcess(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val proc = android.app.Application.getProcessName()
                proc.isNullOrEmpty() || proc == context.packageName
            } else {
                true
            }
        } catch (_: Throwable) {
            true
        }
    }

    fun isResetCooldownActive(context: Context, cooldownMs: Long = 25_000L): Boolean {
        val appCtx = context.applicationContext
        return try {
            val file = File(appCtx.filesDir, MARKER_LAST_RESET_TS)
            if (!file.exists()) return false
            val lastTs = file.readText().trim().toLongOrNull() ?: return false
            val delta = System.currentTimeMillis() - lastTs
            delta in 0 until cooldownMs
        } catch (_: Throwable) {
            false
        }
    }

    fun recordResetAttempt(context: Context, nowWallMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        try {
            File(appCtx.filesDir, MARKER_LAST_RESET_TS).writeText(nowWallMs.toString())
        } catch (_: Throwable) {}
    }

    /**
     * Cross-process safe disk flag so `:main` and `:watchdog` NEVER read stale in-memory
     * SharedPreferences caches when coordinating InstaPay Bank Mode.
     */
    fun setWatchdogActive(context: Context, active: Boolean, wallTimeMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        try {
            val file = File(appCtx.filesDir, MARKER_WATCH_ACTIVE)
            if (active) {
                file.writeText(wallTimeMs.toString())
            } else {
                if (file.exists()) file.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "setWatchdogActive marker failed: ${e.message}")
        }
        try {
            appCtx.getSharedPreferences(InstaPayWatchdogService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(InstaPayWatchdogService.KEY_WATCH_ACTIVE, active)
                .apply()
        } catch (_: Exception) {}
    }

    fun getWatchdogStartWallTime(context: Context): Long {
        val appCtx = context.applicationContext
        return try {
            val file = File(appCtx.filesDir, MARKER_WATCH_ACTIVE)
            if (!file.exists()) return 0L
            val parsed = file.readText().trim().toLongOrNull() ?: 0L
            if (parsed > 1_000_000_000_000L) parsed else file.lastModified()
        } catch (_: Exception) {
            0L
        }
    }

    fun isWatchdogActive(context: Context): Boolean {
        val appCtx = context.applicationContext
        return try {
            File(appCtx.filesDir, MARKER_WATCH_ACTIVE).exists()
        } catch (_: Exception) {
            try {
                appCtx.getSharedPreferences(InstaPayWatchdogService.PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(InstaPayWatchdogService.KEY_WATCH_ACTIVE, false)
            } catch (_: Exception) {
                false
            }
        }
    }

    fun setUserManuallyDisabled(context: Context, disabled: Boolean) {
        val appCtx = context.applicationContext
        try {
            val file = File(appCtx.filesDir, MARKER_MANUAL_DISABLED)
            if (disabled) {
                if (!file.exists()) file.writeText("1")
            } else {
                if (file.exists()) file.delete()
            }
        } catch (_: Exception) {}
        try {
            appCtx.getSharedPreferences(PREFS_CONTROL, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USER_MANUALLY_DISABLED, disabled)
                .apply()
        } catch (_: Exception) {}
    }

    fun isUserManuallyDisabled(context: Context): Boolean {
        val appCtx = context.applicationContext
        return try {
            // Cross-process single source of truth: never fall through to stale per-process SharedPreferences
            // when the disk marker has been deleted by another process (:main vs :watchdog).
            File(appCtx.filesDir, MARKER_MANUAL_DISABLED).exists()
        } catch (_: Exception) {
            try {
                appCtx.getSharedPreferences(PREFS_CONTROL, Context.MODE_PRIVATE)
                    .getBoolean(KEY_USER_MANUALLY_DISABLED, false)
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Checks if [ThreeFingerAccessibilityService] is genuinely bound and active.
     * - Inside `:main`, [ThreeFingerAccessibilityService.instance] is the ground truth so a zombie
     *   entry in Settings.Secure NEVER fools callers into skipping auto-recovery.
     * - From sibling processes (`:watchdog`, `:settings`, `:lens`, `:recorder`), verifies BOTH our
     *   cross-process live connection marker AND Android's AccessibilityManager bound list.
     */
    fun isServiceBound(context: Context): Boolean {
        val inst = ThreeFingerAccessibilityService.instance
        if (inst != null) {
            return !inst.isPausedForBanking()
        }
        if (isMainProcess(context)) {
            return false
        }
        return try {
            val markerTime = getServiceConnectedMarkerTime(context)
            if (markerTime <= 0L) return false
            val markerPid = getServiceConnectedMarkerPid(context)
            if (markerPid > 0 && !isProcessPidAlive(context, markerPid)) {
                // Main process was SIGKILL'd by lmkd / XOS reclaim_process_avail -> marker is stale!
                setServiceConnectedMarker(context, false)
                return false
            }
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return isServiceInSecureSettings(context)
            val expectedPkg = context.packageName
            val expectedCls = ThreeFingerAccessibilityService::class.java.name
            val expectedId = "$expectedPkg/$expectedCls"
            val shortId = "$expectedPkg/.ThreeFingerAccessibilityService"
            val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            val boundInAm = enabledServices.any { info ->
                val si = info.resolveInfo?.serviceInfo
                info.id.equals(expectedId, ignoreCase = true) ||
                    info.id.equals(shortId, ignoreCase = true) ||
                    (si != null && si.packageName == expectedPkg &&
                        (si.name == expectedCls || si.name.endsWith(".ThreeFingerAccessibilityService")))
            }
            if (boundInAm) return true
            // Android 15/16 AMS updates getEnabledAccessibilityServiceList asynchronously after
            // onServiceConnected(); avoid misclassifying a freshly connected service as unbound!
            val ageMs = System.currentTimeMillis() - markerTime
            if (ageMs in 0L..4_500L && !isWatchdogActive(context) && isServiceInSecureSettings(context)) {
                return true
            }
            Log.w(TAG, "isServiceBound=false (markerPid=$markerPid, ageMs=$ageMs, enabled=${enabledServices.size})")
            false
        } catch (e: Exception) {
            Log.w(TAG, "Error checking bound accessibility services", e)
            hasServiceConnectedMarker(context) && isServiceInSecureSettings(context)
        }
    }

    /**
     * Schedules an application-scoped self-heal OFF -> 750ms -> ON reset if the OS silently detached
     * our AccessibilityService into a zombie state while Settings.Secure still lists it enabled.
     */
    fun scheduleSelfHealReset(context: Context, delayMs: Long = 1200L) {
        val appCtx = context.applicationContext
        appHandler.postDelayed({
            try {
                if (!isServiceBound(appCtx) &&
                    !isUserManuallyDisabled(appCtx) &&
                    !isWatchdogActive(appCtx) &&
                    !isResetCooldownActive(appCtx, cooldownMs = 25_000L) &&
                    hasSecureSettingsPermission(appCtx) &&
                    isServiceInSecureSettings(appCtx) &&
                    !isInstaPayRecentlyInForeground(appCtx)
                ) {
                    Log.w(TAG, "Self-healing zombie AccessibilityService via safe 750ms OFF -> ON reset")
                    forceResetAndEnable(appCtx)
                }
            } catch (_: Throwable) {}
        }, delayMs)
    }

    fun isServiceInSecureSettings(context: Context): Boolean {
        val expected = ComponentName(context, ThreeFingerAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            val component = ComponentName.unflattenFromString(splitter.next())
            if (component != null && component == expected) return true
        }
        return false
    }

    fun isServiceActive(context: Context): Boolean {
        return isServiceBound(context)
    }

    fun hasSecureSettingsPermission(context: Context): Boolean {
        return context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    fun isInstaPayPackage(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val l = s.lowercase()
        return l == "com.egyptianbanks.instapay" ||
            l.contains("instapay") ||
            l.contains("egyptianbanks")
    }

    fun isInstaPayLabel(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val l = s.lowercase()
        // Never falsely match Instagram (English or Arabic)
        if (l.contains("instagram") || l.contains("\u062c\u0631\u0627\u0645") || l.contains("\u063a\u0631\u0627\u0645")) {
            return false
        }
        return l.contains("instapay") ||
            (l.contains("insta") && l.contains("pay")) ||
            l.contains("egyptianbanks") ||
            l.contains("\u0627\u0646\u0633\u062a\u0627\u0628\u0627\u064a") || // انستاباي
            l.contains("\u0625\u0646\u0633\u062a\u0627\u0628\u0627\u064a") || // إنستاباي
            l.contains("\u0627\u0646\u0633\u062a\u0627 \u0628\u0627\u064a") || // انستا باي
            l.contains("\u0625\u0646\u0633\u062a\u0627 \u0628\u0627\u064a")    // إنستا باي
    }

    /**
     * Restricts label-based InstaPay detection to short launcher/starting-window titles,
     * never long notification banners or SystemUI shades mentioning InstaPay.
     */
    fun isLaunchSplashOrTriggerLabel(pkg: String, cls: String?, label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        val trimmed = label.trim()
        if (trimmed.length > 36) return false
        val trimmedLower = trimmed.lowercase()
        if (trimmedLower.contains("has stopped") ||
            trimmedLower.contains("isn't responding") ||
            trimmedLower.contains("not responding") ||
            trimmedLower.contains("\u062a\u0648\u0642\u0641") // توقف
        ) {
            return false
        }
        val clsLower = cls?.lowercase() ?: ""
        if (clsLower.contains("dialog")) return false
        if (pkg == "com.android.systemui" &&
            !clsLower.contains("splash") &&
            !clsLower.contains("starting")
        ) {
            return false
        }
        return isInstaPayLabel(trimmed)
    }

    internal data class UsageEventRecord(
        val packageName: String,
        val className: String?,
        val eventType: Int,
        val timeStamp: Long
    )

    internal fun isOverlayPackageForUsage(pkg: String, cls: String?, selfPackage: String): Boolean {
        val l = pkg.lowercase()
        val c = cls?.lowercase() ?: ""
        val isSettingsCredential = l == "com.android.settings" && (
            c.contains("confirm") || c.contains("biometric") || c.contains("credential") ||
                c.contains("password") || c.contains("fingerprint") || c.contains("lock") ||
                c.contains("dialog") || c.contains("chooser")
            )
        return l == "android" ||
            l == selfPackage.lowercase() ||
            l == "com.android.systemui" ||
            l == "com.google.android.gms" ||
            l == "com.fasha.keyboard" ||
            isSettingsCredential ||
            l.contains("applock") ||
            l.contains("biometric") ||
            l.contains("fingerprint") ||
            l.contains("permissioncontroller") ||
            l.contains("inputmethod") ||
            l.contains("keyboard") ||
            l.contains("gboard")
    }

    internal fun computeInstaPayForegroundFromEvents(
        records: Iterable<UsageEventRecord>,
        selfPackage: String
    ): Boolean {
        val activeInstaCounts = HashMap<String, Int>()
        var lastInstaResumed = 0L
        var lastInstaStopped = 0L
        var lastLauncherOrAppResumed = 0L
        for (rec in records) {
            val pkg = rec.packageName
            val cls = rec.className
            val ts = rec.timeStamp
            if (isInstaPayPackage(pkg)) {
                val actKey = cls ?: pkg
                when (rec.eventType) {
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> {
                        activeInstaCounts[actKey] = (activeInstaCounts[actKey] ?: 0) + 1
                        if (ts >= lastInstaResumed) lastInstaResumed = ts
                    }
                    android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED -> {
                        val next = ((activeInstaCounts[actKey] ?: 1) - 1).coerceAtLeast(0)
                        if (next == 0) activeInstaCounts.remove(actKey) else activeInstaCounts[actKey] = next
                        if (ts >= lastInstaStopped) lastInstaStopped = ts
                    }
                }
            } else if (rec.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) {
                if (!isOverlayPackageForUsage(pkg, cls, selfPackage)) {
                    // If an InstaPay activity crashed (no ACTIVITY_STOPPED), resuming another real
                    // app or Launcher must invalidate stale activeInstaCounts immediately.
                    activeInstaCounts.clear()
                    if (ts >= lastLauncherOrAppResumed) {
                        lastLauncherOrAppResumed = ts
                    }
                }
            }
        }
        return lastInstaResumed > 0L &&
            lastInstaResumed >= lastLauncherOrAppResumed &&
            (activeInstaCounts.isNotEmpty() || lastInstaResumed >= lastInstaStopped)
    }

    /**
     * Checks if InstaPay is currently in the foreground by tracking active InstaPay activity
     * instance counts across [lookbackMs] (handles SplashActivity -> MainActivity transitions cleanly).
     */
    fun isInstaPayRecentlyInForeground(context: Context, lookbackMs: Long = 10 * 60_000L): Boolean {
        if (!hasUsageStatsPermission(context)) return false
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager
                ?: return false
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - lookbackMs, now) ?: return false
            val event = android.app.usage.UsageEvents.Event()
            val records = ArrayList<UsageEventRecord>()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED ||
                    event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED
                ) {
                    records.add(UsageEventRecord(pkg, event.className, event.eventType, event.timeStamp))
                }
            }
            computeInstaPayForegroundFromEvents(records, context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Unfreezes the main application process (e.g. from Transsion Usf_Hiber) right before
     * AccessibilityManagerService attempts to bind ThreeFingerAccessibilityService.
     */
    fun wakeMainProcess(context: Context) {
        try {
            val wakeIntent = Intent(context, BootReceiver::class.java).apply {
                action = ACTION_WAKE_MAIN_PROCESS
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            context.sendBroadcast(wakeIntent)
        } catch (e: Exception) {
            Log.w(TAG, "wakeMainProcess failed: ${e.message}")
        }
    }

    /**
     * Toggles or sets the accessibility service ON or OFF using exact ComponentName matching
     * so sibling packages sharing a prefix are never accidentally stripped.
     */
    fun setServiceEnabled(
        context: Context,
        enabled: Boolean,
        openSettingsFallback: Boolean = true
    ): Boolean {
        if (hasSecureSettingsPermission(context)) {
            return withSecureSettingsLock(context) {
                try {
                    if (enabled) {
                        wakeMainProcess(context)
                    }
                    val expected = ComponentName(context, ThreeFingerAccessibilityService::class.java)
                    val componentFull = expected.flattenToString()
                    val current = Settings.Secure.getString(
                        context.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    ) ?: ""
                    val list = current.split(":")
                        .filter { it.isNotBlank() && it != "\"\"" && it != "null" }
                        .toMutableList()

                    fun matchesExpected(entry: String): Boolean {
                        val cn = ComponentName.unflattenFromString(entry)
                        return cn != null && cn == expected
                    }

                    if (enabled) {
                        list.removeAll { matchesExpected(it) }
                        list.add(componentFull)
                        val newSetting = list.joinToString(":")
                        Settings.Secure.putString(
                            context.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            newSetting
                        )
                        Settings.Secure.putInt(
                            context.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            1
                        )
                        Log.w(TAG, "Accessibility enabled for $componentFull")
                    } else {
                        val bridgeComponent = ComponentName(context, GestureBridgeAccessibilityService::class.java)
                        list.removeAll { entry ->
                            val cn = ComponentName.unflattenFromString(entry)
                            cn != null && (cn == expected || cn == bridgeComponent)
                        }
                        try { GestureBridgeAccessibilityService.instance?.disableSelf() } catch (_: Throwable) {}
                        val newSetting = list.joinToString(":")
                        Settings.Secure.putString(
                            context.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            newSetting
                        )
                        Settings.Secure.putInt(
                            context.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            if (list.isNotEmpty()) 1 else 0
                        )
                        Log.w(TAG, "Accessibility disabled cleanly for $componentFull")
                    }
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Error updating secure settings", e)
                    false
                }
            }
        } else {
            if (enabled && openSettingsFallback) {
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {}
            }
            return false
        }
    }

    /**
     * Toggles the ephemeral [GestureBridgeAccessibilityService] on-demand via `WRITE_SECURE_SETTINGS`
     * without disturbing [ThreeFingerAccessibilityService] or any other enabled service.
     */
    fun setGestureBridgeEnabled(context: Context, enabled: Boolean): Boolean {
        if (!hasSecureSettingsPermission(context)) return false
        return withSecureSettingsLock(context) {
            try {
                val expected = ComponentName(context, GestureBridgeAccessibilityService::class.java)
                val componentFull = expected.flattenToString()
                val current = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                val list = current.split(":")
                    .filter { it.isNotBlank() && it != "\"\"" && it != "null" }
                    .toMutableList()

                fun matchesBridge(entry: String): Boolean {
                    val cn = ComponentName.unflattenFromString(entry)
                    return cn != null && cn == expected
                }

                val alreadyPresent = list.any { matchesBridge(it) }
                if (enabled) {
                    if (!alreadyPresent) {
                        list.add(componentFull)
                        Settings.Secure.putString(
                            context.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            list.joinToString(":")
                        )
                        Settings.Secure.putInt(
                            context.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            1
                        )
                    }
                } else {
                    if (alreadyPresent) {
                        list.removeAll { matchesBridge(it) }
                        Settings.Secure.putString(
                            context.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            list.joinToString(":")
                        )
                        Settings.Secure.putInt(
                            context.contentResolver,
                            Settings.Secure.ACCESSIBILITY_ENABLED,
                            if (list.isNotEmpty()) 1 else 0
                        )
                    }
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "setGestureBridgeEnabled($enabled) failed: ${e.message}")
                false
            }
        }
    }

    fun isResetPending(): Boolean = synchronized(resetLock) { pendingResetRunnable != null }

    /** Cancels any pending OFF->ON reset edge (e.g. if user disabled the service or InstaPay opened). */
    fun cancelPendingReset() {
        val cancelledCallback: (() -> Unit)?
        val wlToRelease: android.os.PowerManager.WakeLock?
        synchronized(resetLock) {
            pendingResetRunnable?.let { appHandler.removeCallbacks(it) }
            pendingResetRunnable = null
            cancelledCallback = pendingResetOnComplete
            pendingResetOnComplete = null
            wlToRelease = pendingResetWakeLock
            pendingResetWakeLock = null
        }
        try {
            if (wlToRelease?.isHeld == true) wlToRelease.release()
        } catch (_: Throwable) {}
        cancelledCallback?.invoke()
    }

    /**
     * Forces a clean Settings.Secure edge transition (OFF -> 750ms -> ON) on an application-scoped
     * Handler so Android 15/16 AccessibilityManagerService completes unbinding cleanly without
     * duplicate ConnectionRecords or Crashed services poisoning, and Activity destruction NEVER
     * orphans the service in the OFF state.
     *
     * Holds a short 3.5s PARTIAL_WAKE_LOCK + arms an OS-side backup alarm BEFORE stripping
     * Settings.Secure so Infinix XOS `Usf_Hiber` cannot freeze the UID at ~650ms mid-reset!
     */
    fun forceResetAndEnable(
        context: Context,
        @Suppress("UNUSED_PARAMETER") callerHandler: Handler? = null,
        ignoreInstaPayCheck: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        if (!hasSecureSettingsPermission(context)) {
            onComplete?.invoke()
            return
        }
        val appCtx = context.applicationContext
        cancelPendingReset()
        recordResetAttempt(appCtx)
        setServiceConnectedMarker(appCtx, false)

        val wl = try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Fasha:A11yResetGuard")?.apply {
                setReferenceCounted(false)
                acquire(3_500L)
            }
        } catch (_: Throwable) {
            null
        }

        // Arm an OS-side safety alarm before dropping out of XOS AccessibilityService whitelist
        if (!isUserManuallyDisabled(appCtx) && !isWatchdogActive(appCtx)) {
            ServiceKeepAliveHelper.scheduleImmediateReviveCheck(appCtx, delayMs = 2500L)
        }

        val r = Runnable {
            val heldWl: android.os.PowerManager.WakeLock?
            synchronized(resetLock) {
                pendingResetRunnable = null
                pendingResetOnComplete = null
                heldWl = pendingResetWakeLock
                pendingResetWakeLock = null
            }
            try {
                if (!isUserManuallyDisabled(appCtx) &&
                    (ignoreInstaPayCheck || !isInstaPayRecentlyInForeground(appCtx))
                ) {
                    wakeMainProcess(appCtx)
                    setServiceEnabled(appCtx, true, openSettingsFallback = false)
                }
            } finally {
                try {
                    if (heldWl?.isHeld == true) heldWl.release()
                } catch (_: Throwable) {}
                onComplete?.invoke()
            }
        }
        synchronized(resetLock) {
            pendingResetRunnable = r
            pendingResetOnComplete = onComplete
            pendingResetWakeLock = wl
        }
        // Set pendingResetRunnable BEFORE disabling so onUnbind() knows a self-heal reset is in progress
        setServiceEnabled(appCtx, false, openSettingsFallback = false)
        wakeMainProcess(appCtx)
        appHandler.postDelayed(r, 750L)
    }
}
