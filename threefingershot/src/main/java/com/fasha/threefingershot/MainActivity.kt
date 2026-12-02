package com.fasha.threefingershot

import android.Manifest
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ultra-clean, card-free, zero-green editorial Settings Studio:
 * - Minimal top bar with ONLY: Pause toggle (turns translucent red when paused), Dark/Light toggle, Arabic/English toggle.
 * - Zero cards anywhere — flat, organized sections with distinct colored section headers.
 * - Dark Mode: Pure Black (#000000) background with Off-White (#E8E5DE) borders & transparent buttons.
 * - Light Mode: Pure White (#FFFFFF) background with Black (#111111) borders & transparent buttons.
 * - Instant zero-refresh, zero-flicker live Arabic/English and Dark/Light switching (no Activity recreate!).
 * - Subtle tactile haptic vibration on every activation button, toggle, and selector.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_RUNTIME_PERMS = 101
        private const val KEY_PROMPTED_USAGE = "key_prompted_usage"
        private const val KEY_SCROLL_Y = "key_scroll_y"
    }

    private data class StudioPalette(
        val bg: Int,
        val header: Int,
        val border: Int,
        val borderSubtle: Int,
        val divider: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textReadyMuted: Int,
        val sectionAccent: Int,
        val pausedFillRed: Int,
        val pausedStrokeRed: Int,
        val pausedTextRed: Int,
        val iconTint: Int,
        val switchOnTrack: Int,
        val switchThumbOn: Int,
        val switchThumbOff: Int,
        val ripple: Int,
        val isLight: Boolean
    )

    private fun darkPalette() = StudioPalette(
        bg = Color.parseColor("#000000"),
        header = Color.parseColor("#000000"),
        border = Color.parseColor("#E8E5DE"),           // Crisp Off-White borders
        borderSubtle = Color.parseColor("#4A4843"),     // Subtle secondary outline
        divider = Color.parseColor("#1F1E1C"),          // Clean flat row hairline
        textPrimary = Color.parseColor("#F5F3EE"),      // Crisp Off-White text
        textSecondary = Color.parseColor("#9A9892"),    // Balanced secondary text
        textReadyMuted = Color.parseColor("#B5B2AA"),   // Calm monochrome ready text (ZERO green!)
        sectionAccent = Color.parseColor("#60A5FA"),    // Distinct Electric Blue section headers
        pausedFillRed = Color.argb(64, 239, 68, 68),    // Translucent red when paused
        pausedStrokeRed = Color.parseColor("#EF4444"),
        pausedTextRed = Color.parseColor("#FCA5A5"),
        iconTint = Color.parseColor("#E8E5DE"),
        switchOnTrack = Color.parseColor("#E8E5DE"),
        switchThumbOn = Color.parseColor("#000000"),
        switchThumbOff = Color.parseColor("#E8E5DE"),
        ripple = Color.argb(38, 232, 229, 222),
        isLight = false
    )

    private fun lightPalette() = StudioPalette(
        bg = Color.parseColor("#FFFFFF"),
        header = Color.parseColor("#FFFFFF"),
        border = Color.parseColor("#111111"),           // Crisp Black borders
        borderSubtle = Color.parseColor("#B8B8B8"),     // Subtle secondary outline
        divider = Color.parseColor("#E6E6E6"),          // Clean flat row hairline
        textPrimary = Color.parseColor("#0A0A0A"),      // Crisp Black text
        textSecondary = Color.parseColor("#5C5C5C"),    // Balanced secondary text
        textReadyMuted = Color.parseColor("#555555"),   // Calm monochrome ready text (ZERO green!)
        sectionAccent = Color.parseColor("#1D4ED8"),    // Distinct Royal Cobalt section headers
        pausedFillRed = Color.argb(46, 220, 38, 38),    // Translucent red when paused
        pausedStrokeRed = Color.parseColor("#DC2626"),
        pausedTextRed = Color.parseColor("#B91C1C"),
        iconTint = Color.parseColor("#111111"),
        switchOnTrack = Color.parseColor("#111111"),
        switchThumbOn = Color.parseColor("#FFFFFF"),
        switchThumbOff = Color.parseColor("#111111"),
        ripple = Color.argb(28, 17, 17, 17),
        isLight = true
    )

    private lateinit var pal: StudioPalette
    private lateinit var uiCtx: Context
    private var isAr: Boolean = false

    // Bundled Fasha Studio fonts (immune to OEM serif overrides)
    private lateinit var tfRegular: Typeface
    private lateinit var tfMedium: Typeface
    private lateinit var tfBold: Typeface
    private lateinit var tfLatinBold: Typeface

    private val uiHandler = Handler(Looper.getMainLooper())
    private var cachedVibrator: Vibrator? = null
    private var promptedUsageThisSession = false
    private var usageDialog: AlertDialog? = null
    private var adbDialog: AlertDialog? = null
    private var privateVideosDialog: AlertDialog? = null

    private val pickSecretFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
                val label = SecretVideoStorage.extractFriendlyFolderLabel(uri)
                ThreeFingerPreferences.setSecretCameraCustomFolder(this, uri.toString(), label)
                Toast.makeText(
                    this,
                    uiCtx.getString(R.string.toast_secret_folder_set, label),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (_: Throwable) {
                Toast.makeText(this, tr(R.string.toast_secret_folder_failed), Toast.LENGTH_SHORT).show()
            }
        }
        updateControlsUi()
    }

    // Cached system-bar + cutout insets so in-place language/theme rebuilds NEVER jump under the status bar!
    private var lastInsetLeft: Int = 0
    private var lastInsetTop: Int = 0
    private var lastInsetRight: Int = 0
    private var lastInsetBottom: Int = 0

    // Dynamic UI references
    private lateinit var mainScrollView: ScrollView
    private lateinit var topPauseBtn: TextView
    private lateinit var topThemeBtn: TextView
    private lateinit var topLangBtn: TextView

    private lateinit var lensSwitch: PremiumSwitchView
    private lateinit var volumeSwitch: PremiumSwitchView
    private lateinit var secretCamSwitch: PremiumSwitchView
    private lateinit var secretVibBar: SegmentedLevelBar
    private lateinit var secretSaveModeBar: SegmentedLevelBar
    private lateinit var secretSaveStatusTv: TextView
    private lateinit var btnChooseSecretFolder: TextView
    private lateinit var btnViewPrivateVideos: TextView
    private lateinit var shutterSoundSwitch: PremiumSwitchView
    private lateinit var previewDurationBar: SegmentedLevelBar

    private lateinit var btnAccessibility: TextView
    private lateinit var btnUsage: TextView
    private lateinit var btnAdb: TextView
    private lateinit var btnBattery: TextView
    private lateinit var btnRuntime: TextView
    private lateinit var rowSetupAutoStart: View
    private lateinit var dividerAutoStart: View

    override fun attachBaseContext(newBase: Context) {
        ThreeFingerPreferences.ensureLoaded(newBase)
        val lang = ThreeFingerPreferences.appLanguage
        if (lang == "ar" || lang == "en") {
            val locale = Locale(lang)
            Locale.setDefault(locale)
            val cfg = Configuration(newBase.resources.configuration)
            cfg.setLocale(locale)
            cfg.setLayoutDirection(locale)
            super.attachBaseContext(newBase.createConfigurationContext(cfg))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    private fun buildLocalizedContext(langCode: String): Context {
        val effectiveLang = when (langCode) {
            "ar", "en" -> langCode
            else -> if (resources.configuration.locales[0].language == "ar") "ar" else "en"
        }
        val locale = Locale(effectiveLang)
        Locale.setDefault(locale)
        val cfg = Configuration(resources.configuration)
        cfg.setLocale(locale)
        cfg.setLayoutDirection(locale)
        return createConfigurationContext(cfg)
    }

    private fun tr(@StringRes id: Int): String = uiCtx.getString(id)

    override fun onCreate(savedInstanceState: Bundle?) {
        ThreeFingerPreferences.reloadFromDisk(this)
        pal = if (ThreeFingerPreferences.isLightTheme) lightPalette() else darkPalette()
        super.onCreate(savedInstanceState)

        promptedUsageThisSession = savedInstanceState?.getBoolean(KEY_PROMPTED_USAGE, false) == true
        val savedLang = ThreeFingerPreferences.appLanguage
        isAr = when (savedLang) {
            "ar" -> true
            "en" -> false
            else -> resources.configuration.locales[0].language == "ar"
        }
        uiCtx = buildLocalizedContext(if (isAr) "ar" else "en")

        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarsForPalette()
        loadStudioFonts()
        val root = buildRootView()
        setContentView(root)
        ViewCompat.requestApplyInsets(root)

        val restoredScrollY = savedInstanceState?.getInt(KEY_SCROLL_Y, 0) ?: 0
        if (restoredScrollY > 0) {
            mainScrollView.post { mainScrollView.scrollTo(0, restoredScrollY) }
        }

        updateStatus()
    }

    private fun applySystemBarsForPalette() {
        window.setBackgroundDrawable(ColorDrawable(pal.bg))
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = pal.isLight
        insetsController.isAppearanceLightNavigationBars = pal.isLight
    }

    /**
     * Rebuilds the UI in-place on the existing Window — ZERO Activity recreation, ZERO flash,
     * ZERO weird refresh when switching Arabic ↔ English or Dark ↔ Light!
     */
    private fun rebuildUiInPlace() {
        val savedScrollY = if (::mainScrollView.isInitialized) mainScrollView.scrollY else 0
        applySystemBarsForPalette()
        loadStudioFonts()
        val root = buildRootView()
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        updateStatus()
        if (savedScrollY > 0) {
            mainScrollView.post { mainScrollView.scrollTo(0, savedScrollY) }
        }
    }

    private fun loadStudioFonts() {
        val gsReg = try { Typeface.createFromAsset(assets, "fonts/GoogleSans-Regular.ttf") } catch (_: Throwable) { Typeface.SANS_SERIF }
        val gsMed = try { Typeface.createFromAsset(assets, "fonts/GoogleSans-Medium.ttf") } catch (_: Throwable) { gsReg }
        val notoAr = try { Typeface.createFromAsset(assets, "fonts/NotoSansArabic-Regular.ttf") } catch (_: Throwable) { Typeface.SANS_SERIF }

        tfLatinBold = Typeface.create(gsMed, Typeface.BOLD)
        if (isAr) {
            tfRegular = notoAr
            tfMedium = Typeface.create(notoAr, Typeface.NORMAL)
            tfBold = Typeface.create(notoAr, Typeface.BOLD)
        } else {
            tfRegular = gsReg
            tfMedium = gsMed
            tfBold = tfLatinBold
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PROMPTED_USAGE, promptedUsageThisSession)
        if (::mainScrollView.isInitialized) {
            outState.putInt(KEY_SCROLL_Y, mainScrollView.scrollY)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        usageDialog?.dismiss()
        usageDialog = null
        adbDialog?.dismiss()
        adbDialog = null
        privateVideosDialog?.dismiss()
        privateVideosDialog = null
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
                sendInternalServiceAction(AccessibilityHelper.ACTION_REFRESH_CALL_CALLBACK)
            }
            updateStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            InstaPayWatchdogJobHelper.cancelWatch(this)
            stopService(Intent(this, InstaPayWatchdogService::class.java))
        } catch (_: Exception) {}

        if (AccessibilityHelper.isServiceBound(this)) {
            AccessibilityHelper.setUserManuallyDisabled(this, false)
            ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
        } else if (!AccessibilityHelper.isUserManuallyDisabled(this) &&
            AccessibilityHelper.hasSecureSettingsPermission(this)
        ) {
            ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
            if (AccessibilityHelper.isServiceInSecureSettings(this)) {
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

    override fun onStop() {
        super.onStop()
        // Never fire immediate revive alarms on every Settings exit (avoids AMS reset storms on Android 15/16);
        // the persisted periodic guardian & onUnbind throttled self-heal handle genuine OEM kills safely.
        if (!isChangingConfigurations &&
            !AccessibilityHelper.isUserManuallyDisabled(this) &&
            !AccessibilityHelper.isWatchdogActive(this)
        ) {
            ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
        }
    }

    private fun sendInternalServiceAction(action: String) {
        try {
            sendBroadcast(
                Intent(action).apply { setPackage(packageName) },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Exception) {}
    }

    // ── Root Layout (Card-Free Minimalist Editorial Studio) ──────────────────

    private fun buildRootView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            layoutDirection = if (isAr) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // ── Minimal Top Action Bar: Pause + Theme + Language ONLY (Zero logo/name/studio/active clutter!) ──
        val headerWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.header)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58))
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }

        // Single clean "Pause" / "إيقاف" button: pauses or resumes service, turns translucent red when paused!
        topPauseBtn = TextView(this).apply {
            text = tr(R.string.hero_action_pause)
            textSize = 13f
            typeface = tfBold
            gravity = Gravity.CENTER
            minWidth = dp(82)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            includeFontPadding = false
            setOnClickListener {
                buzzLight()
                handlePrimaryActionClick()
            }
        }
        headerRow.addView(topPauseBtn)

        headerRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f)
        })

        // Dark / Light one-tap outlined toggle button (zero background fill)
        topThemeBtn = TextView(this).apply {
            text = if (pal.isLight) "🌙  ${tr(R.string.theme_dark)}" else "☀️  ${tr(R.string.theme_light)}"
            textSize = 12.5f
            typeface = tfBold
            gravity = Gravity.CENTER
            setTextColor(pal.textPrimary)
            setPadding(dp(13), dp(8), dp(13), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            background = makeOutlinedRipple(pal.border, dp(999).toFloat(), dp(1.2f))
            includeFontPadding = false
            setOnClickListener {
                buzzLight()
                val wantLight = !ThreeFingerPreferences.isLightTheme
                ThreeFingerPreferences.setLightTheme(this@MainActivity, wantLight)
                pal = if (wantLight) lightPalette() else darkPalette()
                rebuildUiInPlace()
            }
        }
        headerRow.addView(topThemeBtn)

        // Arabic / English one-tap outlined toggle button (zero background fill)
        topLangBtn = TextView(this).apply {
            text = if (isAr) "EN" else "عربي"
            textSize = 12.5f
            typeface = tfBold
            gravity = Gravity.CENTER
            minWidth = dp(58)
            setTextColor(pal.textPrimary)
            setPadding(dp(13), dp(8), dp(13), dp(8))
            background = makeOutlinedRipple(pal.border, dp(999).toFloat(), dp(1.2f))
            includeFontPadding = false
            setOnClickListener {
                buzzLight()
                val wantAr = !isAr
                val wantCode = if (wantAr) "ar" else "en"
                ThreeFingerPreferences.setAppLanguage(this@MainActivity, wantCode)
                isAr = wantAr
                uiCtx = buildLocalizedContext(wantCode)
                rebuildUiInPlace()
            }
        }
        headerRow.addView(topLangBtn)
        headerWrapper.addView(headerRow)

        headerWrapper.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(pal.divider)
        })
        root.addView(headerWrapper)

        // ── Clean Organized Card-Free Scroll Body ──
        val scrollBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(20), dp(10), dp(20), dp(36))
        }

        scrollBody.addView(buildSetupChecklistSection())
        scrollBody.addView(buildControlsSection())
        scrollBody.addView(buildSmartLensStudioSection())
        scrollBody.addView(buildShortcutsSection())

        val scrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isSmoothScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_ALWAYS
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scrollBody)
        }
        mainScrollView = scrollView
        root.addView(scrollView)

        fun applyInsetPadding(left: Int, top: Int, right: Int, bottom: Int) {
            lastInsetLeft = left
            lastInsetTop = top
            lastInsetRight = right
            lastInsetBottom = bottom
            headerWrapper.setPadding(left, top, right, 0)
            scrollView.setPadding(left, 0, right, bottom)
        }

        // Apply existing root/cached insets IMMEDIATELY before first draw so switching language/theme
        // never shifts the top bar under the status bar even for a single frame!
        val currentRootInsets = ViewCompat.getRootWindowInsets(window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        if (currentRootInsets != null) {
            applyInsetPadding(
                currentRootInsets.left,
                currentRootInsets.top,
                currentRootInsets.right,
                currentRootInsets.bottom
            )
        } else if (lastInsetTop > 0 || lastInsetBottom > 0 || lastInsetLeft > 0 || lastInsetRight > 0) {
            applyInsetPadding(lastInsetLeft, lastInsetTop, lastInsetRight, lastInsetBottom)
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            applyInsetPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        return root
    }

    // ── 1. Permissions & Activation Section (Explicit Outlined Buttons) ──────

    private fun buildSetupChecklistSection(): View {
        val wrapper = makeSectionWrapper(topMarginDp = 12)
        wrapper.addView(makeSectionHeader(tr(R.string.section_setup)))

        btnAccessibility = makeOutlinedActionButton { enableAccessibilityService() }
        wrapper.addView(
            makePermissionRow(
                iconRes = R.drawable.ic_gesture_swipe,
                title = tr(R.string.setup_accessibility_title),
                subtitle = tr(R.string.setup_accessibility_desc),
                actionButton = btnAccessibility
            ) { enableAccessibilityService() }
        )

        wrapper.addView(makeRowDivider())

        btnUsage = makeOutlinedActionButton { openUsageAccessSettings() }
        wrapper.addView(
            makePermissionRow(
                iconRes = R.drawable.ic_tool_check,
                title = tr(R.string.setup_usage_title),
                subtitle = tr(R.string.setup_usage_desc),
                actionButton = btnUsage
            ) { openUsageAccessSettings() }
        )

        wrapper.addView(makeRowDivider())

        btnAdb = makeOutlinedActionButton { showAdbSecureGuideDialog() }
        wrapper.addView(
            makePermissionRow(
                iconRes = R.drawable.ic_tools_studio,
                title = tr(R.string.setup_adb_title),
                subtitle = tr(R.string.setup_adb_desc),
                actionButton = btnAdb
            ) { showAdbSecureGuideDialog() }
        )

        wrapper.addView(makeRowDivider())

        btnBattery = makeOutlinedActionButton { requestBatteryExemption() }
        wrapper.addView(
            makePermissionRow(
                iconRes = R.drawable.ic_tip_bulb,
                title = tr(R.string.setup_battery_title),
                subtitle = tr(R.string.setup_battery_desc),
                actionButton = btnBattery
            ) { requestBatteryExemption() }
        )

        wrapper.addView(makeRowDivider())

        btnRuntime = makeOutlinedActionButton { requestRuntimePermissions() }
        wrapper.addView(
            makePermissionRow(
                iconRes = R.drawable.ic_preview_record,
                title = tr(R.string.setup_runtime_title),
                subtitle = tr(R.string.setup_runtime_desc),
                actionButton = btnRuntime
            ) { requestRuntimePermissions() }
        )

        dividerAutoStart = makeRowDivider().apply { visibility = View.GONE }
        wrapper.addView(dividerAutoStart)

        val btnAutoStart = makeOutlinedActionButton { openAutoStartSettings() }.apply {
            text = tr(R.string.badge_setup)
        }
        rowSetupAutoStart = makePermissionRow(
            iconRes = R.drawable.ic_scroll_shot,
            title = tr(R.string.setup_autostart_title),
            subtitle = tr(R.string.setup_autostart_desc),
            actionButton = btnAutoStart
        ) { openAutoStartSettings() }.apply { visibility = View.GONE }
        wrapper.addView(rowSetupAutoStart)

        return wrapper
    }

    // ── 2. Live Controls & Preferences (Flat Rows + Outlined Selectors) ──────

    private fun buildControlsSection(): View {
        val wrapper = makeSectionWrapper()
        wrapper.addView(makeSectionHeader(tr(R.string.section_controls)))

        lensSwitch = PremiumSwitchView(this)
        wrapper.addView(
            makeToggleRow(
                iconRes = R.drawable.ic_lens_translate_spark,
                title = tr(R.string.ctrl_lens_title),
                subtitle = tr(R.string.ctrl_lens_desc),
                switchView = lensSwitch
            ) { checked ->
                buzzLight()
                ThreeFingerPreferences.setSmartLensSwipeUpEnabled(this, checked)
            }
        )

        wrapper.addView(makeRowDivider())

        volumeSwitch = PremiumSwitchView(this)
        wrapper.addView(
            makeToggleRow(
                iconRes = R.drawable.ic_shortcut_volume,
                title = tr(R.string.ctrl_volume_title),
                subtitle = tr(R.string.ctrl_volume_desc),
                switchView = volumeSwitch
            ) { checked ->
                buzzLight()
                ThreeFingerPreferences.setVolumeShortcutEnabled(this, checked)
            }
        )

        wrapper.addView(makeRowDivider())

        secretCamSwitch = PremiumSwitchView(this)
        wrapper.addView(
            makeToggleRow(
                iconRes = R.drawable.ic_preview_record,
                title = tr(R.string.ctrl_secret_cam_title),
                subtitle = tr(R.string.ctrl_secret_cam_desc),
                switchView = secretCamSwitch
            ) { checked ->
                buzzLight()
                ThreeFingerPreferences.setSecretCameraEnabled(this, checked)
                if (checked && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestRuntimePermissions()
                }
            }
        )

        wrapper.addView(makeRowDivider())

        wrapper.addView(makeSubLabel(tr(R.string.ctrl_secret_vib_title)))
        wrapper.addView(makeSubHint(tr(R.string.ctrl_secret_vib_desc)))
        secretVibBar = SegmentedLevelBar(
            this,
            listOf(tr(R.string.badge_vib_strong), tr(R.string.badge_vib_quiet))
        ) { idx ->
            val quiet = (idx == 1)
            ThreeFingerPreferences.setSecretVibrationQuiet(this, quiet)
            SecretVibrator.vibrate(this, started = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(10)
            }
        }
        wrapper.addView(secretVibBar)

        wrapper.addView(makeRowDivider())

        wrapper.addView(makeSubLabel(tr(R.string.ctrl_secret_save_title)))
        wrapper.addView(makeSubHint(tr(R.string.ctrl_secret_save_desc)))
        secretSaveModeBar = SegmentedLevelBar(
            this,
            listOf(
                tr(R.string.badge_save_private),
                tr(R.string.badge_save_custom),
                tr(R.string.badge_save_gallery)
            )
        ) { idx ->
            buzzLight()
            when (idx) {
                0 -> {
                    ThreeFingerPreferences.setSecretCameraSaveMode(this, ThreeFingerPreferences.SAVE_MODE_PRIVATE)
                    updateSecretSaveLocationUi()
                }
                1 -> {
                    val savedUri = ThreeFingerPreferences.secretCameraTreeUri
                    if (savedUri.isNotBlank() && SecretVideoStorage.hasPersistedTreePermission(this, savedUri)) {
                        ThreeFingerPreferences.setSecretCameraSaveMode(this, ThreeFingerPreferences.SAVE_MODE_CUSTOM)
                        updateSecretSaveLocationUi()
                    } else {
                        launchSecretFolderPicker()
                    }
                }
                else -> {
                    ThreeFingerPreferences.setSecretCameraSaveMode(this, ThreeFingerPreferences.SAVE_MODE_GALLERY)
                    updateSecretSaveLocationUi()
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(10)
            }
        }
        wrapper.addView(secretSaveModeBar)

        secretSaveStatusTv = TextView(this).apply {
            textSize = 12f
            typeface = tfMedium
            setTextColor(pal.textSecondary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(8), 0, 0)
            includeFontPadding = false
        }
        wrapper.addView(secretSaveStatusTv)

        val saveActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        btnChooseSecretFolder = TextView(this).apply {
            textSize = 12.2f
            typeface = tfBold
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(pal.textPrimary)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = makeOutlinedRipple(pal.borderSubtle, dp(10).toFloat(), dp(1.1f))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                buzzLight()
                launchSecretFolderPicker()
            }
        }
        btnViewPrivateVideos = TextView(this).apply {
            textSize = 12.2f
            typeface = tfBold
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(pal.textPrimary)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = makeOutlinedRipple(pal.border, dp(10).toFloat(), dp(1.1f))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                buzzLight()
                showPrivateVideosDialog()
            }
        }
        saveActionsRow.addView(btnChooseSecretFolder)
        saveActionsRow.addView(btnViewPrivateVideos)
        wrapper.addView(saveActionsRow)

        wrapper.addView(makeRowDivider())

        shutterSoundSwitch = PremiumSwitchView(this)
        wrapper.addView(
            makeToggleRow(
                iconRes = R.drawable.ic_tile_screenshot,
                title = tr(R.string.ctrl_shutter_sound_title),
                subtitle = tr(R.string.ctrl_shutter_sound_desc),
                switchView = shutterSoundSwitch
            ) { checked ->
                buzzLight()
                ThreeFingerPreferences.setShutterSoundEnabled(this, checked)
            }
        )

        wrapper.addView(makeRowDivider())

        wrapper.addView(makeSubLabel(tr(R.string.ctrl_preview_time_title)))
        wrapper.addView(makeSubHint(tr(R.string.ctrl_preview_time_desc)))
        val durationValues = longArrayOf(2000L, 4000L, 6000L)
        previewDurationBar = SegmentedLevelBar(
            this,
            listOf(
                tr(R.string.badge_seconds_2),
                tr(R.string.badge_seconds_4),
                tr(R.string.badge_seconds_6)
            )
        ) { idx ->
            buzzLight()
            ThreeFingerPreferences.setPreviewDurationMs(this, durationValues.getOrElse(idx) { 4000L })
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(10)
            }
        }
        wrapper.addView(previewDurationBar)

        return wrapper
    }

    // ── 3. Smart Translation Studio (Card-Free + Outlined CTA) ───────────────

    private fun buildSmartLensStudioSection(): View {
        val wrapper = makeSectionWrapper()
        wrapper.addView(makeSectionHeader(tr(R.string.section_lens_studio)))

        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        titleLine.addView(TextView(this).apply {
            text = tr(R.string.lens_studio_title)
            textSize = 15f
            typeface = tfBold
            setTextColor(pal.textPrimary)
            includeFontPadding = false
        })
        titleLine.addView(TextView(this).apply {
            text = tr(R.string.lens_studio_pair)
            textSize = 11f
            typeface = tfBold
            setTextColor(pal.textPrimary)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) }
            background = outlinedDrawable(pal.border, dp(999).toFloat(), dp(1.1f))
            includeFontPadding = false
        })
        wrapper.addView(titleLine)

        wrapper.addView(TextView(this).apply {
            text = tr(R.string.lens_studio_subtitle)
            textSize = 12.5f
            typeface = tfRegular
            setTextColor(pal.textSecondary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        })

        fun makeChipRow(leftRes: Int, rightRes: Int, topMarginDp: Int): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(topMarginDp) }
                addView(makeFeatureTag(tr(leftRes), hasEndMargin = true))
                addView(makeFeatureTag(tr(rightRes), hasEndMargin = false))
            }
        }
        wrapper.addView(makeChipRow(R.string.lens_feat_fontsize, R.string.lens_feat_arabic_guard, 12))
        wrapper.addView(makeChipRow(R.string.lens_feat_entities, R.string.lens_feat_offline, 8))

        val launchLensBtn = TextView(this).apply {
            text = tr(R.string.lens_btn_launch_now)
            textSize = 13.8f
            typeface = tfBold
            setTextColor(pal.textPrimary)
            gravity = Gravity.CENTER
            minimumHeight = dp(46)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            background = makeOutlinedRipple(pal.border, dp(12).toFloat(), dp(1.3f))
            setOnClickListener {
                buzzLight()
                if (!AccessibilityHelper.isServiceBound(this@MainActivity)) {
                    enableAccessibilityService()
                } else {
                    if (!ThreeFingerPreferences.smartLensSwipeUpEnabled) {
                        ThreeFingerPreferences.setSmartLensSwipeUpEnabled(this@MainActivity, true)
                        updateControlsUi()
                    }
                    moveTaskToBack(true)
                    uiHandler.postDelayed({
                        sendInternalServiceAction(AccessibilityHelper.ACTION_TRIGGER_SMART_LENS)
                    }, 420L)
                }
            }
        }
        wrapper.addView(launchLensBtn)

        return wrapper
    }

    private fun makeFeatureTag(label: String, hasEndMargin: Boolean): TextView = TextView(this).apply {
        text = label
        textSize = 11.5f
        typeface = tfMedium
        setTextColor(pal.textPrimary)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = outlinedDrawable(pal.borderSubtle, dp(10).toFloat(), dp(1))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (hasEndMargin) marginEnd = dp(8)
        }
    }

    // ── 4. Shortcuts & Quick Tip (Flat Guide, Zero Cards) ────────────────────

    private fun buildShortcutsSection(): View {
        val wrapper = makeSectionWrapper()
        wrapper.addView(makeSectionHeader(tr(R.string.section_shortcuts)))

        wrapper.addView(
            makeInfoRow(
                iconRes = R.drawable.ic_gesture_swipe,
                title = tr(R.string.shortcut_swipe_title),
                subtitle = tr(R.string.shortcut_swipe_desc)
            )
        )
        wrapper.addView(makeRowDivider())
        wrapper.addView(
            makeInfoRow(
                iconRes = R.drawable.ic_gesture_swipe_up,
                title = tr(R.string.shortcut_lens_title),
                subtitle = tr(R.string.shortcut_lens_desc)
            )
        )
        wrapper.addView(makeRowDivider())
        wrapper.addView(
            makeInfoRow(
                iconRes = R.drawable.ic_shortcut_volume,
                title = tr(R.string.shortcut_volume_title),
                subtitle = tr(R.string.shortcut_volume_desc)
            )
        )
        wrapper.addView(makeRowDivider())
        wrapper.addView(
            makeInfoRow(
                iconRes = R.drawable.ic_tools_studio,
                title = tr(R.string.shortcut_tools_title),
                subtitle = tr(R.string.shortcut_tools_desc)
            )
        )
        wrapper.addView(makeRowDivider())
        wrapper.addView(
            makeInfoRow(
                iconRes = R.drawable.ic_tip_bulb,
                title = tr(R.string.tip_swipe_title),
                subtitle = tr(R.string.tip_swipe_desc)
            )
        )

        return wrapper
    }

    // ── State Sync & Actions ─────────────────────────────────────────────────

    private fun handlePrimaryActionClick() {
        val active = AccessibilityHelper.isServiceBound(this)
        if (active) {
            if (AccessibilityHelper.hasSecureSettingsPermission(this)) {
                AccessibilityHelper.setUserManuallyDisabled(this, true)
                AccessibilityHelper.cancelPendingReset()
                ServiceKeepAliveHelper.cancelAllGuardians(this)
                AccessibilityHelper.setServiceEnabled(this, false, openSettingsFallback = false)
                sendInternalServiceAction(AccessibilityHelper.ACTION_DISABLE_SERVICE_SELF)
                Toast.makeText(this, tr(R.string.toast_service_paused), Toast.LENGTH_SHORT).show()
                updatePauseButtonStyle(isRunning = false)
                uiHandler.postDelayed({ updateStatus() }, 350L)
            } else {
                AccessibilityHelper.setServiceEnabled(this, true, openSettingsFallback = true)
            }
        } else {
            enableAccessibilityService()
        }
    }

    private fun enableAccessibilityService() {
        AccessibilityHelper.setUserManuallyDisabled(this, false)
        ServiceKeepAliveHelper.ensurePeriodicGuardianScheduled(this)
        if (AccessibilityHelper.hasSecureSettingsPermission(this) &&
            AccessibilityHelper.isServiceInSecureSettings(this) &&
            !AccessibilityHelper.isServiceBound(this)
        ) {
            AccessibilityHelper.forceResetAndEnable(this) {
                uiHandler.post { if (!isFinishing && !isDestroyed) updateStatus() }
            }
            Toast.makeText(this, tr(R.string.toast_service_refreshed), Toast.LENGTH_SHORT).show()
        } else {
            val handled = AccessibilityHelper.setServiceEnabled(this, true)
            if (handled && AccessibilityHelper.hasSecureSettingsPermission(this)) {
                Toast.makeText(this, tr(R.string.toast_service_enabled), Toast.LENGTH_SHORT).show()
            }
        }
        uiHandler.postDelayed({ updateStatus() }, 450L)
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
                    .setTitle(tr(R.string.dialog_usage_title))
                    .setMessage(tr(R.string.dialog_usage_message))
                    .setPositiveButton(tr(R.string.action_enable_now)) { _, _ ->
                        buzzLight()
                        openUsageAccessSettings()
                    }
                    .setNegativeButton(tr(R.string.action_later), null)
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

    private fun updatePauseButtonStyle(isRunning: Boolean) {
        topPauseBtn.text = tr(if (isRunning) R.string.hero_action_pause else R.string.hero_action_resume)
        if (isRunning) {
            topPauseBtn.setTextColor(pal.textPrimary)
            topPauseBtn.background = makeOutlinedRipple(pal.border, dp(999).toFloat(), dp(1.2f))
        } else {
            // When paused/stopped: translucent crimson red background + crisp red border
            topPauseBtn.setTextColor(pal.pausedTextRed)
            topPauseBtn.background = makeTintedRipple(
                fill = pal.pausedFillRed,
                stroke = pal.pausedStrokeRed,
                radius = dp(999).toFloat(),
                strokeW = dp(1.3f)
            )
        }
    }

    private fun applyActionButtonState(btn: TextView, ready: Boolean, customLabel: String? = null) {
        val label = customLabel ?: if (ready) "${tr(R.string.badge_ready)} ✓" else tr(R.string.badge_setup)
        btn.text = label
        // ZERO green: calm monochrome Off-White/Charcoal when ready, high-contrast primary when setup needed
        btn.setTextColor(if (ready) pal.textReadyMuted else pal.textPrimary)
        btn.background = makeOutlinedRipple(
            stroke = if (ready) pal.borderSubtle else pal.border,
            radius = dp(999).toFloat(),
            strokeW = if (ready) dp(1) else dp(1.3f)
        )
    }

    private fun updateStatus() {
        val active = AccessibilityHelper.isServiceBound(this)
        val hasSecure = AccessibilityHelper.hasSecureSettingsPermission(this)

        updatePauseButtonStyle(isRunning = active)

        applyActionButtonState(btnAccessibility, active)
        applyActionButtonState(btnUsage, AccessibilityHelper.hasUsageStatsPermission(this))
        if (hasSecure) {
            applyActionButtonState(btnAdb, true)
        } else {
            applyActionButtonState(btnAdb, false, tr(R.string.badge_optional))
        }
        applyActionButtonState(btnBattery, isBatteryUnrestricted())
        applyActionButtonState(btnRuntime, hasAllRuntimePermissions())

        updateControlsUi()

        val autoStartIntent = Intent("com.cyin.himgr.applicationmanager.view.activities.AUTO_START_ACTIVITY")
        val hasAutoStartScreen = packageManager.resolveActivity(autoStartIntent, 0) != null
        rowSetupAutoStart.visibility = if (hasAutoStartScreen) View.VISIBLE else View.GONE
        dividerAutoStart.visibility = if (hasAutoStartScreen) View.VISIBLE else View.GONE
    }

    private fun updateControlsUi() {
        ThreeFingerPreferences.reloadFromDisk(this)
        lensSwitch.setChecked(ThreeFingerPreferences.smartLensSwipeUpEnabled, animate = false)
        volumeSwitch.setChecked(ThreeFingerPreferences.volumeShortcutEnabled, animate = false)
        secretCamSwitch.setChecked(ThreeFingerPreferences.secretCameraEnabled, animate = false)
        secretVibBar.setSelectedIndex(if (ThreeFingerPreferences.secretVibrationQuiet) 1 else 0)
        updateSecretSaveLocationUi()
        shutterSoundSwitch.setChecked(ThreeFingerPreferences.shutterSoundEnabled, animate = false)

        val durIdx = when (ThreeFingerPreferences.previewDurationMs) {
            2000L -> 0
            6000L -> 2
            else -> 1
        }
        previewDurationBar.setSelectedIndex(durIdx)
    }

    private fun updateSecretSaveLocationUi() {
        val mode = ThreeFingerPreferences.secretCameraSaveMode
        val treeUri = ThreeFingerPreferences.secretCameraTreeUri
        val hasValidTree = treeUri.isNotBlank() && SecretVideoStorage.hasPersistedTreePermission(this, treeUri)
        val label = ThreeFingerPreferences.secretCameraFolderLabel.ifBlank {
            if (hasValidTree) SecretVideoStorage.extractFriendlyFolderLabel(Uri.parse(treeUri)) else ""
        }
        val modeIdx = when (mode) {
            ThreeFingerPreferences.SAVE_MODE_CUSTOM -> 1
            ThreeFingerPreferences.SAVE_MODE_GALLERY -> 2
            else -> 0
        }
        secretSaveModeBar.setSelectedIndex(modeIdx)
        secretSaveStatusTv.text = when (mode) {
            ThreeFingerPreferences.SAVE_MODE_CUSTOM -> {
                if (hasValidTree && label.isNotBlank()) {
                    uiCtx.getString(R.string.secret_save_status_custom, label)
                } else {
                    tr(R.string.secret_save_status_custom_unset)
                }
            }
            ThreeFingerPreferences.SAVE_MODE_GALLERY -> tr(R.string.secret_save_status_gallery)
            else -> tr(R.string.secret_save_status_private)
        }
        btnChooseSecretFolder.text = tr(
            if (hasValidTree) R.string.btn_change_secret_folder else R.string.btn_choose_secret_folder
        )
        val privateCount = SecretVideoStorage.listPrivateVideos(this).size
        btnViewPrivateVideos.text = uiCtx.getString(R.string.btn_view_private_videos, privateCount)
    }

    private fun launchSecretFolderPicker() {
        try {
            val initialUri = ThreeFingerPreferences.secretCameraTreeUri
                .takeIf { it.isNotBlank() }
                ?.let { try { Uri.parse(it) } catch (_: Throwable) { null } }
            pickSecretFolderLauncher.launch(initialUri)
        } catch (_: Throwable) {
            Toast.makeText(this, tr(R.string.toast_secret_folder_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPrivateVideosDialog() {
        val videos = SecretVideoStorage.listPrivateVideos(this)
        privateVideosDialog?.dismiss()
        if (videos.isEmpty()) {
            privateVideosDialog = AlertDialog.Builder(this)
                .setTitle(tr(R.string.dialog_private_videos_title))
                .setMessage(tr(R.string.dialog_private_videos_empty))
                .setPositiveButton(tr(R.string.editor_done), null)
                .show()
            return
        }
        val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
        val items = videos.map { f ->
            val mb = String.format(Locale.US, "%.1f MB", f.length() / (1024.0 * 1024.0))
            "${fmt.format(Date(f.lastModified()))}  •  $mb"
        }.toTypedArray()

        privateVideosDialog = AlertDialog.Builder(this)
            .setTitle("${tr(R.string.dialog_private_videos_title)} (${videos.size})")
            .setItems(items) { _, which ->
                val selected = videos.getOrNull(which) ?: return@setItems
                showPrivateVideoActionsDialog(selected)
            }
            .setNegativeButton(tr(R.string.editor_close), null)
            .show()
    }

    private fun showPrivateVideoActionsDialog(file: File) {
        val actions = arrayOf(
            tr(R.string.action_play_video),
            tr(R.string.editor_share),
            tr(R.string.action_export_gallery),
            tr(R.string.action_delete_video)
        )
        privateVideosDialog?.dismiss()
        privateVideosDialog = AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(actions) { _, idx ->
                buzzLight()
                when (idx) {
                    0 -> playPrivateVideo(file)
                    1 -> sharePrivateVideo(file)
                    2 -> {
                        val exported = SecretVideoStorage.exportPrivateVideoToGallery(this, file)
                        Toast.makeText(
                            this,
                            tr(if (exported != null) R.string.toast_video_exported_gallery else R.string.editor_save_failed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> {
                        AlertDialog.Builder(this)
                            .setMessage(tr(R.string.dialog_delete_video_confirm))
                            .setPositiveButton(tr(R.string.action_delete_video)) { _, _ ->
                                try { file.delete() } catch (_: Throwable) {}
                                Toast.makeText(this, tr(R.string.toast_video_deleted), Toast.LENGTH_SHORT).show()
                                updateSecretSaveLocationUi()
                                showPrivateVideosDialog()
                            }
                            .setNegativeButton(tr(R.string.record_cancel), null)
                            .show()
                    }
                }
            }
            .setNegativeButton(tr(R.string.editor_close), null)
            .show()
    }

    private fun playPrivateVideo(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, tr(R.string.chooser_open_with)))
        } catch (_: Throwable) {
            Toast.makeText(this, tr(R.string.toast_video_open_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun sharePrivateVideo(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, tr(R.string.editor_share)))
        } catch (_: Throwable) {
            Toast.makeText(this, tr(R.string.editor_share_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAdbSecureGuideDialog() {
        val adbCmd = "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
        adbDialog?.dismiss()
        adbDialog = AlertDialog.Builder(this)
            .setTitle(tr(R.string.dialog_adb_title))
            .setMessage(tr(R.string.dialog_adb_message))
            .setPositiveButton(tr(R.string.action_copy_cmd)) { _, _ ->
                buzzLight()
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("ADB Command", adbCmd))
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(this, tr(R.string.toast_adb_copied), Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {}
            }
            .setNegativeButton(tr(R.string.editor_done), null)
            .show()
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

    private fun buzzLight() {
        try {
            val vib = cachedVibrator ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            })?.also { cachedVibrator = it }
            if (vib != null && vib.hasVibrator()) {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                        vib.vibrate(
                            VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK),
                            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
                        )
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                        vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                        vib.vibrate(VibrationEffect.createOneShot(10L, 68))
                    }
                    else -> {
                        @Suppress("DEPRECATION")
                        vib.vibrate(10L)
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    // ── Reusable Card-Free Editorial UI Builders ─────────────────────────────

    private fun makeSectionWrapper(topMarginDp: Int = 24): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(4)
        }
    }

    /**
     * Distinct, unmistakable section header colored with Electric/Cobalt Blue (`pal.sectionAccent`)
     * so section titles immediately stand out from the monochrome Off-White / Black rows beneath!
     */
    private fun makeSectionHeader(label: String): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val accentBar = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(18)).apply {
                marginEnd = dp(10)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(pal.sectionAccent)
            }
        }
        titleRow.addView(accentBar)

        titleRow.addView(TextView(this).apply {
            text = label
            textSize = 15.5f
            typeface = tfBold
            letterSpacing = if (isAr) 0f else 0.06f
            setTextColor(pal.sectionAccent)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(titleRow)

        header.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1.2f)).apply {
                topMargin = dp(9)
            }
            setBackgroundColor(pal.border)
        })
        return header
    }

    private fun makeSubLabel(textStr: String): TextView = TextView(this).apply {
        text = textStr
        textSize = 14f
        typeface = tfBold
        setTextColor(pal.textPrimary)
        gravity = Gravity.START
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        includeFontPadding = false
    }

    private fun makeSubHint(textStr: String): TextView = TextView(this).apply {
        text = textStr
        textSize = 12f
        typeface = tfRegular
        setTextColor(pal.textSecondary)
        gravity = Gravity.START
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setPadding(0, dp(3), 0, 0)
        includeFontPadding = false
    }

    private fun makeRowDivider(topDp: Int = 13, bottomDp: Int = 13): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(topDp)
            bottomMargin = dp(bottomDp)
        }
        setBackgroundColor(pal.divider)
    }

    private fun makeIconBadge(
        iconRes: Int,
        sizeDp: Int = 36,
        iconDp: Int = 19
    ): FrameLayout {
        val box = FrameLayout(this).apply {
            val s = dp(sizeDp)
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = dp(12) }
            background = outlinedDrawable(pal.borderSubtle, dp(10).toFloat(), dp(1))
        }
        box.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(pal.iconTint, PorterDuff.Mode.SRC_IN)
            val s = dp(iconDp)
            layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
        })
        return box
    }

    private fun makeOutlinedActionButton(onClick: () -> Unit): TextView = TextView(this).apply {
        textSize = 12f
        typeface = tfBold
        gravity = Gravity.CENTER
        minWidth = dp(70)
        setTextColor(pal.textPrimary)
        setPadding(dp(13), dp(7), dp(13), dp(7))
        background = makeOutlinedRipple(pal.border, dp(999).toFloat(), dp(1.2f))
        includeFontPadding = false
        setOnClickListener {
            buzzLight()
            onClick()
        }
    }

    private fun makeToggleRow(
        iconRes: Int,
        title: String,
        subtitle: String,
        switchView: PremiumSwitchView,
        onToggled: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val next = !switchView.isChecked
                switchView.setChecked(next, animate = true)
                onToggled(next)
            }
        }
        row.addView(makeIconBadge(iconRes))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 14.5f
            typeface = tfBold
            setTextColor(pal.textPrimary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = false
        })
        col.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            typeface = tfRegular
            setTextColor(pal.textSecondary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            setPadding(0, dp(3), 0, 0)
            includeFontPadding = false
        })
        row.addView(col)

        switchView.layoutParams = LinearLayout.LayoutParams(dp(48), dp(28))
        switchView.onToggle = onToggled
        row.addView(switchView)
        return row
    }

    private fun makePermissionRow(
        iconRes: Int,
        title: String,
        subtitle: String,
        actionButton: TextView,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                buzzLight()
                onClick()
            }
        }
        row.addView(makeIconBadge(iconRes))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 14.5f
            typeface = tfBold
            setTextColor(pal.textPrimary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = false
        })
        col.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            typeface = tfRegular
            setTextColor(pal.textSecondary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            setPadding(0, dp(3), 0, 0)
            includeFontPadding = false
        })
        row.addView(col)
        row.addView(actionButton)
        return row
    }

    private fun makeInfoRow(
        iconRes: Int,
        title: String,
        subtitle: String
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(makeIconBadge(iconRes))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 14.2f
            typeface = tfBold
            setTextColor(pal.textPrimary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = false
        })
        col.addView(TextView(this).apply {
            text = subtitle
            textSize = 12.2f
            typeface = tfRegular
            setTextColor(pal.textSecondary)
            gravity = Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(col)
        return row
    }

    private fun outlinedDrawable(stroke: Int, radius: Float, strokeW: Int = dp(1)): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.TRANSPARENT)
            if (stroke != Color.TRANSPARENT && strokeW > 0) setStroke(strokeW, stroke)
        }

    private fun makeOutlinedRipple(stroke: Int, radius: Float, strokeW: Int = dp(1.2f)): RippleDrawable {
        val content = outlinedDrawable(stroke, radius, strokeW)
        val mask = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(pal.ripple), content, mask)
    }

    private fun makeTintedRipple(fill: Int, stroke: Int, radius: Float, strokeW: Int = dp(1.2f)): RippleDrawable {
        val content = GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
            if (stroke != Color.TRANSPARENT && strokeW > 0) setStroke(strokeW, stroke)
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(pal.ripple), content, mask)
    }

    private fun dp(v: Int): Int =
        if (v <= 0) 0 else (v * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun dp(v: Float): Int =
        if (v <= 0f) 0 else (v * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    // ── Minimal Outlined 60fps Switch ────────────────────────────────────────

    private inner class PremiumSwitchView(context: Context) : View(context) {
        var isChecked: Boolean = false
            private set
        var onToggle: ((Boolean) -> Unit)? = null

        private var progress = 0f
        private var animator: ValueAnimator? = null
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.3f).toFloat()
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        init {
            setOnClickListener {
                val next = !isChecked
                setChecked(next, animate = true)
                onToggle?.invoke(next)
            }
        }

        fun setChecked(checked: Boolean, animate: Boolean) {
            isChecked = checked
            val target = if (checked) 1f else 0f
            animator?.cancel()
            if (!animate) {
                progress = target
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(progress, target).apply {
                duration = 160L
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            val inset = dp(1.2f).toFloat()
            rect.set(inset, inset, w - inset, h - inset)

            if (progress > 0.01f) {
                fillPaint.color = pal.switchOnTrack
                fillPaint.alpha = (progress * 255).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(rect, r, r, fillPaint)
            }

            borderPaint.color = pal.border
            canvas.drawRoundRect(rect, r, r, borderPaint)

            val pad = dp(4f).toFloat()
            val thumbR = (h - pad * 2f) / 2f
            val effectiveProg = if (layoutDirection == LAYOUT_DIRECTION_RTL) (1f - progress) else progress
            val cx = pad + thumbR + effectiveProg * (w - pad * 2f - thumbR * 2f)
            thumbPaint.color = blendColor(pal.switchThumbOff, pal.switchThumbOn, progress)
            canvas.drawCircle(cx, h / 2f, thumbR, thumbPaint)
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            super.onDetachedFromWindow()
        }
    }

    // ── Transparent Outlined Segmented Control (Zero Background Fill) ────────

    private inner class SegmentedLevelBar(
        context: Context,
        labels: List<String>,
        private val onSelected: (Int) -> Unit
    ) : LinearLayout(context) {
        private val chips = ArrayList<TextView>(labels.size)
        private var selectedIdx = 0

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = outlinedDrawable(pal.borderSubtle, dp(12).toFloat(), dp(1.1f))

            labels.forEachIndexed { idx, label ->
                val tv = TextView(context).apply {
                    text = label
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        if (selectedIdx != idx) {
                            setSelectedIndex(idx)
                        }
                        onSelected(idx)
                    }
                }
                chips.add(tv)
                addView(tv)
            }
            setSelectedIndex(0)
        }

        fun setSelectedIndex(index: Int) {
            selectedIdx = index.coerceIn(0, (chips.size - 1).coerceAtLeast(0))
            chips.forEachIndexed { i, tv ->
                val sel = i == selectedIdx
                tv.typeface = if (sel) tfBold else tfMedium
                tv.setTextColor(if (sel) pal.textPrimary else pal.textSecondary)
                tv.background = if (sel) {
                    outlinedDrawable(pal.border, dp(9).toFloat(), dp(1.4f))
                } else {
                    null
                }
            }
        }
    }

    private fun blendColor(c1: Int, c2: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t).toInt()
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t).toInt()
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t).toInt()
        return Color.rgb(r, g, b)
    }
}
