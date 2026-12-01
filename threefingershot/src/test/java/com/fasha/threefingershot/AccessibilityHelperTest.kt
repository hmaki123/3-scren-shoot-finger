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
}

