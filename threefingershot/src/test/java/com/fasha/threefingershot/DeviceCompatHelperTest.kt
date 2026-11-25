package com.fasha.threefingershot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCompatHelperTest {

    @Test
    fun isTranssionDevice_detectsOnlyTranssionBrands() {
        assertTrue(DeviceCompatHelper.isTranssionDevice(manufacturer = "INFINIX MOBILITY LIMITED", brand = "Infinix"))
        assertTrue(DeviceCompatHelper.isTranssionDevice(manufacturer = "TECNO MOBILE LIMITED", brand = "TECNO"))
        assertTrue(DeviceCompatHelper.isTranssionDevice(manufacturer = "itel", brand = "itel"))
        assertTrue(DeviceCompatHelper.isTranssionDevice(manufacturer = "Transsion", brand = "generic"))

        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "samsung", brand = "samsung"))
        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "Google", brand = "google"))
        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "Xiaomi", brand = "Redmi"))
        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "OnePlus", brand = "OnePlus"))
        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "OPPO", brand = "realme"))
        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "vivo", brand = "iQOO"))
        assertFalse(DeviceCompatHelper.isTranssionDevice(manufacturer = "motorola", brand = "motorola"))
    }

    @Test
    fun isInCallPackage_recognizesMajorAndroidDialersAndRejectsUnrelatedApps() {
        val supportedDialers = listOf(
            "com.sh.smart.caller",
            "com.google.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.dialer",
            "com.oplus.dialer",
            "com.coloros.incallui",
            "com.oneplus.dialer",
            "com.huawei.contacts",
            "com.android.server.telecom",
            "com.vendor.custom.dialer"
        )
        for (pkg in supportedDialers) {
            assertTrue("Expected dialer package $pkg to be recognized", DeviceCompatHelper.isInCallPackage(pkg))
        }

        val unrelatedApps = listOf(
            null,
            "",
            "com.whatsapp",
            "com.android.chrome",
            "com.egyptianbanks.instapay",
            "com.instagram.android",
            "com.fasha.threefingershot"
        )
        for (pkg in unrelatedApps) {
            assertFalse("Expected non-dialer package $pkg to be rejected", DeviceCompatHelper.isInCallPackage(pkg))
        }
    }

    @Test
    fun incallRecordButtonIds_coverAllMajorOemsAndKeepGenericSlotsLabelVerified() {
        val ids = DeviceCompatHelper.INCALL_RECORD_BUTTON_IDS
        assertTrue(ids.all { it.contains(":id/") })
        assertTrue(ids.any { it.startsWith("com.sh.smart.caller:") })
        assertTrue(ids.any { it.startsWith("com.google.android.dialer:") })
        assertTrue(ids.any { it.startsWith("com.samsung.android.incallui:") })
        assertTrue(ids.any { it.startsWith("com.android.incallui:") })
        assertTrue(ids.any { it.startsWith("com.oplus.dialer:") })
        // Generic slot buttons must live in the label-verified slot list, never clicked blindly
        assertFalse(ids.contains("com.google.android.dialer:id/incall_fourth_button"))
        assertTrue(DeviceCompatHelper.INCALL_LABEL_VERIFIED_SLOT_IDS.contains("com.google.android.dialer:id/incall_fourth_button"))
    }
}
