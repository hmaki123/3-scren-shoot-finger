package com.fasha.threefingershot

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Built-in 1-tap GitHub Release self-updater.
 * Checks `releases/download/latest/version.json` (zero GitHub API rate limits on mobile CGNAT),
 * downloads the updated APK with live progress, and installs silently via Shizuku (if active)
 * or launches Android's native PackageInstaller in 1 tap.
 */
object AppUpdateHelper {

    private const val TAG = "AppUpdateHelper"
    // Public releases-only mirror (contains ONLY APK + version.json, zero source code) so
    // unauthenticated mobile devices can fetch updates while the source repo remains 100% private.
    private const val PUBLIC_RELEASES_REPO = "hmaki123/3-scren-shoot-finger-releases"
    private const val SOURCE_REPO = "hmaki123/3-scren-shoot-finger"
    private val RELEASE_REPOS = listOf(PUBLIC_RELEASES_REPO, SOURCE_REPO)

    private val COMMIT_REGEX = Regex("""commit\s+`([0-9a-fA-F]{7,40})`""")

    data class UpdateInfo(
        val remoteSha: String,
        val builtAt: String,
        val apkUrl: String
    )

    sealed class CheckOutcome {
        data class UpdateAvailable(val info: UpdateInfo) : CheckOutcome()
        object UpToDate : CheckOutcome()
        object Failed : CheckOutcome()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Volatile private var lastCheckElapsedMs = 0L
    @Volatile private var cachedUpdate: UpdateInfo? = null
    @Volatile var isDownloading = false
        private set
    @Volatile private var pendingInstallFile: File? = null

    fun getLocalCommitSha(context: Context): String {
        return try {
            context.getString(R.string.build_git_sha).trim().lowercase()
        } catch (_: Throwable) {
            "local"
        }
    }

    fun checkForUpdate(
        context: Context,
        force: Boolean = false,
        onResult: (UpdateInfo?) -> Unit
    ) {
        checkForUpdateDetailed(context, force) { outcome ->
            onResult((outcome as? CheckOutcome.UpdateAvailable)?.info)
        }
    }

    fun checkForUpdateDetailed(
        context: Context,
        force: Boolean = false,
        onResult: (CheckOutcome) -> Unit
    ) {
        val localSha = getLocalCommitSha(context)
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastCheckElapsedMs > 0L && now - lastCheckElapsedMs < 15_000L) {
            val existing = cachedUpdate?.takeIf { !it.remoteSha.equals(localSha, ignoreCase = true) }
            onResult(if (existing != null) CheckOutcome.UpdateAvailable(existing) else CheckOutcome.UpToDate)
            return
        }

        worker.execute {
            val remote = fetchRemoteVersionInfo()
            if (remote == null) {
                mainHandler.post { onResult(CheckOutcome.Failed) }
                return@execute
            }
            lastCheckElapsedMs = android.os.SystemClock.elapsedRealtime()
            val isNewer = remote.remoteSha.isNotEmpty() &&
                !remote.remoteSha.equals(localSha, ignoreCase = true)
            val outcome = if (isNewer) {
                cachedUpdate = remote
                CheckOutcome.UpdateAvailable(remote)
            } else {
                cachedUpdate = null
                CheckOutcome.UpToDate
            }
            mainHandler.post { onResult(outcome) }
        }
    }

    private fun fetchRemoteVersionInfo(): UpdateInfo? {
        for (repo in RELEASE_REPOS) {
            val defaultApkUrl = "https://github.com/$repo/releases/download/latest/ThreeFingerShot-debug.apk"
            val versionJsonUrls = listOf(
                "https://github.com/$repo/releases/download/latest/version.json",
                "https://raw.githubusercontent.com/$repo/main/version.json"
            )
            val releaseApiUrl = "https://api.github.com/repos/$repo/releases/tags/latest"

            // 1. Primary CDN endpoints (version.json in release assets / raw CDN — zero GitHub API rate limit!)
            for (versionJsonUrl in versionJsonUrls) {
                try {
                    val req = Request.Builder()
                        .url("$versionJsonUrl?t=${System.currentTimeMillis()}")
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Accept", "application/json")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val bodyStr = resp.body?.string().orEmpty()
                            if (bodyStr.isNotBlank()) {
                                val json = JSONObject(bodyStr)
                                val sha = json.optString("sha").trim().lowercase().take(7)
                                val builtAt = json.optString("built_at").trim()
                                val apkUrl = json.optString("apk_url").trim().ifEmpty { defaultApkUrl }
                                if (sha.length == 7) {
                                    return UpdateInfo(sha, builtAt, apkUrl)
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "version.json fetch fallback ($versionJsonUrl): ${t.message}")
                }
            }

            // 2. Fallback to GitHub Releases REST API
            try {
                val req = Request.Builder()
                    .url(releaseApiUrl)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/vnd.github+json")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bodyStr = resp.body?.string().orEmpty()
                        if (bodyStr.isNotBlank()) {
                            val json = JSONObject(bodyStr)
                            val releaseNotes = json.optString("body")
                            val sha = COMMIT_REGEX.find(releaseNotes)?.groupValues?.getOrNull(1)
                                ?.trim()?.lowercase()?.take(7).orEmpty()
                            if (sha.length == 7) {
                                var apkUrl = defaultApkUrl
                                val assets = json.optJSONArray("assets")
                                if (assets != null) {
                                    for (i in 0 until assets.length()) {
                                        val asset = assets.optJSONObject(i) ?: continue
                                        val name = asset.optString("name")
                                        val state = asset.optString("state")
                                        if (name.endsWith(".apk", ignoreCase = true) && state == "uploaded") {
                                            apkUrl = asset.optString("browser_download_url").ifEmpty { defaultApkUrl }
                                            break
                                        }
                                    }
                                }
                                return UpdateInfo(sha, "", apkUrl)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "GitHub API update check failed ($repo): ${t.message}")
            }
        }
        return null
    }

    fun downloadAndInstall(
        context: Context,
        updateInfo: UpdateInfo,
        onProgress: (Int) -> Unit,
        onInstalling: (silentViaShizuku: Boolean) -> Unit,
        onError: () -> Unit
    ) {
        if (isDownloading) return
        isDownloading = true
        val appCtx = context.applicationContext

        worker.execute {
            try {
                val updatesDir = File(appCtx.cacheDir, "updates").apply { mkdirs() }
                val partFile = File(updatesDir, "ThreeFingerShot-update.apk.part")
                val finalApk = File(updatesDir, "ThreeFingerShot-update.apk")
                try { partFile.delete() } catch (_: Throwable) {}

                val req = Request.Builder()
                    .url("${updateInfo.apkUrl}?t=${System.currentTimeMillis()}")
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IllegalStateException("Empty APK body")
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastReportedPct = -1
                    var lastReportTime = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (totalBytes > 0L) {
                                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (pct != lastReportedPct && (pct == 100 || now - lastReportTime >= 120L)) {
                                        lastReportedPct = pct
                                        lastReportTime = now
                                        mainHandler.post { onProgress(pct) }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }

                // Verify valid ZIP/APK header ("PK\x03\x04") and minimum realistic size (>1 MB)
                if (!isValidApkFile(partFile)) {
                    try { partFile.delete() } catch (_: Throwable) {}
                    throw IllegalStateException("Invalid APK file")
                }

                try { finalApk.delete() } catch (_: Throwable) {}
                if (!partFile.renameTo(finalApk)) {
                    partFile.copyTo(finalApk, overwrite = true)
                    try { partFile.delete() } catch (_: Throwable) {}
                }

                val useSilentShizuku = ShizukuSetupHelper.hasShizukuPermission()
                mainHandler.post { onInstalling(useSilentShizuku) }

                if (useSilentShizuku && ShizukuSetupHelper.installApkSilently(finalApk, appCtx.packageName)) {
                    isDownloading = false
                    return@execute
                }

                isDownloading = false
                mainHandler.post {
                    launchPackageInstaller(context, finalApk)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Update download/install failed", t)
                isDownloading = false
                mainHandler.post { onError() }
            }
        }
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1_000_000L) return false
        return try {
            val magic = ByteArray(4)
            val read = file.inputStream().use { it.read(magic) }
            read == 4 &&
                magic[0] == 0x50.toByte() &&
                magic[1] == 0x4B.toByte() &&
                magic[2] == 0x03.toByte() &&
                magic[3] == 0x04.toByte()
        } catch (_: Throwable) {
            false
        }
    }

    fun resumePendingInstallIfReady(context: Context) {
        val pending = pendingInstallFile ?: return
        if (!pending.exists()) {
            pendingInstallFile = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = null
            launchPackageInstaller(context, pending)
        }
    }

    private fun launchPackageInstaller(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = apkFile
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                return
            } catch (_: Exception) {}
        }

        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed launching system package installer", t)
        }
    }
}
