package com.fasha.threefingershot

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_RUNTIME_PERMS = 101
        private const val KEY_PROMPTED_USAGE = "key_prompted_usage"
        private const val KEY_PROMPTED_SHIZUKU = "key_prompted_shizuku"
    }

    private lateinit var layoutStatusBadge: View
    private lateinit var viewStatusDot: View
    private lateinit var tvStatusBadge: TextView
    private lateinit var cardUpdateBanner: View
    private lateinit var tvUpdateTitle: TextView
    private lateinit var tvUpdateSubtitle: TextView
    private lateinit var btnUpdateNow: TextView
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
    private lateinit var dividerAutoStart: View
    private lateinit var rowSetupUpdate: View
    private lateinit var tvSetupUpdateDesc: TextView
    private lateinit var badgeUpdate: TextView

    private lateinit var rowCtrlLens: View
    private lateinit var badgeCtrlLens: TextView
    private lateinit var btnLaunchSmartLens: AppCompatButton
    private lateinit var rowCtrlVolume: View
    private lateinit var badgeCtrlVolume: TextView
    private lateinit var rowCtrlSecretCam: View
    private lateinit var badgeCtrlSecretCam: TextView
    private lateinit var rowCtrlSecretVib: View
    private lateinit var badgeCtrlSecretVib: TextView
    private lateinit var rowCtrlShutterSound: View
    private lateinit var badgeCtrlShutterSound: TextView
    private lateinit var rowCtrlPreviewTime: View
    private lateinit var badgeCtrlPreviewTime: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var promptedUsageThisSession = false
    private var promptedShizukuThisSession = false
    private var usageDialog: AlertDialog? = null
    private var adbDialog: AlertDialog? = null
    private var pendingUpdateInfo: AppUpdateHelper.UpdateInfo? = null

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
                updateStatus()
            }
        }
    }

    private val shizukuPermissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != ShizukuSetupHelper.REQ_CODE_SHIZUKU) return@OnRequestPermissionResultListener
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                runShizukuAutoSetup(showProgressToast = true)
            } else {
                Toast.makeText(this, getString(R.string.toast_shizuku_denied), Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        promptedUsageThisSession = savedInstanceState?.getBoolean(KEY_PROMPTED_USAGE, false) == true
        promptedShizukuThisSession = savedInstanceState?.getBoolean(KEY_PROMPTED_SHIZUKU, false) == true

        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermissionResultListener)
        } catch (_: Throwable) {}

        // Hide all app tasks from Recents (including any reused task across APK updates) so
        // OEM Recents swipe / "Clear All" (e.g. XOS / HiOS) never force-stops the background service.
        try {
            (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)?.appTasks?.forEach { task ->
                try { task.setExcludeFromRecents(true) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                try {
                    finishAndRemoveTask()
                } catch (_: Exception) {
                    finish()
                }
            }
        })

        // Edge-to-edge Obsidian Glass system bars
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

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
        dividerAutoStart = findViewById(R.id.dividerAutoStart)
        rowSetupUpdate = findViewById(R.id.rowSetupUpdate)
        tvSetupUpdateDesc = findViewById(R.id.tvSetupUpdateDesc)
        badgeUpdate = findViewById(R.id.badgeUpdate)

        rowCtrlLens = findViewById(R.id.rowCtrlLens)
        badgeCtrlLens = findViewById(R.id.badgeCtrlLens)
        btnLaunchSmartLens = findViewById(R.id.btnLaunchSmartLens)
        rowCtrlVolume = findViewById(R.id.rowCtrlVolume)
        badgeCtrlVolume = findViewById(R.id.badgeCtrlVolume)
        rowCtrlSecretCam = findViewById(R.id.rowCtrlSecretCam)
        badgeCtrlSecretCam = findViewById(R.id.badgeCtrlSecretCam)
        rowCtrlSecretVib = findViewById(R.id.rowCtrlSecretVib)
        badgeCtrlSecretVib = findViewById(R.id.badgeCtrlSecretVib)
        rowCtrlShutterSound = findViewById(R.id.rowCtrlShutterSound)
        badgeCtrlShutterSound = findViewById(R.id.badgeCtrlShutterSound)
        rowCtrlPreviewTime = findViewById(R.id.rowCtrlPreviewTime)
        badgeCtrlPreviewTime = findViewById(R.id.badgeCtrlPreviewTime)

        ThreeFingerPreferences.reloadFromDisk(this)
        tvSetupUpdateDesc.text = getString(
            R.string.setup_update_desc_current,
            AppUpdateHelper.getLocalCommitSha(this)
        )

        cardUpdateBanner.setOnClickListener { startInAppUpdate() }
        btnUpdateNow.setOnClickListener { startInAppUpdate() }
        btnPrimaryAction.setOnClickListener { handlePrimaryActionClick() }
        rowSetupAccessibility.setOnClickListener { enableAccessibilityService() }
        rowSetupUsage.setOnClickListener { openUsageAccessSettings() }
        rowSetupAdb.setOnClickListener { handleAdbOrShizukuClick() }
        rowSetupBattery.setOnClickListener { requestBatteryExemption() }
        rowSetupRuntime.setOnClickListener { requestRuntimePermissions() }
        rowSetupAutoStart.setOnClickListener { openAutoStartSettings() }
        rowSetupUpdate.setOnClickListener { handleManualUpdateRowClick() }

        rowCtrlLens.setOnClickListener {
            ThreeFingerPreferences.setSmartLensSwipeUpEnabled(this, !ThreeFingerPreferences.smartLensSwipeUpEnabled)
            updateControlsUi()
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
        rowCtrlVolume.setOnClickListener {
            ThreeFingerPreferences.setVolumeShortcutEnabled(this, !ThreeFingerPreferences.volumeShortcutEnabled)
            updateControlsUi()
        }
        rowCtrlSecretCam.setOnClickListener {
            ThreeFingerPreferences.setSecretCameraEnabled(this, !ThreeFingerPreferences.secretCameraEnabled)
            updateControlsUi()
        }
        rowCtrlSecretVib.setOnClickListener {
            ThreeFingerPreferences.setSecretVibrationQuiet(this, !ThreeFingerPreferences.secretVibrationQuiet)
            SecretVibrator.vibrate(this, started = true)
            updateControlsUi()
        }
        rowCtrlShutterSound.setOnClickListener {
            ThreeFingerPreferences.setShutterSoundEnabled(this, !ThreeFingerPreferences.shutterSoundEnabled)
            updateControlsUi()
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
        outState.putBoolean(KEY_PROMPTED_SHIZUKU, promptedShizukuThisSession)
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
        // Cancel any active InstaPay watchdog cleanly using cross-process marker
        try {
            AccessibilityHelper.setWatchdogActive(this, false)
            stopService(Intent(this, InstaPayWatchdogService::class.java))
        } catch (_: Exception) {}

        if (AccessibilityHelper.isServiceBound(this)) {
            AccessibilityHelper.setUserManuallyDisabled(this, false)
        } else if (!AccessibilityHelper.isUserManuallyDisabled(this) &&
            AccessibilityHelper.hasSecureSettingsPermission(this)
        ) {
            if (AccessibilityHelper.isServiceInSecureSettings(this)) {
                // Uses app-scoped handler inside AccessibilityHelper so MainActivity finish never strands service OFF!
                AccessibilityHelper.forceResetAndEnable(this) {
                    uiHandler.post { if (!isFinishing && !isDestroyed) updateStatus() }
                }
            } else {
                AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = false)
            }
            uiHandler.postDelayed({ updateStatus() }, 500L)
        }
        updateStatus()
        AppUpdateHelper.resumePendingInstallIfReady(this)
        refreshAvailableUpdate(force = false, showUpToDateToast = false)
        if (!maybeAutoSetupViaShizuku()) {
            maybePromptUsageAccess()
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
                // Open accessibility settings directly
                AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = true)
            }
        } else {
            enableAccessibilityService()
        }
    }

    private fun enableAccessibilityService() {
        AccessibilityHelper.setUserManuallyDisabled(this, false)
        if (!AccessibilityHelper.hasSecureSettingsPermission(this) && ShizukuSetupHelper.isShizukuRunning()) {
            triggerShizukuActivation()
            return
        }
        if (AccessibilityHelper.hasSecureSettingsPermission(this) &&
            AccessibilityHelper.isServiceInSecureSettings(this) &&
            !AccessibilityHelper.isServiceBound(this)
        ) {
            AccessibilityHelper.forceResetAndEnable(this, ignoreInstaPayCheck = true) {
                uiHandler.post { if (!isFinishing && !isDestroyed) updateStatus() }
            }
            Toast.makeText(this, getString(R.string.toast_service_refreshed), Toast.LENGTH_SHORT).show()
        } else {
            val handled = AccessibilityHelper.setServiceEnabled(this, true)
            if (handled && AccessibilityHelper.hasSecureSettingsPermission(this)) {
                Toast.makeText(this, getString(R.string.toast_service_enabled), Toast.LENGTH_SHORT).show()
            }
        }
        uiHandler.postDelayed({ updateStatus() }, 450L)
        updateStatus()
    }

    private fun maybePromptUsageAccess() {
        if (promptedUsageThisSession || AccessibilityHelper.hasUsageStatsPermission(this)) return
        // Only show gentle single prompt if accessibility is already active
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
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
            btnPrimaryAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }

        applyBadgeState(badgeAccessibility, active)
        applyBadgeState(badgeUsage, AccessibilityHelper.hasUsageStatsPermission(this))
        val hasAdbSecure = AccessibilityHelper.hasSecureSettingsPermission(this)
        if (hasAdbSecure) {
            applyBadgeState(badgeAdb, true)
        } else {
            badgeAdb.setText(if (ShizukuSetupHelper.isShizukuRunning()) R.string.badge_shizuku else R.string.badge_optional)
            badgeAdb.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            badgeAdb.setBackgroundResource(R.drawable.bg_badge_setup)
        }
        applyBadgeState(badgeBattery, isBatteryUnrestricted())
        applyBadgeState(badgeRuntime, hasAllRuntimePermissions())
        updateControlsUi()

        val autoStartIntent = Intent("com.cyin.himgr.applicationmanager.view.activities.AUTO_START_ACTIVITY")
        val hasAutoStartScreen = packageManager.resolveActivity(autoStartIntent, 0) != null
        rowSetupAutoStart.visibility = if (hasAutoStartScreen) View.VISIBLE else View.GONE
        dividerAutoStart.visibility = if (hasAutoStartScreen) View.VISIBLE else View.GONE
    }

    private fun applyToggleChipState(badge: TextView, enabled: Boolean) {
        if (enabled) {
            badge.setText(R.string.badge_ready)
            badge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
            badge.setBackgroundResource(R.drawable.bg_badge_ready)
        } else {
            badge.setText(R.string.status_paused)
            badge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            badge.setBackgroundResource(R.drawable.bg_secondary_button)
        }
    }

    private fun updateControlsUi() {
        ThreeFingerPreferences.ensureLoaded(this)
        applyToggleChipState(badgeCtrlLens, ThreeFingerPreferences.smartLensSwipeUpEnabled)
        applyToggleChipState(badgeCtrlVolume, ThreeFingerPreferences.volumeShortcutEnabled)
        applyToggleChipState(badgeCtrlSecretCam, ThreeFingerPreferences.secretCameraEnabled)
        applyToggleChipState(badgeCtrlShutterSound, ThreeFingerPreferences.shutterSoundEnabled)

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
        if (!ShizukuSetupHelper.isShizukuRunning() || !needsDeveloperSetup()) return false
        if (ShizukuSetupHelper.hasShizukuPermission()) {
            runShizukuAutoSetup(showProgressToast = false)
            return true
        }
        if (!promptedShizukuThisSession) {
            promptedShizukuThisSession = true
            ShizukuSetupHelper.requestShizukuPermission()
            return true
        }
        return false
    }

    private fun triggerShizukuActivation() {
        if (ShizukuSetupHelper.hasShizukuPermission()) {
            runShizukuAutoSetup(showProgressToast = true)
        } else {
            promptedShizukuThisSession = true
            ShizukuSetupHelper.requestShizukuPermission()
        }
    }

    private fun runShizukuAutoSetup(showProgressToast: Boolean) {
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
                Toast.makeText(this, getString(R.string.toast_shizuku_success), Toast.LENGTH_SHORT).show()
            } else if (showProgressToast) {
                Toast.makeText(this, getString(R.string.toast_shizuku_failed), Toast.LENGTH_SHORT).show()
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
        if (ShizukuSetupHelper.isShizukuRunning()) {
            triggerShizukuActivation()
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
        try {
            startActivity(
                Intent("com.cyin.himgr.applicationmanager.view.activities.AUTO_START_ACTIVITY").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (_: Exception) {}
        }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
}
