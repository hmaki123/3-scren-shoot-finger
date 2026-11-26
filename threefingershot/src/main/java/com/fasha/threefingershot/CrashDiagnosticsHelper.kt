package com.fasha.threefingershot

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-overhead crash & abnormal-exit diagnostics recorder.
 *
 * - Installs a process-wide UncaughtExceptionHandler in [ThreeFingerApplication] covering
 *   `:main`, `:watchdog`, `:lens`, and `:recorder`.
 * - On Android 11+ (API 30+), also reads [ActivityManager.getHistoricalProcessExitReasons]
 *   for genuine crash / native crash / ANR exits so even native or system-forced crashes
 *   (like ForegroundServiceDidNotStartInTimeException) are captured without needing ADB/PC.
 */
object CrashDiagnosticsHelper {

    data class CrashReport(
        val timestampMs: Long,
        val summary: String,
        val details: String
    )

    private const val CRASH_FILE_NAME = "last_crash.txt"
    private const val PREFS_NAME = "fasha_crash_diag"
    private const val KEY_DISMISSED_TS = "last_dismissed_ts"
    internal const val MAX_REPORT_AGE_MS = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_STACK_FRAMES = 18
    private const val MAX_CAUSE_FRAMES = 8
    private const val MAX_TRACE_CHARS = 2500

    private val installed = AtomicBoolean(false)

    fun install(application: Application) {
        if (!installed.compareAndSet(false, true)) return
        val appCtx = application.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    Application.getProcessName() ?: appCtx.packageName
                } else {
                    appCtx.packageName
                }
                val record = formatCrashRecord(
                    timestampMs = System.currentTimeMillis(),
                    processName = processName,
                    threadName = thread.name ?: "unknown",
                    throwable = throwable
                )
                File(appCtx.filesDir, CRASH_FILE_NAME).writeText(record, Charsets.UTF_8)
            } catch (_: Throwable) {
                // Never interfere with default crash handoff
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    internal fun formatCrashRecord(
        timestampMs: Long,
        processName: String,
        threadName: String,
        throwable: Throwable
    ): String {
        val sb = StringBuilder(1024)
        val typeName = throwable.javaClass.simpleName.ifBlank { throwable.javaClass.name }
        val shortMsg = (throwable.message ?: "").replace('\n', ' ').trim().take(160)
        val summary = if (shortMsg.isNotEmpty()) "$typeName: $shortMsg" else typeName
        val formattedTime = try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        } catch (_: Throwable) {
            timestampMs.toString()
        }

        sb.append("TS=").append(timestampMs).append('\n')
        sb.append("SUMMARY=").append(summary).append('\n')
        sb.append("TIME=").append(formattedTime)
            .append(" | PROCESS=").append(processName)
            .append(" | THREAD=").append(threadName).append('\n')
        sb.append(throwable.javaClass.name)
        if (shortMsg.isNotEmpty()) {
            sb.append(": ").append(shortMsg)
        }
        sb.append('\n')

        val frames = throwable.stackTrace
        val limit = minOf(frames.size, MAX_STACK_FRAMES)
        for (i in 0 until limit) {
            sb.append("  at ").append(frames[i]).append('\n')
        }
        if (frames.size > limit) {
            sb.append("  ... ").append(frames.size - limit).append(" more\n")
        }

        var cause = throwable.cause
        var depth = 0
        while (cause != null && cause !== throwable && depth < 2) {
            depth++
            val causeMsg = (cause.message ?: "").replace('\n', ' ').trim().take(160)
            sb.append("Caused by: ").append(cause.javaClass.name)
            if (causeMsg.isNotEmpty()) {
                sb.append(": ").append(causeMsg)
            }
            sb.append('\n')
            val causeFrames = cause.stackTrace
            val causeLimit = minOf(causeFrames.size, MAX_CAUSE_FRAMES)
            for (i in 0 until causeLimit) {
                sb.append("  at ").append(causeFrames[i]).append('\n')
            }
            cause = cause.cause
        }

        return sb.toString()
    }

    internal fun parseCrashRecord(raw: String): CrashReport? {
        if (raw.isBlank()) return null
        val lines = raw.lines()
        val tsLine = lines.firstOrNull { it.startsWith("TS=") } ?: return null
        val ts = tsLine.removePrefix("TS=").trim().toLongOrNull() ?: return null
        val summary = lines.firstOrNull { it.startsWith("SUMMARY=") }
            ?.removePrefix("SUMMARY=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Unexpected crash"
        return CrashReport(
            timestampMs = ts,
            summary = summary,
            details = raw.trim()
        )
    }

    internal const val EXIT_REASON_CRASH = 4 // ApplicationExitInfo.REASON_CRASH (API 30+)
    internal const val EXIT_REASON_CRASH_NATIVE = 5 // ApplicationExitInfo.REASON_CRASH_NATIVE (API 30+)
    internal const val EXIT_REASON_ANR = 6 // ApplicationExitInfo.REASON_ANR (API 30+)

    internal fun isReportableExitReason(reason: Int): Boolean {
        return reason == EXIT_REASON_CRASH ||
            reason == EXIT_REASON_CRASH_NATIVE ||
            reason == EXIT_REASON_ANR
    }

    internal fun exitReasonLabel(reason: Int): String = when (reason) {
        EXIT_REASON_CRASH -> "CRASH"
        EXIT_REASON_CRASH_NATIVE -> "NATIVE_CRASH"
        EXIT_REASON_ANR -> "ANR"
        else -> "EXIT_$reason"
    }

    internal fun shouldSurfaceReport(
        reportTimestampMs: Long,
        lastDismissedTs: Long,
        nowMs: Long
    ): Boolean {
        if (reportTimestampMs <= 0L) return false
        if (reportTimestampMs <= lastDismissedTs) return false
        val ageMs = nowMs - reportTimestampMs
        return ageMs <= MAX_REPORT_AGE_MS
    }

    fun getUnacknowledgedReport(context: Context): CrashReport? {
        return try {
            val appCtx = context.applicationContext
            val lastDismissedTs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_DISMISSED_TS, 0L)
            val nowMs = System.currentTimeMillis()
            val header = buildDeviceHeader(appCtx)

            val fileReport = readFileCrashReport(appCtx)?.takeIf {
                shouldSurfaceReport(it.timestampMs, lastDismissedTs, nowMs)
            }
            val exitReport = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                readSystemExitReport(appCtx, lastDismissedTs, nowMs)
            } else {
                null
            }

            val chosen = when {
                fileReport != null && exitReport != null -> {
                    // Prefer exact Java stack trace when both describe the same crash event (within 15s)
                    if (kotlin.math.abs(fileReport.timestampMs - exitReport.timestampMs) <= 15_000L) {
                        val mergedTs = maxOf(fileReport.timestampMs, exitReport.timestampMs)
                        CrashReport(
                            timestampMs = mergedTs,
                            summary = fileReport.summary,
                            details = "$header\n${fileReport.details}\n--- System Exit ---\n${exitReport.summary}"
                        )
                    } else if (fileReport.timestampMs >= exitReport.timestampMs) {
                        fileReport.copy(details = "$header\n${fileReport.details}")
                    } else {
                        exitReport.copy(details = "$header\n${exitReport.details}")
                    }
                }
                fileReport != null -> fileReport.copy(details = "$header\n${fileReport.details}")
                exitReport != null -> exitReport.copy(details = "$header\n${exitReport.details}")
                else -> null
            }
            chosen
        } catch (_: Throwable) {
            null
        }
    }

    fun dismissReport(context: Context, timestampMs: Long) {
        try {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val prev = prefs.getLong(KEY_DISMISSED_TS, 0L)
            prefs.edit().putLong(KEY_DISMISSED_TS, maxOf(prev, timestampMs)).apply()
            val crashFile = File(appCtx.filesDir, CRASH_FILE_NAME)
            if (crashFile.exists()) {
                try { crashFile.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun buildDeviceHeader(context: Context): String {
        val sha = try { AppUpdateHelper.getLocalCommitSha(context) } catch (_: Throwable) { "unknown" }
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val device = "$manufacturer $model".trim().ifEmpty { "Android" }
        return "3-Finger Shot #$sha | Android API ${Build.VERSION.SDK_INT} | $device"
    }

    private fun readFileCrashReport(context: Context): CrashReport? {
        return try {
            val file = File(context.filesDir, CRASH_FILE_NAME)
            if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > 64_000L) {
                return null
            }
            parseCrashRecord(file.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun readSystemExitReport(
        context: Context,
        lastDismissedTs: Long,
        nowMs: Long
    ): CrashReport? {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 8)
            val match = reasons.firstOrNull { info ->
                isReportableExitReason(info.reason) &&
                    shouldSurfaceReport(info.timestamp, lastDismissedTs, nowMs)
            } ?: return null

            val label = exitReasonLabel(match.reason)
            val desc = (match.description ?: "").replace('\n', ' ').trim().take(180)
            val summary = if (desc.isNotEmpty()) {
                "$label (${match.processName}): $desc"
            } else {
                "$label (${match.processName}, status=${match.status})"
            }
            val formattedTime = try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(match.timestamp))
            } catch (_: Throwable) {
                match.timestamp.toString()
            }
            val sb = StringBuilder(512)
            sb.append("TIME=").append(formattedTime)
                .append(" | PROCESS=").append(match.processName)
                .append(" | REASON=").append(label)
                .append(" | STATUS=").append(match.status)
                .append(" | IMPORTANCE=").append(match.importance)
                .append('\n')
            if (desc.isNotEmpty()) {
                sb.append("DESC=").append(desc).append('\n')
            }
            try {
                match.traceInputStream?.use { stream ->
                    val buf = ByteArray(MAX_TRACE_CHARS)
                    val read = stream.read(buf)
                    if (read > 0) {
                        sb.append("TRACE:\n")
                            .append(String(buf, 0, read, Charsets.UTF_8).trim())
                    }
                }
            } catch (_: Throwable) {}

            CrashReport(
                timestampMs = match.timestamp,
                summary = summary,
                details = sb.toString().trim()
            )
        } catch (_: Throwable) {
            null
        }
    }
}
