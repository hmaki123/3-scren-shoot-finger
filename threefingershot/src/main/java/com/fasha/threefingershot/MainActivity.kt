package com.fasha.threefingershot

import android.Manifest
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_RUNTIME_PERMS = 101
        private const val KEY_PROMPTED_USAGE = "key_prompted_usage"
    }

    private lateinit var layoutStatusBadge: View
    private lateinit var viewStatusDot: View
    private lateinit var tvStatusBadge: TextView
    private lateinit var btnPrimaryAction: AppCompatButton

    private lateinit var rowSetupAccessibility: View
    private lateinit var badgeAccessibility: TextView
    private lateinit var rowSetupUsage: View
    private lateinit var badgeUsage: TextView
    private lateinit var rowSetupBattery: View
    private lateinit var badgeBattery: TextView
    private lateinit var rowSetupRuntime: View
    private lateinit var badgeRuntime: TextView
    private lateinit var rowSetupAutoStart: View
    private lateinit var dividerAutoStart: View

    private val uiHandler = Handler(Looper.getMainLooper())
    private var promptedUsageThisSession = false
    private var usageDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        promptedUsageThisSession = savedInstanceState?.getBoolean(KEY_PROMPTED_USAGE, false) == true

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
        btnPrimaryAction = findViewById(R.id.btnPrimaryAction)

        rowSetupAccessibility = findViewById(R.id.rowSetupAccessibility)
        badgeAccessibility = findViewById(R.id.badgeAccessibility)
        rowSetupUsage = findViewById(R.id.rowSetupUsage)
        badgeUsage = findViewById(R.id.badgeUsage)
        rowSetupBattery = findViewById(R.id.rowSetupBattery)
        badgeBattery = findViewById(R.id.badgeBattery)
        rowSetupRuntime = findViewById(R.id.rowSetupRuntime)
        badgeRuntime = findViewById(R.id.badgeRuntime)
        rowSetupAutoStart = findViewById(R.id.rowSetupAutoStart)
        dividerAutoStart = findViewById(R.id.dividerAutoStart)

        btnPrimaryAction.setOnClickListener { handlePrimaryActionClick() }
        rowSetupAccessibility.setOnClickListener { enableAccessibilityService() }
        rowSetupUsage.setOnClickListener { openUsageAccessSettings() }
        rowSetupBattery.setOnClickListener { requestBatteryExemption() }
        rowSetupRuntime.setOnClickListener { requestRuntimePermissions() }
        rowSetupAutoStart.setOnClickListener { openAutoStartSettings() }

        updateStatus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PROMPTED_USAGE, promptedUsageThisSession)
    }

    override fun onDestroy() {
        super.onDestroy()
        usageDialog?.dismiss()
        usageDialog = null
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
        maybePromptUsageAccess()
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
        applyBadgeState(badgeBattery, isBatteryUnrestricted())
        applyBadgeState(badgeRuntime, hasAllRuntimePermissions())

        val autoStartIntent = Intent("com.cyin.himgr.applicationmanager.view.activities.AUTO_START_ACTIVITY")
        val hasAutoStartScreen = packageManager.resolveActivity(autoStartIntent, 0) != null
        rowSetupAutoStart.visibility = if (hasAutoStartScreen) View.VISIBLE else View.GONE
        dividerAutoStart.visibility = if (hasAutoStartScreen) View.VISIBLE else View.GONE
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
