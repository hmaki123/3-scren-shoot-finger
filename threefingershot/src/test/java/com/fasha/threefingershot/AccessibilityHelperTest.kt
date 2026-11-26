package com.fasha.threefingershot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityHelperTest {

    @Test
    fun isInstaPayPackage_detectsKnownPackagesAndSubstrings() {
        assertTrue(AccessibilityHelper.isInstaPayPackage("com.egyptianbanks.instapay"))
        assertTrue(AccessibilityHelper.isInstaPayPackage("COM.EGYPTIANBANKS.INSTAPAY"))
        assertTrue(AccessibilityHelper.isInstaPayPackage("com.bank.instapay.helper"))
        assertTrue(AccessibilityHelper.isInstaPayPackage("org.egyptianbanks.wallet"))
    }

    @Test
    fun isInstaPayPackage_rejectsNullBlankAndUnrelatedPackages() {
        assertFalse(AccessibilityHelper.isInstaPayPackage(null))
        assertFalse(AccessibilityHelper.isInstaPayPackage(""))
        assertFalse(AccessibilityHelper.isInstaPayPackage("   "))
        assertFalse(AccessibilityHelper.isInstaPayPackage("com.instagram.android"))
        assertFalse(AccessibilityHelper.isInstaPayPackage("com.whatsapp"))
        assertFalse(AccessibilityHelper.isInstaPayPackage("com.android.settings"))
    }

    @Test
    fun isInstaPayLabel_detectsEnglishAndArabicVariants() {
        assertTrue(AccessibilityHelper.isInstaPayLabel("InstaPay"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("InstaPay Egypt"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("Opening Insta Pay"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("com.egyptianbanks.splash"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("\u0627\u0646\u0633\u062A\u0627\u0628\u0627\u064A"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("\u0625\u0646\u0633\u062A\u0627\u0628\u0627\u064A"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("\u0627\u0646\u0633\u062A\u0627 \u0628\u0627\u064A"))
        assertTrue(AccessibilityHelper.isInstaPayLabel("\u0625\u0646\u0633\u062A\u0627 \u0628\u0627\u064A"))
    }

    @Test
    fun isInstaPayLabel_neverFalselyMatchesInstagramOrUnrelatedLabels() {
        assertFalse(AccessibilityHelper.isInstaPayLabel(null))
        assertFalse(AccessibilityHelper.isInstaPayLabel(""))
        assertFalse(AccessibilityHelper.isInstaPayLabel("Instagram"))
        assertFalse(AccessibilityHelper.isInstaPayLabel("Instagram Lite"))
        assertFalse(AccessibilityHelper.isInstaPayLabel("\u0627\u0646\u0633\u062A\u062C\u0631\u0627\u0645"))
        assertFalse(AccessibilityHelper.isInstaPayLabel("\u0627\u0646\u0633\u062A\u063A\u0631\u0627\u0645"))
        assertFalse(AccessibilityHelper.isInstaPayLabel("Insta Pay - Instagram Story"))
        assertFalse(AccessibilityHelper.isInstaPayLabel("WhatsApp"))
    }

    @Test
    fun isLaunchSplashOrTriggerLabel_blocksNotificationsAndLongStrings() {
        assertTrue(
            AccessibilityHelper.isLaunchSplashOrTriggerLabel(
                pkg = "com.transsion.launcher3",
                cls = "com.android.launcher3.Launcher",
                label = "InstaPay"
            )
        )
        assertTrue(
            AccessibilityHelper.isLaunchSplashOrTriggerLabel(
                pkg = "android",
                cls = "SplashScreenStartingWindow",
                label = "InstaPay Egypt"
            )
        )
        assertFalse(
            AccessibilityHelper.isLaunchSplashOrTriggerLabel(
                pkg = "com.android.systemui",
                cls = "com.android.systemui.shade.NotificationShadeWindowView",
                label = "InstaPay"
            )
        )
        assertFalse(
            AccessibilityHelper.isLaunchSplashOrTriggerLabel(
                pkg = "com.transsion.launcher3",
                cls = "SomeDialog",
                label = "Transfer 500 EGP received on InstaPay account ending 1234"
            )
        )
        assertFalse(
            AccessibilityHelper.isLaunchSplashOrTriggerLabel(
                pkg = "android",
                cls = "com.android.server.am.AppErrorDialog",
                label = "InstaPay has stopped"
            )
        )
    }

    @Test
    fun isOverlayOrTransientEvent_neverTreatsMainActivityOrAccessibilitySettingsAsOverlay() {
        assertFalse(
            AccessibilityHelper.isOverlayOrTransientEvent(
                pkg = "com.fasha.threefingershot",
                cls = "com.fasha.threefingershot.MainActivity"
            )
        )
        assertFalse(
            AccessibilityHelper.isOverlayOrTransientEvent(
                pkg = "com.android.settings",
                cls = "com.android.settings.SubSettings"
            )
        )
        assertFalse(
            AccessibilityHelper.isOverlayOrTransientEvent(
                pkg = "com.android.settings",
                cls = "com.android.settings.accessibility.AccessibilityDialogActivity"
            )
        )
        assertTrue(
            AccessibilityHelper.isOverlayOrTransientEvent(
                pkg = "com.android.systemui",
                cls = "com.android.systemui.biometrics.AuthContainerView"
            )
        )
        assertTrue(
            AccessibilityHelper.isOverlayOrTransientEvent(
                pkg = "com.android.settings",
                cls = "com.android.settings.password.ConfirmDeviceCredentialActivity"
            )
        )
    }

    @Test
    fun isInstaPayForegroundFromEvents_handlesActiveBiometricExitRecentsSwipeAndMainActivitySwitch() {
        val own = "com.fasha.threefingershot"
        val insta = "com.egyptianbanks.instapay"

        // 1. Actively open in InstaPay -> true
        assertTrue(
            AccessibilityHelper.isInstaPayForegroundFromEvents(
                events = listOf(
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_000L)
                ),
                ownPackageName = own,
                nowMs = 15_000L
            )
        )

        // 2. Biometric prompt over InstaPay -> still true
        assertTrue(
            AccessibilityHelper.isInstaPayForegroundFromEvents(
                events = listOf(
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_000L),
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_PAUSED, 12_000L),
                    AccessibilityHelper.UsageEventSnapshot("com.android.systemui", "BiometricPrompt", AccessibilityHelper.USAGE_EVENT_RESUMED, 12_050L)
                ),
                ownPackageName = own,
                nowMs = 18_000L
            )
        )

        // 3. User switched directly from InstaPay to 3-Finger Shot MainActivity -> false (must NOT self-disable!)
        assertFalse(
            AccessibilityHelper.isInstaPayForegroundFromEvents(
                events = listOf(
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_000L),
                    AccessibilityHelper.UsageEventSnapshot(own, "$own.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 15_000L)
                ),
                ownPackageName = own,
                nowMs = 15_500L
            )
        )

        // 4. User opened Accessibility Settings to re-enable service -> false
        assertFalse(
            AccessibilityHelper.isInstaPayForegroundFromEvents(
                events = listOf(
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_000L),
                    AccessibilityHelper.UsageEventSnapshot("com.android.settings", "com.android.settings.SubSettings", AccessibilityHelper.USAGE_EVENT_RESUMED, 14_000L)
                ),
                ownPackageName = own,
                nowMs = 14_500L
            )
        )

        // 5. User swiped InstaPay away from Recents (no ACTIVITY_STOPPED emitted, only ACTIVITY_PAUSED >1.5s ago) -> false
        assertFalse(
            AccessibilityHelper.isInstaPayForegroundFromEvents(
                events = listOf(
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.SplashActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_000L),
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_500L),
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_PAUSED, 20_000L)
                ),
                ownPackageName = own,
                nowMs = 22_000L
            )
        )

        // 6. Stale SplashActivity count left unbalanced when user returned to Launcher/WhatsApp -> false
        assertFalse(
            AccessibilityHelper.isInstaPayForegroundFromEvents(
                events = listOf(
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.SplashActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_000L),
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 10_500L),
                    AccessibilityHelper.UsageEventSnapshot(insta, "$insta.MainActivity", AccessibilityHelper.USAGE_EVENT_STOPPED, 20_000L),
                    AccessibilityHelper.UsageEventSnapshot("com.whatsapp", "com.whatsapp.HomeActivity", AccessibilityHelper.USAGE_EVENT_RESUMED, 23_000L)
                ),
                ownPackageName = own,
                nowMs = 24_000L
            )
        )
    }
}

