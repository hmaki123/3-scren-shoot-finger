package com.fasha.threefingershot

import android.app.usage.UsageEvents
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

        override fun getExternalFilesDir(type: String?): File {
            val dir = if (type.isNullOrBlank()) sharedFilesDir else File(sharedFilesDir, "ext_$type")
            dir.mkdirs()
            return dir
        }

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
        assertEquals("Missing Arabic translations for keys: $missingInArabic", emptySet<String>(), missingInArabic)
    }

    @Test
    fun proguardRules_keepSmartLensActivityAndOverlayView() {
        val proguardFile = File("proguard-rules.pro")
        assertTrue("proguard-rules.pro should exist", proguardFile.exists())
        val content = proguardFile.readText()
        assertTrue(content.contains("com.fasha.threefingershot.screenlens.SmartLensActivity"))
        assertTrue(content.contains("com.fasha.threefingershot.screenlens.ScreenLensOverlayView"))
        assertTrue(content.contains("com.fasha.threefingershot.GestureBridgeAccessibilityService"))
    }

    @Test
    fun accessibilityConfig_keepsIdleTouchPipelineZeroOverhead() {
        val mainCfg = File("src/main/res/xml/accessibility_service_config.xml")
        val bridgeCfg = File("src/main/res/xml/gesture_bridge_service_config.xml")
        assertTrue("Main accessibility config should exist", mainCfg.exists())
        assertTrue("On-demand gesture bridge config should exist", bridgeCfg.exists())
        val mainText = mainCfg.readText()
        assertTrue("Main service must keep canPerformGestures=false to avoid permanent MotionEventInjector", mainText.contains("""android:canPerformGestures="false""""))
        assertFalse("Main service must not permanently declare flagReportViewIds when idle", mainText.contains("flagReportViewIds"))
        assertTrue("Gesture bridge must declare canPerformGestures=true", bridgeCfg.readText().contains("""android:canPerformGestures="true""""))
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
    fun threeFingerPreferences_persistsAndCyclesLiveSettingsCleanly() {
        val tempDir = Files.createTempDirectory("fasha_prefs_test").toFile()
        try {
            val ctx = FakeProcessContext(tempDir)
            ThreeFingerPreferences.reloadFromDisk(ctx)
            assertTrue(ThreeFingerPreferences.smartLensSwipeUpEnabled)
            assertFalse(ThreeFingerPreferences.volumeShortcutEnabled)
            assertFalse(ThreeFingerPreferences.secretCameraEnabled)
            assertFalse(ThreeFingerPreferences.secretVibrationQuiet)
            assertEquals(4000L, ThreeFingerPreferences.previewDurationMs)

            ThreeFingerPreferences.setSecretCameraEnabled(ctx, true)
            ThreeFingerPreferences.setSecretVibrationQuiet(ctx, true)
            assertEquals(6000L, ThreeFingerPreferences.cyclePreviewDurationMs(ctx))
            assertEquals(2000L, ThreeFingerPreferences.cyclePreviewDurationMs(ctx))
            assertEquals(4000L, ThreeFingerPreferences.cyclePreviewDurationMs(ctx))

            assertTrue(ThreeFingerPreferences.secretCameraEnabled)
            assertTrue(ThreeFingerPreferences.secretVibrationQuiet)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun amsStabilityAndSafetyContracts_preventDoubleBindPoisoningAndDataLoss() {
        val tempDir = Files.createTempDirectory("fasha_marker_test").toFile()
        try {
            val mainCtx = FakeProcessContext(tempDir)
            val watchdogCtx = FakeProcessContext(tempDir)
            assertFalse(AccessibilityHelper.hasServiceConnectedMarker(watchdogCtx))
            AccessibilityHelper.setServiceConnectedMarker(mainCtx, true, wallTimeMs = 999_999L)
            assertTrue(AccessibilityHelper.hasServiceConnectedMarker(watchdogCtx))
            assertEquals(999_999L, AccessibilityHelper.getServiceConnectedMarkerTime(watchdogCtx))
            AccessibilityHelper.setServiceConnectedMarker(mainCtx, false)
            assertFalse(AccessibilityHelper.hasServiceConnectedMarker(watchdogCtx))
        } finally {
            tempDir.deleteRecursively()
        }

        val helperSrc = File("src/main/java/com/fasha/threefingershot/AccessibilityHelper.kt").readText()
        assertTrue(helperSrc.contains("appHandler.postDelayed(r, 750L)"))
        assertTrue(helperSrc.contains("withSecureSettingsLock"))

        val watchdogSrc = File("src/main/java/com/fasha/threefingershot/InstaPayWatchdogService.kt").readText()
        assertFalse("Watchdog must not keep Audio HAL awake with silent AudioTrack", watchdogSrc.contains("AudioTrack"))
        assertTrue(watchdogSrc.contains("getServiceConnectedMarkerTime(applicationContext) >= restoreStartWall"))

        val cropSrc = File("src/main/java/com/fasha/threefingershot/CropScreenshotActivity.kt").readText()
        val copyBlock = cropSrc.substringAfter("Prune old clipboard cache ONLY").substringBefore("btnSave.setOnClickListener")
        assertFalse("Copy button must never delete original screenshot from Gallery", copyBlock.contains("contentResolver.delete"))

        // Dedicated silent specialUse FGS keep-alive contract (keeps :main at oom_adj=200 on XOS while keeping AccessibilityService decoupled)
        val svcSrc = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val keepAliveFn = svcSrc.substringAfter("private fun startAccessibilityKeepAliveForeground()").substringBefore("private fun stopAccessibilityKeepAliveForeground()")
        assertFalse("AccessibilityService must NEVER call startForeground() directly (delegate to ThreeFingerKeepAliveService)", keepAliveFn.contains("startForeground("))
        assertTrue("startAccessibilityKeepAliveForeground must delegate to ThreeFingerKeepAliveService.start(this)", keepAliveFn.contains("ThreeFingerKeepAliveService.start(this)"))
        val fgsSrc = File("src/main/java/com/fasha/threefingershot/ThreeFingerKeepAliveService.kt").readText()
        assertTrue("KeepAlive FGS must use FOREGROUND_SERVICE_TYPE_SPECIAL_USE", fgsSrc.contains("FOREGROUND_SERVICE_TYPE_SPECIAL_USE"))
        assertTrue("KeepAlive FGS must use silent IMPORTANCE_MIN channel", fgsSrc.contains("IMPORTANCE_MIN"))
        assertTrue("KeepAlive FGS must stay secret on lockscreen", fgsSrc.contains("VISIBILITY_SECRET"))
        assertTrue("KeepAlive FGS must abort immediately during InstaPay Bank Mode", fgsSrc.contains("isWatchdogActive") && fgsSrc.contains("isInstaPayRecentlyInForeground"))
        val confirmFn = svcSrc.substringAfter("private fun autoConfirmSmartCallerDialog(").substringBefore("private fun startCallEndWatcher()")
        assertTrue("autoConfirmSmartCallerDialog must hard-guard on userRequestedRecordTime", confirmFn.contains("userRequestedRecordTime == 0L"))

        // Prevent StackOverflowError from re-entrant onAnimationCancel -> dismissActiveCaptureEffect()
        val dismissEffectFn = svcSrc.substringAfter("private fun dismissActiveCaptureEffect()").substringBefore("private fun computeFloatingPreviewMetrics(")
        val nullAnimIdx = dismissEffectFn.indexOf("activeCaptureEffectAnimator = null")
        val nullViewIdx = dismissEffectFn.indexOf("activeCaptureEffectView = null")
        val cancelIdx = dismissEffectFn.indexOf(".cancel()")
        assertTrue("Must clear activeCaptureEffectAnimator before cancel()", nullAnimIdx in 0 until cancelIdx)
        assertTrue("Must clear activeCaptureEffectView before cancel()", nullViewIdx in 0 until cancelIdx)
        assertTrue("Must remove listeners before cancel()", dismissEffectFn.contains("removeAllListeners()"))
    }

    @Test
    fun screenTranslationEngine_preservesAllPunctuationAndWrappersFaithfully() {
        assertEquals("(مهم)", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("(Important)", "مهم"))
        assertEquals("[جديد]", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("[New]", "جديد"))
        assertEquals("\"مرحباً\"", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("\"Hello\"", "مرحباً"))
        assertEquals("هل أنت متأكد؟!", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("Are you sure?!", "هل أنت متأكد"))
        assertEquals("الإعدادات:", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("Settings:", "الإعدادات"))
        assertEquals("تم الحفظ.", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("Saved.", "تم الحفظ"))
        assertEquals("تحميل…", com.fasha.threefingershot.screenlens.ScreenTranslationEngine.restoreTrailingPunctuation("Loading...", "تحميل"))
    }

    @Test
    fun instaPayUsageTracking_recoversAfterCrashedSplashAndEnforcesWatchdogContracts() {
        val selfPkg = "com.fasha.threefingershot"
        val instaPkg = "com.egyptianbanks.instapay"

        // Case 1: SplashActivity crashes (OOM) with no ACTIVITY_STOPPED, followed by Launcher resume.
        // activeInstaCounts must clear on real non-overlay app switch so ThreeFingerShot doesn't lock out.
        val crashedThenHome = listOf(
            AccessibilityHelper.UsageEventRecord(
                instaPkg,
                "$instaPkg.SplashActivity",
                UsageEvents.Event.ACTIVITY_RESUMED,
                1000L
            ),
            AccessibilityHelper.UsageEventRecord(
                "com.transsion.XOSLauncher",
                "com.transsion.XOSLauncher.Launcher",
                UsageEvents.Event.ACTIVITY_RESUMED,
                2000L
            )
        )
        assertFalse(AccessibilityHelper.computeInstaPayForegroundFromEvents(crashedThenHome, selfPkg))

        // Case 2: Biometric / system overlay above active InstaPay must keep paused state intact.
        val biometricOverlay = listOf(
            AccessibilityHelper.UsageEventRecord(
                instaPkg,
                "$instaPkg.MainActivity",
                UsageEvents.Event.ACTIVITY_RESUMED,
                1000L
            ),
            AccessibilityHelper.UsageEventRecord(
                "com.android.systemui",
                "com.android.systemui.biometrics.AuthDialog",
                UsageEvents.Event.ACTIVITY_RESUMED,
                1500L
            )
        )
        assertTrue(AccessibilityHelper.computeInstaPayForegroundFromEvents(biometricOverlay, selfPkg))

        // Contract 1: pauseForInstaPay must launch InstaPayWatchdogService FGS BEFORE disableSelf().
        val svcSrc = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val pauseFn = svcSrc.substringAfter("private fun pauseForInstaPay(")
            .substringBefore("fun resumeFromInstaPayDormant()")
        val fgsIdx = pauseFn.indexOf("startForegroundService(watchIntent)")
        val disableSelfIdx = pauseFn.indexOf("disableSelf()")
        assertTrue("pauseForInstaPay must start watchdog FGS before disableSelf()", fgsIdx in 0 until disableSelfIdx)

        // Contract 2: Heartbeat & keep-alive must guard against fresh-bind races & missing Settings updates.
        val helperSrc = File("src/main/java/com/fasha/threefingershot/AccessibilityHelper.kt").readText()
        assertTrue(helperSrc.contains("isResetPending()"))
        assertTrue(helperSrc.contains("ageMs in 0L..4_500L"))
        assertTrue(helperSrc.contains("runningAppProcesses"))
        val pidFn = helperSrc.substringAfter("private fun isProcessPidAlive(")
            .substringBefore("fun hasServiceConnectedMarker(")
        assertFalse(pidFn.contains("File(\"/proc"))

        val keepAliveSrc = File("src/main/java/com/fasha/threefingershot/ServiceKeepAliveGuard.kt").readText()
        assertTrue(keepAliveSrc.contains("AccessibilityHelper.isResetPending()"))

        // Contract 3: Shot #1 warmup must schedule offscreen codecs/sound, shader surface, and SurfaceFlinger
        // without retaining idle views, and defer speculative software readback past Frame 0.
        val prewarmFn = svcSrc.substringAfter("private fun prewarmScreenshotPipeline()")
            .substringBefore("private fun warmTakeScreenshotPipelineOnce()")
        assertTrue(prewarmFn.contains("warmGraphicsAndCodecOffscreen()"))
        assertTrue(prewarmFn.contains("warmWindowManagerSurfaceOnce()"))
        assertTrue(prewarmFn.contains("warmTakeScreenshotPipelineOnce()"))
        assertTrue(svcSrc.contains("claimSoftwareConversion()"))

        // Contract 4: Watchdog checkRunnable, pollRunnable, and WatchdogHeartbeatReceiver must check
        // InstaPay exit BEFORE pausing on !isInteractive, and recover across >90s freezes.
        val watchdogSrc = File("src/main/java/com/fasha/threefingershot/InstaPayWatchdogService.kt").readText()
        val heartbeatCls = watchdogSrc.substringAfter("class WatchdogHeartbeatReceiver")
            .substringBefore("class InstaPayWatchdogJobService")
        assertTrue(heartbeatCls.indexOf("isInstaPayRecentlyInForeground") in 0 until heartbeatCls.indexOf("if (!isInteractive)"))
        val checkBlock = watchdogSrc.substringAfter("private val checkRunnable")
            .substringBefore("private fun ensurePoller()")
        assertTrue(checkBlock.indexOf("isInstaPayStillActive()") in 0 until checkBlock.indexOf("if (!isInteractive)"))
        assertTrue(watchdogSrc.contains("Full-session UsageEvents fallback confirmed InstaPay exited"))

        // Contract 5: SmartCaller disclaimer watcher supports extended Arabic dialer dialog confirm flow
        val watcherFn = svcSrc.substringAfter("private fun startSmartCallerDialogWatcher(")
            .substringBefore("private fun scheduleRecordRetry(")
        assertTrue(watcherFn.contains("maxChecks = 36"))
        val confirmFn = svcSrc.substringAfter("private fun autoConfirmSmartCallerDialog(")
            .substringBefore("private fun startCallEndWatcher()")
        assertTrue(confirmFn.contains("\"حسنا\"") && confirmFn.contains("\"متابعة\""))

        // Contract 6: Sibling BankGuard enter/exit bridge coordinates zero-latency disable & exit wakeup
        assertTrue(pauseFn.contains("ACTION_SIBLING_INSTAPAY_ENTER"))
        assertTrue(watchdogSrc.contains("ACTION_SIBLING_INSTAPAY_EXIT"))
    }

    @Test
    fun secretCameraStorageAndSavePreferences_persistPrivateVaultAndCustomFolderSafely() {
        val tempDir = Files.createTempDirectory("fasha_secret_storage_test").toFile()
        try {
            val settingsCtx = FakeProcessContext(tempDir)
            val serviceCtx = FakeProcessContext(tempDir)

            ThreeFingerPreferences.reloadFromDisk(settingsCtx)
            assertEquals(ThreeFingerPreferences.SAVE_MODE_PRIVATE, ThreeFingerPreferences.secretCameraSaveMode)
            assertEquals("", ThreeFingerPreferences.secretCameraTreeUri)

            // Cross-process save-mode sync: :settings chooses custom folder, :main reloads from disk
            val fakeTree = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMyPrivateClips"
            ThreeFingerPreferences.setSecretCameraCustomFolder(settingsCtx, fakeTree, "Documents/MyPrivateClips")
            ThreeFingerPreferences.reloadFromDisk(serviceCtx)
            assertEquals(ThreeFingerPreferences.SAVE_MODE_CUSTOM, ThreeFingerPreferences.secretCameraSaveMode)
            assertEquals(fakeTree, ThreeFingerPreferences.secretCameraTreeUri)
            assertEquals("Documents/MyPrivateClips", ThreeFingerPreferences.secretCameraFolderLabel)

            // Switching to Gallery & back to Private persists cleanly
            ThreeFingerPreferences.setSecretCameraSaveMode(settingsCtx, ThreeFingerPreferences.SAVE_MODE_GALLERY)
            ThreeFingerPreferences.reloadFromDisk(serviceCtx)
            assertEquals(ThreeFingerPreferences.SAVE_MODE_GALLERY, ThreeFingerPreferences.secretCameraSaveMode)

            ThreeFingerPreferences.setSecretCameraSaveMode(settingsCtx, ThreeFingerPreferences.SAVE_MODE_PRIVATE)
            ThreeFingerPreferences.reloadFromDisk(serviceCtx)
            assertEquals(ThreeFingerPreferences.SAVE_MODE_PRIVATE, ThreeFingerPreferences.secretCameraSaveMode)

            // Private Vault must create `.nomedia` sentinel and keep moved clips sorted newest-first
            val vaultDir = SecretVideoStorage.getPrivateVaultDir(serviceCtx)
            assertTrue("Private vault directory must exist", vaultDir.exists() && vaultDir.isDirectory)
            assertTrue(".nomedia sentinel must exist inside PrivateVault", File(vaultDir, ".nomedia").exists())

            val tmpClip = File(tempDir, "VID_SECRET_temp.mp4").apply {
                writeBytes(ByteArray(4096) { 0x42 })
            }
            val saved = SecretVideoStorage.moveToPrivateVault(serviceCtx, tmpClip, "VID_Secret_test_clip.mp4")
            assertTrue("Clip should move cleanly into PrivateVault", saved != null && saved.exists())
            assertFalse("Temp source file should be removed after move", tmpClip.exists())
            val listed = SecretVideoStorage.listPrivateVideos(serviceCtx)
            assertEquals(1, listed.size)
            assertEquals("VID_Secret_test_clip.mp4", listed.first().name)

            // Contract checks: SecretCameraService delegates saves to SecretVideoStorage and
            // ThreeFingerAccessibilityService distinguishes silent screen-off interceptors from real music
            val camSrc = File("src/main/java/com/fasha/threefingershot/SecretCameraService.kt").readText()
            assertTrue("SecretCameraService must route exports via SecretVideoStorage", camSrc.contains("SecretVideoStorage.saveRecordedFile"))
            val svcSrc = File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
            assertTrue("ThreeFingerAccessibilityService must distinguish silent screen-off listeners from real music", svcSrc.contains("isRealExternalMusicBlockingSecretCamera"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
