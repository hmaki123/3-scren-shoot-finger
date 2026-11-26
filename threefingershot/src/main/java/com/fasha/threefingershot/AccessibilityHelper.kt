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
    const val PERMISSION_INTERNAL_CONTROL = "com.fasha.threefingershot.permission.INTERNAL_CONTROL"

    private const val PREFS_CONTROL = "fasha_service_control"
    private const val KEY_USER_MANUALLY_DISABLED = "user_manually_disabled"
    private const val MARKER_WATCH_ACTIVE = "fasha_watchdog_active.flag"
    private const val MARKER_WATCH_TRIGGER = "fasha_watchdog_trigger.txt"
    private const val MARKER_MANUAL_DISABLED = "fasha_manual_disabled.flag"
    private const val MARKER_SERVICE_CONNECTED = "fasha_service_connected.txt"

    private val appHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val resetLock = Any()
    private var pendingResetRunnable: Runnable? = null
    private var pendingResetOnComplete: (() -> Unit)? = null

    /**
     * Cross-process safe disk flag so `:main` and `:watchdog` NEVER read stale in-memory
     * SharedPreferences caches when coordinating InstaPay Bank Mode.
     */
    fun setWatchdogActive(context: Context, active: Boolean) {
        val appCtx = context.applicationContext
        try {
            val file = File(appCtx.filesDir, MARKER_WATCH_ACTIVE)
            if (active) {
                if (!file.exists()) file.writeText("1")
            } else {
                if (file.exists()) file.delete()
                val triggerFile = File(appCtx.filesDir, MARKER_WATCH_TRIGGER)
                if (triggerFile.exists()) triggerFile.delete()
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

    fun saveWatchdogTriggerTime(context: Context, wallTimeMs: Long) {
        val appCtx = context.applicationContext
        try {
            File(appCtx.filesDir, MARKER_WATCH_TRIGGER).writeText(wallTimeMs.toString())
        } catch (_: Throwable) {}
    }

    fun getWatchdogTriggerTime(context: Context): Long {
        val appCtx = context.applicationContext
        return try {
            val f = File(appCtx.filesDir, MARKER_WATCH_TRIGGER)
            if (f.exists()) f.readText().trim().toLongOrNull() ?: 0L else 0L
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * Cross-process live connection marker written by [ThreeFingerAccessibilityService.onServiceConnected]
     * and deleted on pause/unbind/destroy, so `:watchdog` can verify genuine binding instead of
     * being fooled by a stale zombie entry in AccessibilityManager.
     */
    fun setServiceConnectedMarker(context: Context, connected: Boolean, wallTimeMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        try {
            val file = File(appCtx.filesDir, MARKER_SERVICE_CONNECTED)
            if (connected) {
                file.writeText(wallTimeMs.toString())
            } else if (file.exists()) {
                file.delete()
            }
        } catch (_: Throwable) {}
    }

    fun getServiceConnectedMarkerTime(context: Context): Long {
        val appCtx = context.applicationContext
        return try {
            val file = File(appCtx.filesDir, MARKER_SERVICE_CONNECTED)
            if (file.exists()) file.readText().trim().toLongOrNull() ?: 0L else 0L
        } catch (_: Throwable) {
            0L
        }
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
     * - Inside the main process (`:main`), [ThreeFingerAccessibilityService.instance] is the ground
     *   truth so a zombie entry in Settings.Secure NEVER fools MainActivity into showing "Ready"
     *   or skipping auto-recovery!
     * - From sibling processes (`:watchdog`, `:lens`, `:recorder`), verifies BOTH Android's
     *   AccessibilityManager list AND our cross-process live connection marker.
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
            if (!hasServiceConnectedMarker(context)) return false
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return isServiceInSecureSettings(context)
            val expectedPkg = context.packageName
            val expectedCls = ThreeFingerAccessibilityService::class.java.name
            val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            enabledServices.any { info ->
                val si = info.resolveInfo?.serviceInfo
                si != null && si.packageName == expectedPkg &&
                    (si.name == expectedCls || si.name.endsWith(".ThreeFingerAccessibilityService"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error checking bound accessibility services", e)
            hasServiceConnectedMarker(context) && isServiceInSecureSettings(context)
        }
    }

    /**
     * Schedules an application-scoped self-heal OFF -> ON reset if the OS silently detached
     * our AccessibilityService into a zombie state while Settings.Secure still lists it enabled.
     */
    fun scheduleSelfHealReset(context: Context, delayMs: Long = 800L) {
        val appCtx = context.applicationContext
        appHandler.postDelayed({
            try {
                if (!isServiceBound(appCtx) &&
                    !isUserManuallyDisabled(appCtx) &&
                    !isWatchdogActive(appCtx) &&
                    hasSecureSettingsPermission(appCtx) &&
                    isServiceInSecureSettings(appCtx) &&
                    !isInstaPayRecentlyInForeground(appCtx)
                ) {
                    Log.w(TAG, "Self-healing zombie AccessibilityService via OFF -> ON edge reset")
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

    data class UsageEventSnapshot(
        val packageName: String,
        val className: String?,
        val eventType: Int,
        val timeStamp: Long
    )

    const val USAGE_EVENT_RESUMED = 1
    const val USAGE_EVENT_PAUSED = 2
    const val USAGE_EVENT_STOPPED = 23

    /**
     * Returns true ONLY for transient system/auth/IME overlays that can legitimately sit on top
     * of InstaPay without the user leaving InstaPay. Full-screen user apps (including our own
     * MainActivity and Android Accessibility Settings) must NEVER be classified as overlays.
     */
    fun isOverlayOrTransientEvent(pkg: String, cls: String?, ownPackageName: String = "com.fasha.threefingershot"): Boolean {
        val l = pkg.lowercase()
        val c = cls?.lowercase() ?: ""

        if (l == "android") {
            return c.contains("chooser") ||
                c.contains("resolver") ||
                c.contains("biometric") ||
                c.contains("credential") ||
                c.contains("confirm") ||
                c.contains("grant") ||
                c.contains("applock")
        }

        if (l == ownPackageName.lowercase()) {
            // MainActivity is a full-screen user app; only our translucent capture overlays are transient.
            return c.contains("cropscreenshot") ||
                c.contains("screenrecordpermission") ||
                c.contains("smartlens")
        }

        if (l == "com.android.systemui" ||
            l == "com.google.android.gms" ||
            l == "com.fasha.keyboard"
        ) {
            return true
        }

        if (l == "com.android.settings") {
            if (c.contains("accessibility") || c.contains("subsettings")) {
                return false
            }
            return c.contains("confirmdevicecredential") ||
                c.contains("confirmlock") ||
                c.contains("biometric") ||
                c.contains("fingerprint") ||
                c.contains("password") ||
                c.contains("credential") ||
                c.contains("chooselock") ||
                c.contains("applock") ||
                c.contains("usbdialog") ||
                c.contains("usbmtp") ||
                c.contains("chooser") ||
                c.contains("dialog")
        }

        return l.contains("biometric") ||
            l.contains("fingerprint") ||
            l.contains("facelock") ||
            l.contains("faceunlock") ||
            l.contains("faceid") ||
            l.contains("applock") ||
            l.contains("keyguard") ||
            l.contains("permissioncontroller") ||
            l.contains("packageinstaller") ||
            l.contains("intentresolver") ||
            l.contains("credentialmanager") ||
            l.contains("autofill") ||
            l.contains("documentsui") ||
            l.contains("photopicker") ||
            l.contains("mediaprovider") ||
            l.contains("inputmethod") ||
            l.contains("keyboard") ||
            l.contains("latinime") ||
            l.contains("gboard") ||
            l.contains("securitycenter") ||
            c.contains("confirmdevicecredential") ||
            c.contains("biometricprompt")
    }

    /**
     * Pure JVM-testable evaluator that determines if InstaPay is genuinely the active foreground
     * app from chronological UsageEvents snapshots. Handles dropped ACTIVITY_STOPPED events
     * (e.g. Recents swipe-kill), stale SplashActivity counts, biometric overlays, and direct
     * switches to MainActivity or Accessibility Settings cleanly.
     */
    fun isInstaPayForegroundFromEvents(
        events: List<UsageEventSnapshot>,
        ownPackageName: String,
        nowMs: Long,
        treatPausedAsStopped: Boolean = false
    ): Boolean {
        val activeInstaCounts = HashMap<String, Int>()
        val activeOverlays = HashSet<String>()
        var lastInstaResumed = 0L
        var lastInstaPaused = 0L
        var lastInstaStopped = 0L
        var lastOverlayResumed = 0L
        var lastOverlayStopped = 0L
        var lastLauncherOrAppResumed = 0L

        for (event in events) {
            val pkg = event.packageName
            val cls = event.className
            val ts = event.timeStamp
            if (isInstaPayPackage(pkg)) {
                val actKey = cls ?: pkg
                when (event.eventType) {
                    USAGE_EVENT_RESUMED -> {
                        activeInstaCounts[actKey] = (activeInstaCounts[actKey] ?: 0) + 1
                        activeOverlays.clear()
                        if (ts >= lastInstaResumed) lastInstaResumed = ts
                    }
                    USAGE_EVENT_PAUSED -> {
                        if (ts >= lastInstaPaused) lastInstaPaused = ts
                        if (treatPausedAsStopped) {
                            val next = ((activeInstaCounts[actKey] ?: 1) - 1).coerceAtLeast(0)
                            if (next == 0) activeInstaCounts.remove(actKey) else activeInstaCounts[actKey] = next
                            if (ts >= lastInstaStopped) lastInstaStopped = ts
                        }
                    }
                    USAGE_EVENT_STOPPED -> {
                        val next = ((activeInstaCounts[actKey] ?: 1) - 1).coerceAtLeast(0)
                        if (next == 0) activeInstaCounts.remove(actKey) else activeInstaCounts[actKey] = next
                        if (ts >= lastInstaStopped) lastInstaStopped = ts
                    }
                }
            } else if (isOverlayOrTransientEvent(pkg, cls, ownPackageName)) {
                val ovKey = "$pkg/${cls ?: ""}"
                when (event.eventType) {
                    USAGE_EVENT_RESUMED -> {
                        activeOverlays.add(ovKey)
                        if (ts >= lastOverlayResumed) lastOverlayResumed = ts
                    }
                    USAGE_EVENT_PAUSED, USAGE_EVENT_STOPPED -> {
                        activeOverlays.remove(ovKey)
                        if (ts >= lastOverlayStopped) lastOverlayStopped = ts
                    }
                }
            } else if (event.eventType == USAGE_EVENT_RESUMED) {
                activeOverlays.clear()
                if (ts >= lastLauncherOrAppResumed) {
                    lastLauncherOrAppResumed = ts
                }
            }
        }

        if (lastInstaResumed <= 0L) return false
        // Any real full-screen app (Launcher, Settings, MainActivity, WhatsApp, etc.) resumed AFTER InstaPay
        if (lastLauncherOrAppResumed > lastInstaResumed) return false
        // All InstaPay activities stopped cleanly after its latest resume
        if (activeInstaCounts.isEmpty() && lastInstaStopped > lastInstaResumed) return false

        val overlayActive = activeOverlays.isNotEmpty() &&
            lastOverlayResumed > lastOverlayStopped &&
            lastOverlayResumed >= lastInstaResumed &&
            (nowMs - lastOverlayResumed) < 45_000L
        if (overlayActive) return true

        // InstaPay was paused >1.5s ago with no biometric/system overlay active (e.g. Recents swipe-kill)
        if (lastInstaPaused > lastInstaResumed && (nowMs - lastInstaPaused) >= 1500L) {
            return false
        }

        return true
    }

    /**
     * Checks if InstaPay is currently in the foreground by scanning recent UsageEvents across
     * [lookbackMs] (handles SplashActivity -> MainActivity transitions, biometric prompts, and
     * Recents swipe-kills cleanly).
     */
    fun isInstaPayRecentlyInForeground(context: Context, lookbackMs: Long = 5 * 60_000L): Boolean {
        if (!hasUsageStatsPermission(context)) return false
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager
                ?: return false
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - lookbackMs, now) ?: return false
            val event = android.app.usage.UsageEvents.Event()
            val snapshots = ArrayList<UsageEventSnapshot>(64)
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                val mappedType = when (event.eventType) {
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> USAGE_EVENT_RESUMED
                    android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED -> USAGE_EVENT_PAUSED
                    android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED -> USAGE_EVENT_STOPPED
                    else -> continue
                }
                snapshots.add(UsageEventSnapshot(pkg, event.className, mappedType, event.timeStamp))
            }
            isInstaPayForegroundFromEvents(
                events = snapshots,
                ownPackageName = context.packageName,
                nowMs = now,
                treatPausedAsStopped = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            )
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
                    list.removeAll { matchesExpected(it) }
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
                return true
            } catch (e: Exception) {
                Log.e(TAG, "Error updating secure settings", e)
                if (enabled && openSettingsFallback) {
                    openAccessibilitySettings(context)
                }
                return false
            }
        } else {
            if (enabled && openSettingsFallback) {
                openAccessibilitySettings(context)
            }
            return false
        }
    }

    /** Opens Android Accessibility Settings directly with safe fallback to general Settings. */
    fun openAccessibilitySettings(context: Context): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** Cancels any pending OFF->ON reset edge (e.g. if user disabled the service or InstaPay opened). */
    fun cancelPendingReset() {
        val cancelledComplete: (() -> Unit)?
        synchronized(resetLock) {
            pendingResetRunnable?.let { appHandler.removeCallbacks(it) }
            pendingResetRunnable = null
            cancelledComplete = pendingResetOnComplete
            pendingResetOnComplete = null
        }
        try {
            cancelledComplete?.invoke()
        } catch (_: Exception) {}
    }

    /**
     * Forces a clean Settings.Secure edge transition (OFF -> 750ms -> ON) on an application-scoped
     * Handler so Android 15/16 AccessibilityManagerService finishes unbinding cleanly before
     * re-binding (avoiding duplicate ConnectionRecords / Crashed services poisoning) and Activity
     * destruction NEVER orphans the service in the OFF state.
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
        setServiceEnabled(appCtx, false, openSettingsFallback = false)
        wakeMainProcess(appCtx)
        var r: Runnable? = null
        r = Runnable {
            val callback: (() -> Unit)?
            synchronized(resetLock) {
                if (pendingResetRunnable !== r) return@Runnable
                pendingResetRunnable = null
                callback = pendingResetOnComplete
                pendingResetOnComplete = null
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
                    callback?.invoke()
                } catch (_: Exception) {}
            }
        }
        synchronized(resetLock) {
            pendingResetRunnable = r
            pendingResetOnComplete = onComplete
        }
        appHandler.postDelayed(r, 750L)
    }
}
