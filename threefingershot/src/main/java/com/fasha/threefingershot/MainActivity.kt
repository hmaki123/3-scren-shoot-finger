package com.fasha.threefingershot

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.materialswitch.MaterialSwitch
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_RUNTIME_PERMS = 101
        private const val KEY_PROMPTED_USAGE = "key_prompted_usage"
        private const val KEY_ATTEMPTED_AUTO_SHIZUKU = "key_attempted_auto_shizuku"
        private const val KEY_SHIZUKU_FAILED = "key_shizuku_failed"
    }

    private lateinit var layoutStatusBadge: View
    private lateinit var viewStatusDot: View
    private lateinit var tvStatusBadge: TextView
    private lateinit var cardUpdateBanner: View
    private lateinit var tvUpdateTitle: TextView
    private lateinit var tvUpdateSubtitle: TextView
    private lateinit var btnUpdateNow: TextView
    private lateinit var cardCrashBanner: View
    private lateinit var tvCrashSummary: TextView
    private lateinit var btnCopyCrash: TextView
    private lateinit var btnDismissCrash: TextView
    private lateinit var btnPrimaryAction: AppCompatButton

    private lateinit var rowSetupAccessibility: View
    private lateinit var badgeAccessibility: TextView
    private lateinit var rowSetupUsage: View
    private lateinit var badgeUsage: TextView
    private lateinit var rowSetupAdb: View
    private lateinit var badgeAdb: TextView
    private lateinit var rowSetupBattery: View
    private lateinit var badgeBattery: TextView
    private lateinit var rowSetupRuntime: View
    private lateinit var badgeRuntime: TextView
    private lateinit var rowSetupAutoStart: View
    private lateinit var rowSetupUpdate: View
    private lateinit var tvSetupUpdateDesc: TextView
    private lateinit var badgeUpdate: TextView

    private lateinit var rowCtrlLens: View
    private lateinit var switchCtrlLens: MaterialSwitch
    private lateinit var tvLensStudioSubtitle: TextView
    private lateinit var tvShortcutSwipeDesc: TextView
    private lateinit var btnLaunchSmartLens: AppCompatButton
    private lateinit var rowCtrlTheme: View
    private lateinit var badgeCtrlTheme: TextView
    private lateinit var rowCtrlVolume: View
    private lateinit var switchCtrlVolume: MaterialSwitch
    private lateinit var rowCtrlSecretCam: View
    private lateinit var switchCtrlSecretCam: MaterialSwitch
    private lateinit var rowCtrlSecretVib: View
    private lateinit var badgeCtrlSecretVib: TextView
    private lateinit var rowCtrlShutterSound: View
    private lateinit var switchCtrlShutterSound: MaterialSwitch
    private lateinit var rowCtrlPreviewTime: View
    private lateinit var badgeCtrlPreviewTime: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var promptedUsageThisSession = false
    private var attemptedAutoShizukuThisSession = false
    private var shizukuFailedThisSession = false
    private var awaitingShizukuPermissionDialog = false
    private var pendingShizukuEnableFallback = false
    private var isBindingControls = false
    private var usageDialog: AlertDialog? = null
    private var adbDialog: AlertDialog? = null
    private var pendingUpdateInfo: AppUpdateHelper.UpdateInfo? = null
    private var activeCrashReport: CrashDiagnosticsHelper.CrashReport? = null

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        uiHandler.post {
            if (!isFinishing && !isDestroyed) {
                updateStatus()
                maybeAutoSetupViaShizuku()
            }
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        uiHandler.post {
            if (!isFinishing && !isDestroyed) {
                shizukuFailedThisSession = true
                awaitingShizukuPermissionDialog = false
                updateStatus()
            }
        }
    }

    private val shizukuPermissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != ShizukuSetupHelper.REQ_CODE_SHIZUKU) return@OnRequestPermissionResultListener
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            awaitingShizukuPermissionDialog = false
            val fallbackToSettings = pendingShizukuEnableFallback
            pendingShizukuEnableFallback = false
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                shizukuFailedThisSession = false
                runShizukuAutoSetup(
                    showProgressToast = true,
                    fallbackToAccessibilitySettings = fallbackToSettings
                )
            } else {
                shizukuFailedThisSession = true
                Toast.makeText(this, getString(R.string.toast_shizuku_denied), Toast.LENGTH_SHORT).show()
                updateStatus()
                if (fallbackToSettings) {
                    openAccessibilitySettingsFallback()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThreeFingerPreferences.reloadFromDisk(this)
        ThreeFingerPreferences.applyThemeMode()
        super.onCreate(savedInstanceState)

        promptedUsageThisSession = savedInstanceState?.getBoolean(KEY_PROMPTED_USAGE, false) == true
        attemptedAutoShizukuThisSession = savedInstanceState?.getBoolean(KEY_ATTEMPTED_AUTO_SHIZUKU, false) == true
        shizukuFailedThisSession = savedInstanceState?.getBoolean(KEY_SHIZUKU_FAILED, false) == true
        AppUpdateHelper.cleanupStaleApks(this)

        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermissionResultListener)
        } catch (_: Throwable) {}

        // Edge-to-edge DayNight system bars (adapts icons cleanly for Light Mode & Dark Mode)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val isNightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = !isNightMode
        insetsController.isAppearanceLightNavigationBars = !isNightMode

        setContentView(R.layout.activity_main)

        val mainContent = findViewById<View>(R.id.mainContent)
        val density = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(mainContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(
                (20 * density).toInt() + bars.left,
                (24 * density).toInt() + bars.top,
                (20 * density).toInt() + bars.right,
                (28 * density).toInt() + bars.bottom
            )
            insets
        }

        layoutStatusBadge = findViewById(R.id.layoutStatusBadge)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        cardUpdateBanner = findViewById(R.id.cardUpdateBanner)
        tvUpdateTitle = findViewById(R.id.tvUpdateTitle)
        tvUpdateSubtitle = findViewById(R.id.tvUpdateSubtitle)
        btnUpdateNow = findViewById(R.id.btnUpdateNow)
        cardCrashBanner = findViewById(R.id.cardCrashBanner)
        tvCrashSummary = findViewById(R.id.tvCrashSummary)
        btnCopyCrash = findViewById(R.id.btnCopyCrash)
        btnDismissCrash = findViewById(R.id.btnDismissCrash)
        btnPrimaryAction = findViewById(R.id.btnPrimaryAction)

        rowSetupAccessibility = findViewById(R.id.rowSetupAccessibility)
        badgeAccessibility = findViewById(R.id.badgeAccessibility)
        rowSetupUsage = findViewById(R.id.rowSetupUsage)
        badgeUsage = findViewById(R.id.badgeUsage)
        rowSetupAdb = findViewById(R.id.rowSetupAdb)
        badgeAdb = findViewById(R.id.badgeAdb)
        rowSetupBattery = findViewById(R.id.rowSetupBattery)
        badgeBattery = findViewById(R.id.badgeBattery)
        rowSetupRuntime = findViewById(R.id.rowSetupRuntime)
        badgeRuntime = findViewById(R.id.badgeRuntime)
        rowSetupAutoStart = findViewById(R.id.rowSetupAutoStart)
        rowSetupUpdate = findViewById(R.id.rowSetupUpdate)
        tvSetupUpdateDesc = findViewById(R.id.tvSetupUpdateDesc)
        badgeUpdate = findViewById(R.id.badgeUpdate)

        rowCtrlLens = findViewById(R.id.rowCtrlLens)
        switchCtrlLens = findViewById(R.id.switchCtrlLens)
        tvLensStudioSubtitle = findViewById(R.id.tvLensStudioSubtitle)
        tvShortcutSwipeDesc = findViewById(R.id.tvShortcutSwipeDesc)
        btnLaunchSmartLens = findViewById(R.id.btnLaunchSmartLens)
        rowCtrlTheme = findViewById(R.id.rowCtrlTheme)
        badgeCtrlTheme = findViewById(R.id.badgeCtrlTheme)
        rowCtrlVolume = findViewById(R.id.rowCtrlVolume)
        switchCtrlVolume = findViewById(R.id.switchCtrlVolume)
        rowCtrlSecretCam = findViewById(R.id.rowCtrlSecretCam)
        switchCtrlSecretCam = findViewById(R.id.switchCtrlSecretCam)
        rowCtrlSecretVib = findViewById(R.id.rowCtrlSecretVib)
        badgeCtrlSecretVib = findViewById(R.id.badgeCtrlSecretVib)
        rowCtrlShutterSound = findViewById(R.id.rowCtrlShutterSound)
        switchCtrlShutterSound = findViewById(R.id.switchCtrlShutterSound)
        rowCtrlPreviewTime = findViewById(R.id.rowCtrlPreviewTime)
        badgeCtrlPreviewTime = findViewById(R.id.badgeCtrlPreviewTime)

        // Adapt shortcut guidance cleanly across ALL Android manufacturers
        if (!DeviceCompatHelper.isTranssionDevice()) {
            tvShortcutSwipeDesc.setText(R.string.shortcut_swipe_desc_universal)
            tvLensStudioSubtitle.setText(R.string.lens_studio_subtitle_universal)
        }

        tvSetupUpdateDesc.text = getString(
            R.string.setup_update_desc_current,
            AppUpdateHelper.getLocalCommitSha(this)
        )

        cardUpdateBanner.setOnClickListener { startInAppUpdate() }
        btnUpdateNow.setOnClickListener { startInAppUpdate() }
        btnCopyCrash.setOnClickListener { copyActiveCrashReport() }
        btnDismissCrash.setOnClickListener { dismissActiveCrashReport() }
        btnPrimaryAction.setOnClickListener { handlePrimaryActionClick() }
        rowSetupAccessibility.setOnClickListener { enableAccessibilityService(allowShizukuShortcut = false) }
        rowSetupUsage.setOnClickListener { openUsageAccessSettings() }
        rowSetupAdb.setOnClickListener { handleAdbOrShizukuClick() }
        rowSetupBattery.setOnClickListener { requestBatteryExemption() }
        rowSetupRuntime.setOnClickListener { requestRuntimePermissions() }
        rowSetupAutoStart.setOnClickListener { openAutoStartSettings() }
        rowSetupUpdate.setOnClickListener { handleManualUpdateRowClick() }

        rowCtrlLens.setOnClickListener { switchCtrlLens.toggle() }
        switchCtrlLens.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingControls) return@setOnCheckedChangeListener
            ThreeFingerPreferences.setSmartLensSwipeUpEnabled(this, isChecked)
        }

        btnLaunchSmartLens.setOnClickListener {
            val svc = ThreeFingerAccessibilityService.instance
            if (svc == null || !AccessibilityHelper.isServiceBound(this)) {
                enableAccessibilityService()
            } else {
                if (!ThreeFingerPreferences.smartLensSwipeUpEnabled) {
                    ThreeFingerPreferences.setSmartLensSwipeUpEnabled(this, true)
                    updateControlsUi()
                }
                moveTaskToBack(true)
                uiHandler.postDelayed({
                    ThreeFingerAccessibilityService.instance?.triggerSmartScreenLens("Studio Launch")
                }, 420L)
            }
        }

        rowCtrlTheme.setOnClickListener {
            ThreeFingerPreferences.cycleThemeMode(this)
            updateControlsUi()
        }

        rowCtrlVolume.setOnClickListener { switchCtrlVolume.toggle() }
        switchCtrlVolume.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingControls) return@setOnCheckedChangeListener
            ThreeFingerPreferences.setVolumeShortcutEnabled(this, isChecked)
        }

        rowCtrlSecretCam.setOnClickListener { switchCtrlSecretCam.toggle() }
        switchCtrlSecretCam.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingControls) return@setOnCheckedChangeListener
            ThreeFingerPreferences.setSecretCameraEnabled(this, isChecked)
        }

        rowCtrlSecretVib.setOnClickListener {
            ThreeFingerPreferences.setSecretVibrationQuiet(this, !ThreeFingerPreferences.secretVibrationQuiet)
            SecretVibrator.vibrate(this, started = true)
            updateControlsUi()
        }

        rowCtrlShutterSound.setOnClickListener { switchCtrlShutterSound.toggle() }
        switchCtrlShutterSound.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingControls) return@setOnCheckedChangeListener
            ThreeFingerPreferences.setShutterSoundEnabled(this, isChecked)
        }

        rowCtrlPreviewTime.setOnClickListener {
            ThreeFingerPreferences.cyclePreviewDurationMs(this)
            updateControlsUi()
        }

        updateStatus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PROMPTED_USAGE, promptedUsageThisSession)
        outState.putBoolean(KEY_ATTEMPTED_AUTO_SHIZUKU, attemptedAutoShizukuThisSession)
        outState.putBoolean(KEY_SHIZUKU_FAILED, shizukuFailedThisSession)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionResultListener)
        } catch (_: Throwable) {}
        usageDialog?.dismiss()
        usageDialog = null
        adbDialog?.dismiss()
        adbDialog = null
        uiHandler.removeCallbacksAndMessages(null)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RUNTIME_PERMS) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                ThreeFingerAccessibilityService.instance?.ensureCallStateCallbackRegistered()
            }
            updateStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        // If Shizuku Manager crashed/closed during requestPermission() without delivering a callback,
        // detect the orphaned request cleanly after returning to MainActivity and stop looping into Shizuku.
        if (awaitingShizukuPermissionDialog) {
            uiHandler.postDelayed({
                if (isFinishing || isDestroyed || !awaitingShizukuPermissionDialog) return@postDelayed
                awaitingShizukuPermissionDialog = false
                val fallbackToSettings = pendingShizukuEnableFallback
                pendingShizukuEnableFallback = false
                if (!ShizukuSetupHelper.hasShizukuPermission()) {
                    shizukuFailedThisSession = true
                    updateStatus()
                    if (fallbackToSettings && !AccessibilityHelper.isServiceBound(this)) {
                        openAccessibilitySettingsFallback()
                    }
                }
            }, 500L)
        }
        // Cancel any active InstaPay watchdog cleanly using cross-process marker
        try {
            AccessibilityHelper.setWatchdogActive(this, false)
            InstaPayWatchdogService.cancelHeartbeatAlarm(this)
            stopService(Intent(this, InstaPayWatchdogService::class.java))
            (getSystemService(NOTIFICATION_SERVICE) as? android.app.NotificationManager)
                ?.cancel(InstaPayWatchdogService.NOTIF_RESUME_PROMPT_ID)
        } catch (_: Exception) {}

        if (AccessibilityHelper.isServiceBound(this)) {
            AccessibilityHelper.setUserManuallyDisabled(this, false)
            ThreeFingerAccessibilityService.instance?.ensureLiveAfterAppForeground()
        } else if (!AccessibilityHelper.isUserManuallyDisabled(this) &&
            AccessibilityHelper.hasSecureSettingsPermission(this)
        ) {
            if (AccessibilityHelper.isServiceInSecureSettings(this)) {
                AccessibilityHelper.forceResetAndEnable(this, ignoreInstaPayCheck = true) {
                    uiHandler.post { if (!isFinishing && !isDestroyed) updateStatus() }
                }
            } else {
                AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = false)
            }
            uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) updateStatus() }, 500L)
            uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) updateStatus() }, 1200L)
        }
        updateStatus()
        refreshCrashDiagnosticsBanner()
        AppUpdateHelper.resumePendingInstallIfReady(this)
        refreshAvailableUpdate(force = false, showUpToDateToast = false)
        if (!maybeAutoSetupViaShizuku()) {
            maybePromptUsageAccess()
        }
    }

    private fun refreshCrashDiagnosticsBanner() {
        val appCtx = applicationContext
        Thread {
            val report = CrashDiagnosticsHelper.getUnacknowledgedReport(appCtx)
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                activeCrashReport = report
                if (report != null) {
                    tvCrashSummary.text = report.summary
                    cardCrashBanner.visibility = View.VISIBLE
                } else {
                    cardCrashBanner.visibility = View.GONE
                }
            }
        }.apply {
            name = "CrashDiagCheck"
            isDaemon = true
            start()
        }
    }

    private fun copyActiveCrashReport() {
        val report = activeCrashReport ?: return
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("3-Finger Shot Crash Report", report.details))
            HapticFeedbackHelper.playLightCopyHaptic(this)
            Toast.makeText(this, getString(R.string.toast_crash_copied), Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {}
    }

    private fun dismissActiveCrashReport() {
        val report = activeCrashReport
        activeCrashReport = null
        cardCrashBanner.visibility = View.GONE
        if (report != null) {
            CrashDiagnosticsHelper.dismissReport(this, report.timestampMs)
        }
    }

    private fun handlePrimaryActionClick() {
        val active = AccessibilityHelper.isServiceBound(this)
        if (active) {
            if (AccessibilityHelper.hasSecureSettingsPermission(this)) {
                // Allow instant 1-tap manual pause (e.g. before banking)
                AccessibilityHelper.setUserManuallyDisabled(this, true)
                AccessibilityHelper.cancelPendingReset()
                AccessibilityHelper.setServiceEnabled(this, false, openSettingsFallback = false)
                try { ThreeFingerAccessibilityService.instance?.disableSelf() } catch (_: Exception) {}
                Toast.makeText(this, getString(R.string.toast_service_paused), Toast.LENGTH_SHORT).show()
                uiHandler.postDelayed({ updateStatus() }, 350L)
            } else {
                AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = true)
            }
        } else {
            enableAccessibilityService()
        }
    }

    private fun enableAccessibilityService(allowShizukuShortcut: Boolean = true) {
        AccessibilityHelper.setUserManuallyDisabled(this, false)
        // Only use the instant Shizuku shortcut when Shizuku is ALREADY authorized and healthy in
        // this session; never hijack Enable into Shizuku's permission UI (which may error/stop on
        // some devices) and always fall back directly to Android Accessibility Settings.
        if (allowShizukuShortcut &&
            !AccessibilityHelper.hasSecureSettingsPermission(this) &&
            !shizukuFailedThisSession &&
            ShizukuSetupHelper.isShizukuRunning() &&
            ShizukuSetupHelper.hasShizukuPermission()
        ) {
            runShizukuAutoSetup(
                showProgressToast = true,
                fallbackToAccessibilitySettings = true
            )
            return
        }
        openAccessibilitySettingsFallback()
    }

    private fun openAccessibilitySettingsFallback() {
        if (AccessibilityHelper.hasSecureSettingsPermission(this) &&
            AccessibilityHelper.isServiceInSecureSettings(this) &&
            !AccessibilityHelper.isServiceBound(this)
        ) {
            AccessibilityHelper.forceResetAndEnable(this, ignoreInstaPayCheck = true) {
                uiHandler.post { if (!isFinishing && !isDestroyed) updateStatus() }
            }
            Toast.makeText(this, getString(R.string.toast_service_refreshed), Toast.LENGTH_SHORT).show()
        } else if (AccessibilityHelper.hasSecureSettingsPermission(this)) {
            val handled = AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = true)
            if (handled) {
                Toast.makeText(this, getString(R.string.toast_service_enabled), Toast.LENGTH_SHORT).show()
            }
        } else {
            AccessibilityHelper.openAccessibilitySettings(this)
        }
        uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) updateStatus() }, 450L)
        updateStatus()
    }

    private fun maybePromptUsageAccess() {
        if (promptedUsageThisSession || AccessibilityHelper.hasUsageStatsPermission(this)) return
        if (!AccessibilityHelper.isServiceBound(this)) return
        promptedUsageThisSession = true
        uiHandler.postDelayed({
            if (isFinishing || isDestroyed || AccessibilityHelper.hasUsageStatsPermission(this)) return@postDelayed
            try {
                usageDialog?.dismiss()
                usageDialog = AlertDialog.Builder(this)
                    .setTitle(R.string.dialog_usage_title)
                    .setMessage(R.string.dialog_usage_message)
                    .setPositiveButton(R.string.action_enable_now) { _, _ ->
                        openUsageAccessSettings()
                    }
                    .setNegativeButton(R.string.action_later, null)
                    .show()
            } catch (_: Exception) {}
        }, 400L)
    }

    private fun requiredRuntimePermissions(): List<String> {
        val list = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    private fun hasAllRuntimePermissions(): Boolean {
        return requiredRuntimePermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestRuntimePermissions() {
        val needed = requiredRuntimePermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_RUNTIME_PERMS)
        } else {
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (_: Exception) {}
        }
    }

    private fun isBatteryUnrestricted(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun applyBadgeState(badge: TextView, ready: Boolean) {
        if (ready) {
            badge.setText(R.string.badge_ready)
            badge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
            badge.setBackgroundResource(R.drawable.bg_badge_ready)
        } else {
            badge.setText(R.string.badge_setup)
            badge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            badge.setBackgroundResource(R.drawable.bg_badge_setup)
        }
    }

    private fun updateStatus() {
        val active = AccessibilityHelper.isServiceBound(this)
        if (active) {
            layoutStatusBadge.setBackgroundResource(R.drawable.bg_status_badge_active)
            viewStatusDot.setBackgroundResource(R.drawable.bg_status_dot)
            tvStatusBadge.setText(R.string.status_active)
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))

            if (AccessibilityHelper.hasSecureSettingsPermission(this)) {
                btnPrimaryAction.setText(R.string.btn_pause_service)
                btnPrimaryAction.setBackgroundResource(R.drawable.bg_secondary_button)
                btnPrimaryAction.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            } else {
                btnPrimaryAction.setText(R.string.btn_enabled_refresh)
                btnPrimaryAction.setBackgroundResource(R.drawable.bg_secondary_button)
                btnPrimaryAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        } else {
            layoutStatusBadge.setBackgroundResource(R.drawable.bg_status_badge_inactive)
            viewStatusDot.setBackgroundResource(R.drawable.bg_status_dot_red)
            tvStatusBadge.setText(R.string.status_paused)
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_crimson))

            btnPrimaryAction.setText(R.string.btn_enable_service)
            btnPrimaryAction.setBackgroundResource(R.drawable.bg_enable_button)
            btnPrimaryAction.setTextColor(ContextCompat.getColor(this, R.color.text_on_accent))
        }

        applyBadgeState(badgeAccessibility, active)
        applyBadgeState(badgeUsage, AccessibilityHelper.hasUsageStatsPermission(this))
        val hasAdbSecure = AccessibilityHelper.hasSecureSettingsPermission(this)
        if (hasAdbSecure) {
            applyBadgeState(badgeAdb, true)
        } else {
            val shizukuHealthy = !shizukuFailedThisSession && ShizukuSetupHelper.isShizukuRunning()
            badgeAdb.setText(if (shizukuHealthy) R.string.badge_shizuku else R.string.badge_optional)
            badgeAdb.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            badgeAdb.setBackgroundResource(R.drawable.bg_badge_setup)
        }
        applyBadgeState(badgeBattery, isBatteryUnrestricted())
        applyBadgeState(badgeRuntime, hasAllRuntimePermissions())
        updateControlsUi()

        // Always visible across Android brands: opens OEM autostart/background settings or App Details fallback
        rowSetupAutoStart.visibility = View.VISIBLE
    }

    private fun updateControlsUi() {
        ThreeFingerPreferences.ensureLoaded(this)
        isBindingControls = true
        try {
            switchCtrlLens.isChecked = ThreeFingerPreferences.smartLensSwipeUpEnabled
            switchCtrlVolume.isChecked = ThreeFingerPreferences.volumeShortcutEnabled
            switchCtrlSecretCam.isChecked = ThreeFingerPreferences.secretCameraEnabled
            switchCtrlShutterSound.isChecked = ThreeFingerPreferences.shutterSoundEnabled
        } finally {
            isBindingControls = false
        }

        val themeLabelRes = when (ThreeFingerPreferences.themeMode) {
            ThreeFingerPreferences.THEME_LIGHT -> R.string.badge_theme_light
            ThreeFingerPreferences.THEME_DARK -> R.string.badge_theme_dark
            else -> R.string.badge_theme_system
        }
        badgeCtrlTheme.setText(themeLabelRes)
        badgeCtrlTheme.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        badgeCtrlTheme.setBackgroundResource(R.drawable.bg_badge_setup)

        val quietVib = ThreeFingerPreferences.secretVibrationQuiet
        badgeCtrlSecretVib.setText(if (quietVib) R.string.badge_vib_quiet else R.string.badge_vib_strong)
        badgeCtrlSecretVib.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        badgeCtrlSecretVib.setBackgroundResource(R.drawable.bg_badge_setup)

        val durRes = when (ThreeFingerPreferences.previewDurationMs) {
            2000L -> R.string.badge_seconds_2
            6000L -> R.string.badge_seconds_6
            else -> R.string.badge_seconds_4
        }
        badgeCtrlPreviewTime.setText(durRes)
        badgeCtrlPreviewTime.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        badgeCtrlPreviewTime.setBackgroundResource(R.drawable.bg_badge_setup)
    }

    private fun needsDeveloperSetup(): Boolean {
        return !AccessibilityHelper.hasSecureSettingsPermission(this) ||
            !AccessibilityHelper.hasUsageStatsPermission(this) ||
            !isBatteryUnrestricted() ||
            !hasAllRuntimePermissions()
    }

    private fun maybeAutoSetupViaShizuku(): Boolean {
        if (attemptedAutoShizukuThisSession || shizukuFailedThisSession) return false
        if (!ShizukuSetupHelper.isShizukuRunning() || !needsDeveloperSetup()) return false
        // Never auto-launch Shizuku's permission Activity on app open: if Shizuku Manager is
        // broken or crashing on the device, prompting automatically blocks the user on launch.
        if (!ShizukuSetupHelper.hasShizukuPermission()) return false
        attemptedAutoShizukuThisSession = true
        runShizukuAutoSetup(showProgressToast = false, fallbackToAccessibilitySettings = false)
        return true
    }

    private fun triggerShizukuActivation(fallbackToAccessibilitySettings: Boolean = false) {
        if (ShizukuSetupHelper.hasShizukuPermission()) {
            runShizukuAutoSetup(
                showProgressToast = true,
                fallbackToAccessibilitySettings = fallbackToAccessibilitySettings
            )
        } else {
            pendingShizukuEnableFallback = fallbackToAccessibilitySettings
            awaitingShizukuPermissionDialog = true
            val requested = ShizukuSetupHelper.requestShizukuPermission()
            if (!requested) {
                awaitingShizukuPermissionDialog = false
                pendingShizukuEnableFallback = false
                shizukuFailedThisSession = true
                updateStatus()
                Toast.makeText(this, getString(R.string.toast_shizuku_failed), Toast.LENGTH_SHORT).show()
                if (fallbackToAccessibilitySettings) {
                    openAccessibilitySettingsFallback()
                } else {
                    showAdbSecureGuideDialog()
                }
            }
        }
    }

    private fun runShizukuAutoSetup(
        showProgressToast: Boolean,
        fallbackToAccessibilitySettings: Boolean = false
    ) {
        if (showProgressToast) {
            Toast.makeText(this, getString(R.string.toast_shizuku_activating), Toast.LENGTH_SHORT).show()
        }
        ShizukuSetupHelper.activateAllViaShizuku(this) { success ->
            if (isFinishing || isDestroyed) return@activateAllViaShizuku
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                ThreeFingerAccessibilityService.instance?.ensureCallStateCallbackRegistered()
            }
            updateStatus()
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed) updateStatus()
            }, 350L)
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed) updateStatus()
            }, 950L)
            if (success) {
                shizukuFailedThisSession = false
                Toast.makeText(this, getString(R.string.toast_shizuku_success), Toast.LENGTH_SHORT).show()
                if (fallbackToAccessibilitySettings) {
                    uiHandler.postDelayed({
                        if (!isFinishing && !isDestroyed && !AccessibilityHelper.isServiceBound(this)) {
                            shizukuFailedThisSession = true
                            openAccessibilitySettingsFallback()
                        }
                    }, 1250L)
                }
            } else {
                shizukuFailedThisSession = true
                if (showProgressToast) {
                    Toast.makeText(this, getString(R.string.toast_shizuku_failed), Toast.LENGTH_SHORT).show()
                }
                if (fallbackToAccessibilitySettings && !AccessibilityHelper.isServiceBound(this)) {
                    openAccessibilitySettingsFallback()
                }
            }
        }
    }

    private fun refreshAvailableUpdate(force: Boolean, showUpToDateToast: Boolean) {
        if (AppUpdateHelper.isDownloading) return
        if (force) {
            tvSetupUpdateDesc.setText(R.string.setup_update_desc_checking)
        }
        AppUpdateHelper.checkForUpdateDetailed(this, force = force) { outcome ->
            if (isFinishing || isDestroyed || AppUpdateHelper.isDownloading) return@checkForUpdateDetailed
            val localSha = AppUpdateHelper.getLocalCommitSha(this)
            when (outcome) {
                is AppUpdateHelper.CheckOutcome.UpdateAvailable -> {
                    val info = outcome.info
                    pendingUpdateInfo = info
                    cardUpdateBanner.visibility = View.VISIBLE
                    tvUpdateTitle.setText(R.string.update_banner_title)
                    tvUpdateSubtitle.text = getString(R.string.update_banner_subtitle_sha, info.remoteSha)
                    btnUpdateNow.setText(R.string.action_update_now)
                    tvSetupUpdateDesc.text = getString(R.string.setup_update_desc_available, info.remoteSha)
                    badgeUpdate.setText(R.string.badge_update_available)
                    badgeUpdate.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                    badgeUpdate.setBackgroundResource(R.drawable.bg_badge_setup)
                }
                AppUpdateHelper.CheckOutcome.UpToDate -> {
                    pendingUpdateInfo = null
                    cardUpdateBanner.visibility = View.GONE
                    tvSetupUpdateDesc.text = getString(R.string.setup_update_desc_current, localSha)
                    badgeUpdate.setText(R.string.badge_up_to_date)
                    badgeUpdate.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                    badgeUpdate.setBackgroundResource(R.drawable.bg_badge_ready)
                    if (showUpToDateToast) {
                        Toast.makeText(
                            this,
                            getString(R.string.toast_update_latest, localSha),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                AppUpdateHelper.CheckOutcome.Failed -> {
                    pendingUpdateInfo = null
                    cardUpdateBanner.visibility = View.GONE
                    tvSetupUpdateDesc.text = getString(R.string.setup_update_desc_current, localSha)
                    if (showUpToDateToast) {
                        Toast.makeText(
                            this,
                            getString(R.string.toast_update_failed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun handleManualUpdateRowClick() {
        if (AppUpdateHelper.isDownloading) return
        if (pendingUpdateInfo != null) {
            startInAppUpdate()
        } else {
            refreshAvailableUpdate(force = true, showUpToDateToast = true)
        }
    }

    private fun startInAppUpdate() {
        val info = pendingUpdateInfo ?: return
        if (AppUpdateHelper.isDownloading) return

        cardUpdateBanner.visibility = View.VISIBLE
        val initialProgress = getString(R.string.update_progress_fmt, 0)
        tvUpdateSubtitle.text = initialProgress
        tvSetupUpdateDesc.text = initialProgress
        btnUpdateNow.text = "0%"

        AppUpdateHelper.downloadAndInstall(
            context = this,
            updateInfo = info,
            onProgress = { pct ->
                if (isFinishing || isDestroyed) return@downloadAndInstall
                val progressText = getString(R.string.update_progress_fmt, pct)
                tvUpdateSubtitle.text = progressText
                tvSetupUpdateDesc.text = progressText
                btnUpdateNow.text = "$pct%"
            },
            onInstalling = { silentViaShizuku ->
                if (isFinishing || isDestroyed) return@downloadAndInstall
                val installMsg = getString(
                    if (silentViaShizuku) R.string.update_installing_silent else R.string.update_installing_prompt
                )
                tvUpdateSubtitle.text = installMsg
                tvSetupUpdateDesc.text = installMsg
                btnUpdateNow.text = "…"
            },
            onError = {
                if (isFinishing || isDestroyed) return@downloadAndInstall
                tvUpdateSubtitle.text = getString(R.string.update_banner_subtitle_sha, info.remoteSha)
                btnUpdateNow.setText(R.string.action_update_now)
                tvSetupUpdateDesc.text = getString(R.string.setup_update_desc_available, info.remoteSha)
                Toast.makeText(this, getString(R.string.toast_update_failed), Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun handleAdbOrShizukuClick() {
        if (!shizukuFailedThisSession && ShizukuSetupHelper.isShizukuRunning()) {
            if (!ShizukuSetupHelper.hasShizukuPermission() &&
                ShizukuSetupHelper.isShizukuPermissionPermanentlyDenied()
            ) {
                Toast.makeText(this, getString(R.string.toast_shizuku_denied), Toast.LENGTH_SHORT).show()
                if (!ShizukuSetupHelper.openShizukuApp(this)) {
                    showAdbSecureGuideDialog()
                }
                return
            }
            triggerShizukuActivation(fallbackToAccessibilitySettings = false)
        } else {
            showAdbSecureGuideDialog()
        }
    }

    private fun showAdbSecureGuideDialog() {
        val adbCmd = "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
        adbDialog?.dismiss()
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_adb_title)
            .setMessage(R.string.dialog_adb_message)
            .setPositiveButton(R.string.action_copy_cmd) { _, _ ->
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("ADB Command", adbCmd))
                    HapticFeedbackHelper.playLightCopyHaptic(this)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(this, getString(R.string.toast_adb_copied), Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {}
            }
            .setNegativeButton(R.string.editor_done, null)
        if (ShizukuSetupHelper.isShizukuInstalled(this)) {
            builder.setNeutralButton(R.string.action_open_shizuku) { _, _ ->
                ShizukuSetupHelper.openShizukuApp(this)
            }
        }
        adbDialog = builder.show()
    }

    private fun openAutoStartSettings() {
        DeviceCompatHelper.openAutostartSettings(this)
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Exception) {}
        }
    }

    @Suppress("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {}
            }
        } else {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {}
        }
    }
}
