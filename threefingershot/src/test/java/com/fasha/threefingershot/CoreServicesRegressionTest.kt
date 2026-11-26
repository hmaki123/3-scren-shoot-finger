package com.fasha.threefingershot

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Part 3 regression tests for core ThreeFingerShot services & cross-process contracts.
 */
class CoreServicesRegressionTest {

    /**
     * Simulates an isolated process (`:main` vs `:watchdog`) that shares the same `filesDir`
     * on disk but maintains its own in-memory SharedPreferences cache (matching Android MODE_PRIVATE).
     */
    private class FakeProcessContext(
        private val sharedFilesDir: File
    ) : ContextWrapper(null) {
        private val processPrefsCache = mutableMapOf<String, InMemorySharedPreferences>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = sharedFilesDir

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            return processPrefsCache.getOrPut(name) { InMemorySharedPreferences() }
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    @Test
    fun isUserManuallyDisabled_ignoresStaleWatchdogSharedPreferencesAfterMainClearsMarker() {
        val tempDir = Files.createTempDirectory("fasha_ipc_manual_test").toFile()
        try {
            val mainProcessCtx = FakeProcessContext(tempDir)
            val watchdogProcessCtx = FakeProcessContext(tempDir)

            // Simulate user pausing manually while watchdog process caches `true` in its own MODE_PRIVATE prefs
            AccessibilityHelper.setUserManuallyDisabled(mainProcessCtx, true)
            watchdogProcessCtx.getSharedPreferences("fasha_service_control", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("user_manually_disabled", true)
                .commit()

            assertTrue(AccessibilityHelper.isUserManuallyDisabled(mainProcessCtx))
            assertTrue(AccessibilityHelper.isUserManuallyDisabled(watchdogProcessCtx))

            // Now :main re-enables service (deletes disk marker + updates :main prefs only)
            AccessibilityHelper.setUserManuallyDisabled(mainProcessCtx, false)

            // :watchdog MUST see `false` from the disk marker and NEVER read its stale cached `true`!
            assertFalse(AccessibilityHelper.isUserManuallyDisabled(mainProcessCtx))
            assertFalse(
                "Watchdog process must not be poisoned by stale SharedPreferences after :main clears marker",
                AccessibilityHelper.isUserManuallyDisabled(watchdogProcessCtx)
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun isWatchdogActive_syncsAccuratelyAcrossMainAndWatchdogProcesses() {
        val tempDir = Files.createTempDirectory("fasha_ipc_watchdog_test").toFile()
        try {
            val mainProcessCtx = FakeProcessContext(tempDir)
            val watchdogProcessCtx = FakeProcessContext(tempDir)

            AccessibilityHelper.setWatchdogActive(watchdogProcessCtx, true)
            assertTrue(AccessibilityHelper.isWatchdogActive(mainProcessCtx))
            assertTrue(AccessibilityHelper.isWatchdogActive(watchdogProcessCtx))

            // MainActivity onResume clears the disk flag from :main
            AccessibilityHelper.setWatchdogActive(mainProcessCtx, false)
            assertFalse(AccessibilityHelper.isWatchdogActive(mainProcessCtx))
            assertFalse(AccessibilityHelper.isWatchdogActive(watchdogProcessCtx))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun arabicStringResources_haveFullParityWithEnglishStrings() {
        val enFile = File("src/main/res/values/strings.xml")
        val arFile = File("src/main/res/values-ar/strings.xml")
        assertTrue("English strings.xml should exist at ${enFile.absolutePath}", enFile.exists())
        assertTrue("Arabic strings.xml should exist at ${arFile.absolutePath}", arFile.exists())

        val keyRegex = Regex("""<string\s+name="([^"]+)"""")
        val enKeys = keyRegex.findAll(enFile.readText()).map { it.groupValues[1] }.toSet()
        val arKeys = keyRegex.findAll(arFile.readText()).map { it.groupValues[1] }.toSet()

        val missingInArabic = enKeys - arKeys
        val extraInArabic = arKeys - enKeys
        assertEquals("Missing Arabic translations for keys: $missingInArabic", emptySet<String>(), missingInArabic)
        assertEquals("Extra Arabic keys not present in English: $extraInArabic", emptySet<String>(), extraInArabic)
    }

    @Test
    fun dayNightColorResources_haveFullParityBetweenLightAndDarkModes() {
        val lightFile = File("src/main/res/values/colors.xml")
        val darkFile = File("src/main/res/values-night/colors.xml")
        assertTrue("Light mode colors.xml should exist", lightFile.exists())
        assertTrue("Dark mode values-night/colors.xml should exist", darkFile.exists())

        val keyRegex = Regex("""<color\s+name="([^"]+)"""")
        val lightKeys = keyRegex.findAll(lightFile.readText()).map { it.groupValues[1] }.toSet()
        val darkKeys = keyRegex.findAll(darkFile.readText()).map { it.groupValues[1] }.toSet()

        assertEquals("Missing Dark Mode colors: ${lightKeys - darkKeys}", emptySet<String>(), lightKeys - darkKeys)
        assertEquals("Extra Dark Mode colors: ${darkKeys - lightKeys}", emptySet<String>(), darkKeys - lightKeys)
    }

    @Test
    fun manifestAndProguard_excludeDeletedDeadCallRecorderService() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val proguard = File("proguard-rules.pro").readText()
        assertFalse("Dead CallRecorderService should not be in AndroidManifest.xml", manifest.contains("CallRecorderService"))
        assertFalse("Dead CallRecorderService should not be in proguard-rules.pro", proguard.contains("CallRecorderService"))
    }

    @Test
    fun proguardRules_keepSmartLensActivityAndOverlayView() {
        val proguardFile = File("proguard-rules.pro")
        assertTrue("proguard-rules.pro should exist", proguardFile.exists())
        val content = proguardFile.readText()
        assertTrue(content.contains("com.fasha.threefingershot.screenlens.SmartLensActivity"))
        assertTrue(content.contains("com.fasha.threefingershot.screenlens.ScreenLensOverlayView"))
    }

    @Test
    fun volumeChordDetector_resetClearsAllPendingAndConsumedStateCleanly() {
        val scheduled = mutableListOf<Runnable>()
        var comboCount = 0
        val detector = VolumeChordDetector(
            scheduleTask = { _, r -> scheduled.add(r) },
            cancelTask = { r -> scheduled.remove(r) },
            onComboTriggered = { comboCount++ }
        )

        assertTrue(detector.onVolumeKeyEvent(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 0, 100L))
        assertTrue(detector.hasActiveOrPendingState())

        // Simulating scroll capture start calling resetVolumeKeyTracking()
        detector.reset()
        assertFalse(detector.hasActiveOrPendingState())
        assertTrue(scheduled.isEmpty())
        assertEquals(0, comboCount)
    }

    @Test
    fun threeFingerPreferences_persistsAndCyclesLiveSettingsAndThemeModeCleanly() {
        val tempDir = Files.createTempDirectory("fasha_prefs_test").toFile()
        try {
            val ctx = FakeProcessContext(tempDir)
            ThreeFingerPreferences.reloadFromDisk(ctx)
            assertTrue(ThreeFingerPreferences.smartLensSwipeUpEnabled)
            assertTrue(ThreeFingerPreferences.volumeShortcutEnabled)
            // Opt-in by default so idle phones enter Deep Doze overnight
            assertFalse(ThreeFingerPreferences.secretCameraEnabled)
            assertFalse(ThreeFingerPreferences.secretVibrationQuiet)
            assertEquals(4000L, ThreeFingerPreferences.previewDurationMs)
            assertEquals(ThreeFingerPreferences.THEME_SYSTEM, ThreeFingerPreferences.themeMode)

            ThreeFingerPreferences.setSecretCameraEnabled(ctx, true)
            ThreeFingerPreferences.setSecretVibrationQuiet(ctx, true)
            assertEquals(6000L, ThreeFingerPreferences.cyclePreviewDurationMs(ctx))
            assertEquals(2000L, ThreeFingerPreferences.cyclePreviewDurationMs(ctx))
            assertEquals(4000L, ThreeFingerPreferences.cyclePreviewDurationMs(ctx))

            assertEquals(ThreeFingerPreferences.THEME_LIGHT, ThreeFingerPreferences.cycleThemeMode(ctx))
            assertEquals(ThreeFingerPreferences.THEME_DARK, ThreeFingerPreferences.cycleThemeMode(ctx))
            assertEquals(ThreeFingerPreferences.THEME_SYSTEM, ThreeFingerPreferences.cycleThemeMode(ctx))

            assertEquals(
                androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO,
                ThreeFingerPreferences.toAppCompatNightMode(ThreeFingerPreferences.THEME_LIGHT)
            )
            assertEquals(
                androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES,
                ThreeFingerPreferences.toAppCompatNightMode(ThreeFingerPreferences.THEME_DARK)
            )
            assertEquals(
                androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
                ThreeFingerPreferences.toAppCompatNightMode(ThreeFingerPreferences.THEME_SYSTEM)
            )

            assertTrue(ThreeFingerPreferences.secretCameraEnabled)
            assertTrue(ThreeFingerPreferences.secretVibrationQuiet)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun uiPalette_containsZeroPurpleOrBlueChromeAcrossDayNightAndSmartLens() {
        val filesToCheck = listOf(
            File("src/main/res/values/colors.xml"),
            File("src/main/res/values-night/colors.xml"),
            File("src/main/java/com/fasha/threefingershot/screenlens/ScreenLensOverlayView.kt")
        ) + File("src/main/res/drawable").listFiles { _, name -> name.startsWith("ic_") && name.endsWith(".xml") }
            .orEmpty().toList()

        val hexRegex = Regex("""#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})\b""")
        val violations = mutableListOf<String>()
        for (file in filesToCheck) {
            assertTrue("Expected palette file ${file.path} to exist", file.exists())
            val text = file.readText()
            for (match in hexRegex.findAll(text)) {
                val hex = match.groupValues[1]
                val rgb = hex.takeLast(6)
                val r = rgb.substring(0, 2).toInt(16) / 255f
                val g = rgb.substring(2, 4).toInt(16) / 255f
                val b = rgb.substring(4, 6).toInt(16) / 255f
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val delta = maxC - minC
                val sat = if (maxC == 0f) 0f else delta / maxC
                val hue = when {
                    delta == 0f -> 0f
                    maxC == r -> 60f * (((g - b) / delta) % 6f)
                    maxC == g -> 60f * (((b - r) / delta) + 2f)
                    else -> 60f * (((r - g) / delta) + 4f)
                }.let { if (it < 0f) it + 360f else it }
                if (hue in 190f..315f && sat > 0.12f && maxC > 0.08f) {
                    violations.add("${file.name}: #$hex (H=${hue.toInt()}°, S=${"%.2f".format(sat)})")
                }
            }
        }
        assertEquals("UI palette must contain zero purple/indigo/blue chrome", emptyList<String>(), violations)
    }

    @Test
    fun screenshotCopyPaths_useFastJpegAndSharedLightHapticAndInstantScrollFinish() {
        val serviceSource = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val editorSource = File("src/main/java/com/fasha/threefingershot/CropScreenshotActivity.kt").readText()

        assertFalse("Service clipboard copy must not use slow PNG encoding", serviceSource.contains("Bitmap.CompressFormat.PNG"))
        assertFalse("Editor clipboard copy must not use slow PNG encoding", editorSource.contains("Bitmap.CompressFormat.PNG"))
        assertTrue("Service must play light copy haptic", serviceSource.contains("HapticFeedbackHelper.playLightCopyHaptic"))
        assertTrue("Editor must play light copy haptic on btnCopy", editorSource.contains("HapticFeedbackHelper.playLightCopyHaptic"))
        assertFalse(
            "Scroll finish must open editor instantly without 1.4s captureCleanFinalScrollFrame delay",
            serviceSource.contains("captureCleanFinalScrollFrame")
        )
    }

    @Test
    fun proguardRules_keepShizukuServerAidlAndScriptBuilder() {
        val proguard = File("proguard-rules.pro").readText()
        assertTrue("proguard-rules.pro must keep moe.shizuku.**", proguard.contains("-keep class moe.shizuku.**"))
        assertTrue("proguard-rules.pro must keep rikka.shizuku.**", proguard.contains("-keep class rikka.shizuku.**"))
        assertTrue("proguard-rules.pro must keep ShizukuScriptBuilder", proguard.contains("com.fasha.threefingershot.ShizukuScriptBuilder"))
    }

    @Test
    fun shizukuScriptBuilder_buildsCompleteScriptWithoutAndroidLooper() {
        val script = ShizukuScriptBuilder.buildDeveloperSetupScript("com.fasha.threefingershot", enableService = true)
        assertTrue(script.contains("appops set com.fasha.threefingershot ACCESS_RESTRICTED_SETTINGS allow"))
        assertTrue(script.contains("pm grant com.fasha.threefingershot android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(script.contains("com.fasha.threefingershot/com.fasha.threefingershot.ThreeFingerAccessibilityService"))
        assertTrue(script.contains("settings put secure accessibility_enabled 1"))

        val noEnable = ShizukuScriptBuilder.buildDeveloperSetupScript("com.fasha.threefingershot", enableService = false)
        assertFalse(noEnable.contains("settings put secure enabled_accessibility_services"))
    }

    @Test
    fun mainActivity_neverAutoRequestsShizukuPermissionOrTrapsAccessibilityRow() {
        val mainSource = File("src/main/java/com/fasha/threefingershot/MainActivity.kt").readText()
        assertTrue(
            "Accessibility row must bypass Shizuku shortcut",
            mainSource.contains("rowSetupAccessibility.setOnClickListener { enableAccessibilityService(allowShizukuShortcut = false) }")
        )
        assertTrue(
            "MainActivity must open Android Accessibility Settings directly as fallback",
            mainSource.contains("AccessibilityHelper.openAccessibilitySettings(this)")
        )
        val autoSetupSection = mainSource.substringAfter("private fun maybeAutoSetupViaShizuku()").substringBefore("private fun triggerShizukuActivation")
        assertFalse(
            "maybeAutoSetupViaShizuku must never auto-launch Shizuku permission dialog on app open",
            autoSetupSection.contains("requestShizukuPermission")
        )
        val enableSection = mainSource.substringAfter("private fun enableAccessibilityService").substringBefore("private fun openAccessibilitySettingsFallback")
        assertFalse(
            "enableAccessibilityService must never hijack Enable into Shizuku permission prompt",
            enableSection.contains("triggerShizukuActivation")
        )
    }

    @Test
    fun instaPayPause_startsWatchdogAndAlarmBeforeStrippingSettingsAndSupportsZeroFgsRestore() {
        val serviceSource = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val pauseSection = serviceSource
            .substringAfter("private fun pauseForInstaPay")
            .substringBefore("fun resumeFromInstaPayDormant")
            .lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        val idxAlarm = pauseSection.indexOf("InstaPayWatchdogService.scheduleHeartbeatAlarm")
        val idxStartFgs = pauseSection.indexOf("startForegroundService(watchdogIntent)")
        val idxStrip = pauseSection.indexOf("AccessibilityHelper.setServiceEnabled")
        val idxDisableSelf = pauseSection.indexOf("disableSelf()")
        assertTrue("pauseForInstaPay must arm AlarmManager failsafe before stripping Settings.Secure", idxAlarm in 0 until idxStrip)
        assertTrue("pauseForInstaPay must call startForegroundService BEFORE stripping Settings.Secure", idxStartFgs in 0 until idxStrip)
        assertTrue("pauseForInstaPay must strip Settings.Secure before disableSelf()", idxStrip in 0 until idxDisableSelf)

        val watchdogSource = File("src/main/java/com/fasha/threefingershot/InstaPayWatchdogService.kt").readText()
        val receiverSection = watchdogSource.substringAfter("class WatchdogHeartbeatReceiver").substringBefore("class InstaPayWatchdogService")
        assertTrue(
            "WatchdogHeartbeatReceiver must directly restore Accessibility via Settings.Secure without needing FGS",
            receiverSection.contains("AccessibilityHelper.setServiceEnabled(appCtx, true")
        )
        assertTrue(
            "InstaPayWatchdogService must mark Bank Mode notification FOREGROUND_SERVICE_IMMEDIATE",
            watchdogSource.contains("FOREGROUND_SERVICE_IMMEDIATE")
        )
    }

    @Test
    fun serviceConnectedMarker_persistsCrossProcessAndZombieDetectionGuardsMainProcess() {
        val tempDir = Files.createTempDirectory("fasha_connected_marker_test").toFile()
        try {
            val mainCtx = FakeProcessContext(tempDir)
            val watchdogCtx = FakeProcessContext(tempDir)

            assertFalse(AccessibilityHelper.hasServiceConnectedMarker(watchdogCtx))
            assertEquals(0L, AccessibilityHelper.getServiceConnectedMarkerTime(watchdogCtx))

            AccessibilityHelper.setServiceConnectedMarker(mainCtx, true, wallTimeMs = 123456789L)
            assertTrue(AccessibilityHelper.hasServiceConnectedMarker(watchdogCtx))
            assertEquals(123456789L, AccessibilityHelper.getServiceConnectedMarkerTime(watchdogCtx))

            AccessibilityHelper.setServiceConnectedMarker(mainCtx, false)
            assertFalse(AccessibilityHelper.hasServiceConnectedMarker(watchdogCtx))
            assertEquals(0L, AccessibilityHelper.getServiceConnectedMarkerTime(watchdogCtx))
        } finally {
            tempDir.deleteRecursively()
        }

        val helperSource = File("src/main/java/com/fasha/threefingershot/AccessibilityHelper.kt").readText()
        val isBoundSection = helperSource
            .substringAfter("fun isServiceBound(")
            .substringBefore("fun scheduleSelfHealReset(")
        assertTrue(
            "isServiceBound must return false in :main when ThreeFingerAccessibilityService.instance is null",
            isBoundSection.contains("if (isMainProcess(context))")
        )

        val watchdogSource = File("src/main/java/com/fasha/threefingershot/InstaPayWatchdogService.kt").readText()
        assertTrue(
            "Watchdog restore must verify live :main connection timestamp",
            watchdogSource.contains("getServiceConnectedMarkerTime(applicationContext) >= restoreStartWall")
        )

        val serviceSource = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        assertTrue(
            "onUnbind must schedule zombie self-heal on unexpected OS detach",
            serviceSource.contains("AccessibilityHelper.scheduleSelfHealReset(appCtx")
        )
    }

    @Test
    fun dismissActiveCaptureEffect_clearsRefsAndListenersBeforeCancelingAnimator() {
        val serviceSource = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val dismissFn = serviceSource
            .substringAfter("private fun dismissActiveCaptureEffect()")
            .substringBefore("private fun computeFloatingPreviewMetrics")
        val idxClearAnim = dismissFn.indexOf("activeCaptureEffectAnimator = null")
        val idxClearView = dismissFn.indexOf("activeCaptureEffectView = null")
        val idxRemoveListeners = dismissFn.indexOf("removeAllListeners()")
        val idxCancel = dismissFn.indexOf(".cancel()")
        assertTrue("activeCaptureEffectAnimator must be nulled before cancel() to prevent StackOverflowError", idxClearAnim in 0 until idxCancel)
        assertTrue("activeCaptureEffectView must be nulled before cancel() to prevent re-entrant onAnimationCancel", idxClearView in 0 until idxCancel)
        assertTrue("Animator listeners must be detached before cancel()", idxRemoveListeners in 0 until idxCancel)
    }

    @Test
    fun instaPayWatchdog_declaresExactAlarmAndUsesDynamicLookbackForLongSessions() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml must declare SCHEDULE_EXACT_ALARM for timely InstaPay watchdog restore",
            manifest.contains("android.permission.SCHEDULE_EXACT_ALARM")
        )
        val script = ShizukuScriptBuilder.buildDeveloperSetupScript("com.fasha.threefingershot", enableService = true)
        assertTrue(
            "Shizuku script must allow SCHEDULE_EXACT_ALARM appop",
            script.contains("appops set com.fasha.threefingershot SCHEDULE_EXACT_ALARM allow")
        )
        val watchdogSource = File("src/main/java/com/fasha/threefingershot/InstaPayWatchdogService.kt").readText()
        val receiverSection = watchdogSource.substringAfter("class WatchdogHeartbeatReceiver").substringBefore("class InstaPayWatchdogService")
        assertTrue(
            "WatchdogHeartbeatReceiver must pass dynamic lookbackMs so >5min InstaPay sessions never restore prematurely",
            receiverSection.contains("lookbackMs = dynamicLookbackMs")
        )
    }

    @Test
    fun threeFingerTileService_healsZombieAccessibilityStateOnPullDown() {
        val tileSource = File("src/main/java/com/fasha/threefingershot/ThreeFingerTileService.kt").readText()
        val startListeningSection = tileSource
            .substringAfter("override fun onStartListening()")
            .substringBefore("override fun onStopListening()")
        assertTrue(
            "ThreeFingerTileService must call forceResetAndEnable when service is listed in Secure Settings but unbound",
            startListeningSection.contains("AccessibilityHelper.forceResetAndEnable(appCtx)")
        )
    }

    @Test
    fun instaPayRestore_neverInterruptsColdBindAndUsesSafeResetGapAndSelfHealsPoisonedConnection() {
        val helperSource = File("src/main/java/com/fasha/threefingershot/AccessibilityHelper.kt").readText()
        val resetFn = helperSource.substringAfter("fun forceResetAndEnable(")
        assertTrue(
            "forceResetAndEnable must wait >= 750ms between OFF and ON so Android 15/16 finishes unbind cleanly",
            resetFn.contains("appHandler.postDelayed(r, 750L)")
        )

        val serviceSource = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val onConnSection = serviceSource
            .substringAfter("override fun onServiceConnected()")
            .substringBefore("fun ensureLiveAfterAppForeground()")
        val idxMarker = onConnSection.indexOf("AccessibilityHelper.setServiceConnectedMarker(this, true)")
        val idxTranReg = onConnSection.indexOf("registerTranThreeFingerMonitor()")
        assertTrue(
            "onServiceConnected must write live marker BEFORE heavy monitor registration so watchdog never aborts cold bind",
            idxMarker in 0 until idxTranReg
        )
        assertTrue(
            "takeScreenshot.onFailure must self-heal when both takeScreenshot=INTERNAL_ERROR and performGlobalAction fail",
            serviceSource.contains("ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR") &&
                serviceSource.contains("lastPoisonedConnectionHealElapsedMs")
        )

        val watchdogSource = File("src/main/java/com/fasha/threefingershot/InstaPayWatchdogService.kt").readText()
        assertFalse(
            "InstaPayWatchdogService must not trigger premature OFF->ON reset at pollTick == 6 (~1.5s)",
            watchdogSource.contains("pollTick == 6")
        )
    }
}
