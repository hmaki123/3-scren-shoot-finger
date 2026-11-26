package com.fasha.threefingershot

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.CacheControl
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Built-in 1-tap GitHub Release self-updater with strict HTTPS/host allowlisting,
 * optional SHA-256 digest & package-name verification, automatic cache cleanup,
 * shared OkHttpClient, and leak-free Activity handling.
 */
object AppUpdateHelper {

    private const val TAG = "AppUpdateHelper"
    private const val PUBLIC_APK_MIRROR_REPO = "hmaki123/3-scren-shoot-finger-apk"
    private const val PUBLIC_RELEASES_REPO = "hmaki123/3-scren-shoot-finger-releases"
    private const val SOURCE_REPO = "hmaki123/3-scren-shoot-finger"
    private val RELEASE_REPOS = listOf(PUBLIC_APK_MIRROR_REPO, PUBLIC_RELEASES_REPO, SOURCE_REPO)

    private val ALLOWED_APK_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "raw.githubusercontent.com"
    )

    private val COMMIT_REGEX = Regex("""commit\s+`([0-9a-fA-F]{7,40})`""")

    data class UpdateInfo(
        val remoteSha: String,
        val builtAt: String,
        val apkUrl: String,
        val sha256: String = "",
        val versionCode: Long = 0L
    )

    sealed class CheckOutcome {
        data class UpdateAvailable(val info: UpdateInfo) : CheckOutcome()
        object UpToDate : CheckOutcome()
        object Failed : CheckOutcome()
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val worker by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AppUpdateWorker").apply { isDaemon = true }
        }
    }
    private val httpClient by lazy {
        HttpClients.newBuilder(connectTimeoutSec = 15L, readTimeoutSec = 60L).build()
    }

    @Volatile private var lastCheckElapsedMs = 0L
    @Volatile private var cachedUpdate: UpdateInfo? = null
    @Volatile var isDownloading = false
        private set
    @Volatile private var pendingInstallFile: File? = null

    /** Strictly validates that an update download URL uses HTTPS on an official GitHub host. */
    fun isTrustedApkUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            scheme == "https" && host != null && host in ALLOWED_APK_HOSTS
        } catch (_: Throwable) {
            false
        }
    }

    /** Computes lowercase hex SHA-256 of a file in streaming 64 KB chunks. */
    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Evaluates whether a remote release is strictly newer (guards against downgrade loops). */
    fun isRemoteUpdateNewer(
        remoteSha: String,
        remoteVersionCode: Long,
        localSha: String,
        localVersionCode: Long
    ): Boolean {
        if (remoteSha.isBlank()) return false
        if (remoteSha.equals(localSha, ignoreCase = true)) return false
        if (remoteVersionCode > 0L && localVersionCode > 0L) {
            return remoteVersionCode > localVersionCode
        }
        return true
    }

    fun getLocalCommitSha(context: Context): String {
        return try {
            context.getString(R.string.build_git_sha).trim().lowercase()
        } catch (_: Throwable) {
            "local"
        }
    }

    private fun getLocalVersionCode(context: Context): Long {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            pkgInfo.longVersionCode
        } catch (_: Throwable) {
            0L
        }
    }

    /** Deletes stale cached update APKs once the app has restarted or when idle. */
    fun cleanupStaleApks(context: Context) {
        if (isDownloading || pendingInstallFile != null) return
        val appCtx = context.applicationContext
        worker.execute {
            try {
                val updatesDir = File(appCtx.cacheDir, "updates")
                if (updatesDir.exists()) {
                    updatesDir.listFiles()?.forEach { f ->
                        if (f != pendingInstallFile) {
                            try { f.delete() } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (_: Throwable) {}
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
        val appCtx = context.applicationContext
        val localSha = getLocalCommitSha(appCtx)
        val localVer = getLocalVersionCode(appCtx)
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastCheckElapsedMs > 0L && now - lastCheckElapsedMs < 15_000L) {
            val existing = cachedUpdate?.takeIf {
                isRemoteUpdateNewer(it.remoteSha, it.versionCode, localSha, localVer)
            }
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
            val isNewer = isRemoteUpdateNewer(remote.remoteSha, remote.versionCode, localSha, localVer)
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
            val defaultApkUrl = if (repo == PUBLIC_APK_MIRROR_REPO) {
                "https://raw.githubusercontent.com/$repo/main/ThreeFingerShot-release.apk"
            } else {
                "https://github.com/$repo/releases/download/latest/ThreeFingerShot-release.apk"
            }
            val versionJsonUrls = if (repo == PUBLIC_APK_MIRROR_REPO) {
                listOf(
                    "https://raw.githubusercontent.com/$repo/main/version.json",
                    "https://github.com/$repo/releases/download/latest/version.json"
                )
            } else {
                listOf(
                    "https://github.com/$repo/releases/download/latest/version.json",
                    "https://raw.githubusercontent.com/$repo/main/version.json"
                )
            }
            val releaseApiUrl = "https://api.github.com/repos/$repo/releases/tags/latest"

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
                                val sha256 = json.optString("sha256").trim().lowercase()
                                val versionCode = json.optLong("version_code", 0L)
                                if (sha.length == 7 && isTrustedApkUrl(apkUrl)) {
                                    return UpdateInfo(sha, builtAt, apkUrl, sha256, versionCode)
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "version.json fetch fallback ($versionJsonUrl): ${t.message}")
                }
            }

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
                                if (isTrustedApkUrl(apkUrl)) {
                                    return UpdateInfo(sha, "", apkUrl)
                                }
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
        if (!isTrustedApkUrl(updateInfo.apkUrl)) {
            Log.e(TAG, "Rejected untrusted APK URL: ${updateInfo.apkUrl}")
            onError()
            return
        }
        isDownloading = true
        val appCtx = context.applicationContext
        val uiCtxRef = WeakReference(context)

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
                    val finalUrl = resp.request.url.toString()
                    if (!isTrustedApkUrl(finalUrl)) {
                        throw SecurityException("Redirected to untrusted APK host: $finalUrl")
                    }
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

                // Verify ZIP/APK header, packageName match, and SHA-256 (when provided in version.json)
                if (!isValidApkFile(appCtx, partFile, updateInfo.sha256)) {
                    try { partFile.delete() } catch (_: Throwable) {}
                    throw SecurityException("APK integrity/package verification failed")
                }

                try { finalApk.delete() } catch (_: Throwable) {}
                if (!partFile.renameTo(finalApk)) {
                    partFile.copyTo(finalApk, overwrite = true)
                    try { partFile.delete() } catch (_: Throwable) {}
                }

                val useSilentShizuku = ShizukuSetupHelper.hasShizukuPermission()
                mainHandler.post { onInstalling(useSilentShizuku) }

                if (useSilentShizuku && ShizukuSetupHelper.installApkSilently(finalApk, appCtx.packageName)) {
                    try { finalApk.delete() } catch (_: Throwable) {}
                    isDownloading = false
                    return@execute
                }

                isDownloading = false
                mainHandler.post {
                    launchPackageInstaller(uiCtxRef.get() ?: appCtx, finalApk)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Update download/install failed", t)
                isDownloading = false
                mainHandler.post { onError() }
            }
        }
    }

    private fun isValidApkFile(context: Context, file: File, expectedSha256: String): Boolean {
        if (!file.exists() || file.length() < 1_000_000L) return false
        try {
            val magic = ByteArray(4)
            val read = file.inputStream().use { it.read(magic) }
            val validZip = read == 4 &&
                magic[0] == 0x50.toByte() &&
                magic[1] == 0x4B.toByte() &&
                magic[2] == 0x03.toByte() &&
                magic[3] == 0x04.toByte()
            if (!validZip) return false

            if (expectedSha256.length == 64) {
                val actualSha256 = computeSha256(file)
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    Log.e(TAG, "APK SHA-256 mismatch! expected=$expectedSha256 actual=$actualSha256")
                    return false
                }
            }

            // Confirm the downloaded APK actually belongs to our own applicationId
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    file.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            }
            if (archiveInfo == null || archiveInfo.packageName != context.packageName) {
                Log.e(TAG, "APK package mismatch: ${archiveInfo?.packageName} != ${context.packageName}")
                return false
            }
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "APK validation error", t)
            return false
        }
    }

    fun resumePendingInstallIfReady(context: Context) {
        val pending = pendingInstallFile ?: return
        if (!pending.exists()) {
            pendingInstallFile = null
            return
        }
        if (context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = null
            launchPackageInstaller(context, pending)
        }
    }

    private fun launchPackageInstaller(context: Context, apkFile: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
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
