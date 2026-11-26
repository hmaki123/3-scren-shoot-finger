package com.fasha.threefingershot

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CrashDiagnosticsHelperTest {

    private class FakeAppContext(
        private val filesRoot: File
    ) : ContextWrapper(null) {
        private val prefs = mutableMapOf<String, InMemoryPrefs>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesRoot
        override fun getPackageName(): String = "com.fasha.threefingershot"
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            return prefs.getOrPut(name) { InMemoryPrefs() }
        }
    }

    private class InMemoryPrefs : SharedPreferences {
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
    fun formatAndParseCrashRecord_preservesTimestampSummaryAndCauseChain() {
        val ts = 1_750_000_000_000L
        val rootCause = OutOfMemoryError("Failed to allocate bitmap")
        val topError = IllegalStateException("Software rendering doesn't support hardware bitmaps", rootCause)

        val formatted = CrashDiagnosticsHelper.formatCrashRecord(
            timestampMs = ts,
            processName = "com.fasha.threefingershot",
            threadName = "main",
            throwable = topError
        )
        val parsed = CrashDiagnosticsHelper.parseCrashRecord(formatted)

        assertNotNull(parsed)
        assertEquals(ts, parsed!!.timestampMs)
        assertEquals("IllegalStateException: Software rendering doesn't support hardware bitmaps", parsed.summary)
        assertTrue(parsed.details.contains("PROCESS=com.fasha.threefingershot"))
        assertTrue(parsed.details.contains("THREAD=main"))
        assertTrue(parsed.details.contains("Caused by: java.lang.OutOfMemoryError: Failed to allocate bitmap"))
    }

    @Test
    fun parseCrashRecord_rejectsBlankAndMalformedInput() {
        assertNull(CrashDiagnosticsHelper.parseCrashRecord(""))
        assertNull(CrashDiagnosticsHelper.parseCrashRecord("SUMMARY=Missing timestamp"))
        assertNull(CrashDiagnosticsHelper.parseCrashRecord("TS=not-a-number\nSUMMARY=Bad"))
    }

    @Test
    fun isReportableExitReason_onlyAcceptsCrashNativeCrashAndAnr() {
        assertTrue(CrashDiagnosticsHelper.isReportableExitReason(CrashDiagnosticsHelper.EXIT_REASON_CRASH))
        assertTrue(CrashDiagnosticsHelper.isReportableExitReason(CrashDiagnosticsHelper.EXIT_REASON_CRASH_NATIVE))
        assertTrue(CrashDiagnosticsHelper.isReportableExitReason(CrashDiagnosticsHelper.EXIT_REASON_ANR))

        assertEquals("CRASH", CrashDiagnosticsHelper.exitReasonLabel(CrashDiagnosticsHelper.EXIT_REASON_CRASH))
        assertEquals("NATIVE_CRASH", CrashDiagnosticsHelper.exitReasonLabel(CrashDiagnosticsHelper.EXIT_REASON_CRASH_NATIVE))
        assertEquals("ANR", CrashDiagnosticsHelper.exitReasonLabel(CrashDiagnosticsHelper.EXIT_REASON_ANR))

        // Normal exit, LMK, user-requested stop, package update, etc. must NOT spam the user
        assertFalse(CrashDiagnosticsHelper.isReportableExitReason(0))
        assertFalse(CrashDiagnosticsHelper.isReportableExitReason(1))
        assertFalse(CrashDiagnosticsHelper.isReportableExitReason(2))
        assertFalse(CrashDiagnosticsHelper.isReportableExitReason(3))
        assertFalse(CrashDiagnosticsHelper.isReportableExitReason(10))
        assertFalse(CrashDiagnosticsHelper.isReportableExitReason(13))
    }

    @Test
    fun shouldSurfaceReport_respectsDismissalAndSevenDayExpiry() {
        val now = 2_000_000_000_000L
        assertTrue(CrashDiagnosticsHelper.shouldSurfaceReport(now - 5_000L, 0L, now))
        assertFalse(CrashDiagnosticsHelper.shouldSurfaceReport(now - 5_000L, now - 5_000L, now))
        assertFalse(CrashDiagnosticsHelper.shouldSurfaceReport(now - 10_000L, now - 5_000L, now))
        assertTrue(CrashDiagnosticsHelper.shouldSurfaceReport(now - 1_000L, now - 5_000L, now))
        assertFalse(
            CrashDiagnosticsHelper.shouldSurfaceReport(
                now - CrashDiagnosticsHelper.MAX_REPORT_AGE_MS - 1L,
                0L,
                now
            )
        )
        assertFalse(CrashDiagnosticsHelper.shouldSurfaceReport(0L, 0L, now))
    }

    @Test
    fun getUnacknowledgedReportAndDismiss_lifecycleWorksEndToEnd() {
        val tempDir = Files.createTempDirectory("fasha_crash_diag_test").toFile()
        try {
            val ctx = FakeAppContext(tempDir)
            assertNull(CrashDiagnosticsHelper.getUnacknowledgedReport(ctx))

            val ts1 = System.currentTimeMillis() - 2_000L
            val record1 = CrashDiagnosticsHelper.formatCrashRecord(
                timestampMs = ts1,
                processName = "com.fasha.threefingershot",
                threadName = "FashaFastShot",
                throwable = RuntimeException("HardwareBuffer closed")
            )
            val crashFile = File(tempDir, "last_crash.txt")
            crashFile.writeText(record1, Charsets.UTF_8)

            val report1 = CrashDiagnosticsHelper.getUnacknowledgedReport(ctx)
            assertNotNull(report1)
            assertEquals(ts1, report1!!.timestampMs)
            assertEquals("RuntimeException: HardwareBuffer closed", report1.summary)
            assertTrue(report1.details.contains("3-Finger Shot #"))

            // Dismissing must clear the file and suppress re-surfacing
            CrashDiagnosticsHelper.dismissReport(ctx, report1.timestampMs)
            assertFalse(crashFile.exists())
            assertNull(CrashDiagnosticsHelper.getUnacknowledgedReport(ctx))

            // A newer crash after dismissal must surface again
            val ts2 = ts1 + 1_000L
            crashFile.writeText(
                CrashDiagnosticsHelper.formatCrashRecord(
                    timestampMs = ts2,
                    processName = "com.fasha.threefingershot",
                    threadName = "main",
                    throwable = IllegalStateException("Overlay failed")
                ),
                Charsets.UTF_8
            )
            val report2 = CrashDiagnosticsHelper.getUnacknowledgedReport(ctx)
            assertNotNull(report2)
            assertEquals(ts2, report2!!.timestampMs)
            assertEquals("IllegalStateException: Overlay failed", report2.summary)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
