package com.fasha.threefingershot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuSetupHelperTest {

    @Test
    fun buildDeveloperSetupScript_allowsRestrictedSettingsBeforeEnablingAccessibility() {
        val script = ShizukuSetupHelper.buildDeveloperSetupScript(
            pkgName = "com.fasha.threefingershot",
            enableService = true
        )
        val restrictedIdx = script.indexOf("appops set com.fasha.threefingershot ACCESS_RESTRICTED_SETTINGS allow")
        val enableAccIdx = script.indexOf("settings put secure enabled_accessibility_services")
        assertTrue("Script must allow ACCESS_RESTRICTED_SETTINGS", restrictedIdx >= 0)
        assertTrue("Script must enable accessibility service", enableAccIdx >= 0)
        assertTrue(
            "ACCESS_RESTRICTED_SETTINGS must run before enabling accessibility service",
            restrictedIdx < enableAccIdx
        )
    }

    @Test
    fun buildDeveloperSetupScript_succeedsIfEitherWriteSecureOrAccessibilitySucceeds() {
        val script = ShizukuSetupHelper.buildDeveloperSetupScript(
            pkgName = "com.fasha.threefingershot",
            enableService = true
        )
        assertTrue(script.contains("EXIT_SECURE=\$?"))
        assertTrue(script.contains("EXIT_ACC=0"))
        assertTrue(
            script.contains("if [ \"\$EXIT_SECURE\" -eq 0 ] || [ \"\$EXIT_ACC\" -eq 0 ]; then exit 0; else exit 1; fi")
        )
    }

    @Test
    fun buildDeveloperSetupScript_omitsAccessibilityPutWhenDisabled() {
        val script = ShizukuSetupHelper.buildDeveloperSetupScript(
            pkgName = "com.fasha.threefingershot",
            enableService = false
        )
        assertFalse(script.contains("settings put secure enabled_accessibility_services"))
        assertTrue(script.contains("pm grant com.fasha.threefingershot android.permission.WRITE_SECURE_SETTINGS"))
    }
}
