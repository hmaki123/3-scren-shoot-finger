package com.fasha.threefingershot

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Storage router for Quick Lockscreen Camera (`SecretCameraService`) recordings.
 *
 * Supports three user-selectable destinations persisted in [ThreeFingerPreferences]:
 * 1. `private` (default): App-scoped hidden vault (`Movies/PrivateVault/`) with a `.nomedia`
 *    sentinel so Android Gallery / Google Photos / Infinix Gallery never index the clips.
 * 2. `custom`: Any folder picked by the user via Android SAF (`ACTION_OPEN_DOCUMENT_TREE`).
 *    If SAF permission is revoked or unavailable, safely falls back to the hidden private vault
 *    (NEVER silently leaks a video to public Gallery).
 * 3. `gallery`: Standard public `DCIM/Camera` MediaStore collection.
 */
object SecretVideoStorage {

    private const val TAG = "SecretVideoStorage"
    private const val PRIVATE_VAULT_DIR_NAME = "PrivateVault"
    private const val NOMEDIA_FILE_NAME = ".nomedia"

    private fun safeLogW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) {}
    }

    private fun safeLogE(msg: String, t: Throwable? = null) {
        try {
            if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg)
        } catch (_: Throwable) {}
    }

    data class SaveResult(
        val success: Boolean,
        val destinationMode: String,
        val savedPathOrUri: String? = null,
        val fellBackToPrivate: Boolean = false
    )

    fun getPrivateVaultDir(context: Context): File {
        val appCtx = context.applicationContext
        val base = appCtx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appCtx.filesDir
        val vault = File(base, PRIVATE_VAULT_DIR_NAME)
        if (!vault.exists()) {
            vault.mkdirs()
        }
        ensureNoMediaMarker(vault)
        return vault
    }

    fun ensureNoMediaMarker(dir: File): File {
        if (!dir.exists()) dir.mkdirs()
        val marker = File(dir, NOMEDIA_FILE_NAME)
        if (!marker.exists()) {
            try {
                marker.createNewFile()
            } catch (e: Exception) {
                safeLogW("Could not create .nomedia in ${dir.absolutePath}: ${e.message}")
            }
        }
        return marker
    }

    fun listPrivateVideos(context: Context): List<File> {
        val vault = getPrivateVaultDir(context)
        val files = vault.listFiles { file ->
            file.isFile &&
                file.name.endsWith(".mp4", ignoreCase = true) &&
                file.length() > 0L
        } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }
    }

    fun buildVideoFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        return "VID_Secret_${stamp}.mp4"
    }

    fun extractFriendlyFolderLabel(treeUri: Uri): String {
        val rawDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Throwable) {
            null
        } ?: treeUri.lastPathSegment ?: return treeUri.toString()
        val decoded = Uri.decode(rawDocId)
        val colonIdx = decoded.indexOf(':')
        if (colonIdx >= 0) {
            val volume = decoded.substring(0, colonIdx)
            val relPath = decoded.substring(colonIdx + 1).trim('/')
            return when {
                volume.equals("primary", ignoreCase = true) ->
                    if (relPath.isEmpty()) "Internal Storage" else relPath
                relPath.isEmpty() -> volume
                else -> "$volume/$relPath"
            }
        }
        return decoded.ifBlank { treeUri.toString() }
    }

    fun hasPersistedTreePermission(context: Context, uriString: String): Boolean {
        if (uriString.isBlank()) return false
        val target = try {
            Uri.parse(uriString)
        } catch (_: Throwable) {
            return false
        }
        return try {
            context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == target && perm.isWritePermission
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun saveRecordedFile(context: Context, tempFile: File): SaveResult {
        val appCtx = context.applicationContext
        ThreeFingerPreferences.reloadFromDisk(appCtx)
        val mode = ThreeFingerPreferences.secretCameraSaveMode
        val filename = buildVideoFileName()

        return when (mode) {
            ThreeFingerPreferences.SAVE_MODE_GALLERY -> {
                val uri = exportFileToGallery(appCtx, tempFile, filename, deleteSourceOnSuccess = true)
                if (uri != null) {
                    SaveResult(true, ThreeFingerPreferences.SAVE_MODE_GALLERY, uri.toString())
                } else {
                    // Never lose a recording if MediaStore fails — preserve inside Private Vault!
                    val vaultFile = moveToPrivateVault(appCtx, tempFile, filename)
                    SaveResult(
                        success = vaultFile != null,
                        destinationMode = ThreeFingerPreferences.SAVE_MODE_PRIVATE,
                        savedPathOrUri = vaultFile?.absolutePath,
                        fellBackToPrivate = true
                    )
                }
            }

            ThreeFingerPreferences.SAVE_MODE_CUSTOM -> {
                val treeUriStr = ThreeFingerPreferences.secretCameraTreeUri
                val customUri = if (treeUriStr.isNotBlank()) {
                    exportFileToSafTree(appCtx, tempFile, Uri.parse(treeUriStr), filename)
                } else {
                    null
                }
                if (customUri != null) {
                    SaveResult(true, ThreeFingerPreferences.SAVE_MODE_CUSTOM, customUri.toString())
                } else {
                    safeLogW("Custom SAF folder unavailable -> falling back safely to hidden Private Vault (never public Gallery)")
                    val vaultFile = moveToPrivateVault(appCtx, tempFile, filename)
                    SaveResult(
                        success = vaultFile != null,
                        destinationMode = ThreeFingerPreferences.SAVE_MODE_PRIVATE,
                        savedPathOrUri = vaultFile?.absolutePath,
                        fellBackToPrivate = true
                    )
                }
            }

            else -> {
                val vaultFile = moveToPrivateVault(appCtx, tempFile, filename)
                SaveResult(
                    success = vaultFile != null,
                    destinationMode = ThreeFingerPreferences.SAVE_MODE_PRIVATE,
                    savedPathOrUri = vaultFile?.absolutePath
                )
            }
        }
    }

    fun moveToPrivateVault(context: Context, sourceFile: File, desiredName: String): File? {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return null
        return try {
            val vault = getPrivateVaultDir(context)
            var dest = File(vault, desiredName)
            if (dest.exists()) {
                val stem = desiredName.removeSuffix(".mp4")
                dest = File(vault, "${stem}_${System.currentTimeMillis() % 10000}.mp4")
            }
            if (sourceFile.renameTo(dest)) {
                safeLogW("✅ Video saved to Private Vault (.nomedia): ${dest.absolutePath} (${dest.length()} bytes)")
                return dest
            }
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(dest).use { out ->
                    input.copyTo(out, 64 * 1024)
                    out.flush()
                }
            }
            try { sourceFile.delete() } catch (_: Exception) {}
            safeLogW("✅ Video copied to Private Vault (.nomedia): ${dest.absolutePath} (${dest.length()} bytes)")
            dest
        } catch (e: Exception) {
            safeLogE("Failed saving video to Private Vault", e)
            null
        }
    }

    private fun exportFileToSafTree(
        context: Context,
        sourceFile: File,
        treeUri: Uri,
        filename: String
    ): Uri? {
        var createdUri: Uri? = null
        return try {
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val docUri = DocumentsContract.createDocument(resolver, parentDocUri, "video/mp4", filename)
                ?: throw IllegalStateException("DocumentsContract.createDocument returned null for $treeUri")
            createdUri = docUri
            resolver.openOutputStream(docUri, "w")?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, 64 * 1024)
                }
                out.flush()
            } ?: throw IllegalStateException("openOutputStream returned null for $docUri")
            try { sourceFile.delete() } catch (_: Exception) {}
            safeLogW("✅ Video saved to custom folder successfully: $docUri")
            docUri
        } catch (e: Exception) {
            safeLogE("Error saving video to custom SAF folder $treeUri: ${e.message}", e)
            if (createdUri != null) {
                try { DocumentsContract.deleteDocument(context.contentResolver, createdUri) } catch (_: Exception) {}
            }
            null
        }
    }

    fun exportPrivateVideoToGallery(context: Context, privateFile: File): Uri? {
        return exportFileToGallery(
            context = context,
            sourceFile = privateFile,
            filename = privateFile.name.ifBlank { buildVideoFileName() },
            deleteSourceOnSuccess = false
        )
    }

    fun exportFileToGallery(
        context: Context,
        sourceFile: File,
        filename: String,
        deleteSourceOnSuccess: Boolean
    ): Uri? {
        var pendingUri: Uri? = null
        var exported = false
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            pendingUri = uri
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                    out.flush()
                } ?: throw IllegalStateException("openOutputStream returned null for $uri")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                pendingUri = null
                exported = true
                safeLogW("✅ Video exported to gallery successfully: $uri")
                return uri
            }
        } catch (e: Exception) {
            safeLogE("Error exporting video to MediaStore (kept local file ${sourceFile.name})", e)
            if (pendingUri != null) {
                try { context.contentResolver.delete(pendingUri, null, null) } catch (_: Exception) {}
            }
        } finally {
            if (exported && deleteSourceOnSuccess) {
                try { sourceFile.delete() } catch (_: Exception) {}
            }
        }
        return null
    }
}
