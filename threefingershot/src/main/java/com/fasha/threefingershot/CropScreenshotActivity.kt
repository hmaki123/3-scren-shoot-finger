package com.fasha.threefingershot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

class CropScreenshotActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CropActivity"
        private const val PREFS_EDITOR = "fasha_editor_prefs"
        private const val KEY_BLUR_HINT_SHOWN = "blur_hint_shown"
        private const val KEY_RECREATE_BACKUP_PATH = "key_recreate_backup_path"
        private const val KEY_SAVED_TOKEN = "key_saved_token"
        private const val KEY_REPLACE_URI = "key_replace_uri"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val exportExecutor = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 10L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
            { r -> Thread(r, "FashaCropExport").apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }
        // Dedicated high-priority thread for instant clipboard copy (never waits behind background backup or Gallery I/O!)
        private val copyExecutor = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 15L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
            { r ->
                Thread(r, "FashaFastCopy").apply {
                    isDaemon = true
                    priority = Thread.MAX_PRIORITY - 1
                }
            }
        ).apply { allowCoreThreadTimeOut(true) }
        private var clearPendingRunnable: Runnable? = null

        @Volatile
        var pendingBitmap: Bitmap? = null
            set(value) {
                field = value
                clearPendingRunnable?.let { mainHandler.removeCallbacks(it) }
                if (value != null) {
                    val r = Runnable {
                        if (field === value) {
                            Log.w(TAG, "Safety: clearing stale pendingBitmap from memory")
                            field = null
                            pendingReplaceUri = null
                        }
                    }
                    clearPendingRunnable = r
                    mainHandler.postDelayed(r, 6000L)
                }
            }

        @Volatile var pendingReplaceUri: Uri? = null
        @Volatile var pendingSaveToken: Long = 0L

        private var activeInstance: WeakReference<CropScreenshotActivity>? = null
        private val supersededTokens = linkedSetOf<Long>()

        fun markTokenSuperseded(token: Long) {
            if (token <= 0L) return
            synchronized(supersededTokens) {
                if (supersededTokens.size >= 12) {
                    supersededTokens.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
                }
                supersededTokens.add(token)
            }
        }

        fun onBackgroundSaveCompleted(token: Long, uri: Uri?): Boolean {
            if (uri == null) return false
            synchronized(supersededTokens) {
                if (supersededTokens.remove(token)) {
                    return false
                }
            }
            mainHandler.post {
                val activity = activeInstance?.get()
                if (activity != null && !activity.isFinishing && !activity.isDestroyed && activity.saveToken == token) {
                    activity.replaceUriOnSave = uri
                }
            }
            return true
        }
    }

    private lateinit var cropImageView: CropImageView
    private var originalBitmap: Bitmap? = null
    @Volatile private var replaceUriOnSave: Uri? = null
    private var saveToken: Long = 0L

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThreeFingerPreferences.createLocalizedContext(newBase))
    }
    private var isExportInProgress = false
    private var lastAnnotationMode = CropImageView.EditMode.PEN
    private var discardDialog: AlertDialog? = null
    @Volatile private var recreationBackupPath: String? = null
    @Volatile private var readyUneditedClipboardUri: Uri? = null
    @Volatile private var usedReadyUriForClipboard: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())

        setContentView(R.layout.activity_crop_screenshot)

        val rootContainer = findViewById<View>(R.id.rootContainer)
        cropImageView = findViewById(R.id.cropImageView)
        val layoutTopBar = findViewById<LinearLayout>(R.id.layoutTopBar)
        val layoutBottomBar = findViewById<LinearLayout>(R.id.layoutBottomBar)
        val layoutEditTools = findViewById<LinearLayout>(R.id.layoutEditTools)

        val btnCancel = findViewById<ImageButton>(R.id.btnCancel)
        val btnCopy = findViewById<ImageButton>(R.id.btnCopy)
        val btnShare = findViewById<ImageButton>(R.id.btnShare)
        val btnSave = findViewById<ImageButton>(R.id.btnSave)
        val btnPen = findViewById<ImageButton>(R.id.btnPen)

        val layoutColors = findViewById<LinearLayout>(R.id.layoutColors)
        val btnToolPen = findViewById<ImageButton>(R.id.btnToolPen)
        val btnToolHighlighter = findViewById<ImageButton>(R.id.btnToolHighlighter)
        val btnToolBlur = findViewById<ImageButton>(R.id.btnToolBlur)
        val btnToolUndo = findViewById<ImageButton>(R.id.btnToolUndo)
        val btnToolRedo = findViewById<ImageButton>(R.id.btnToolRedo)
        val btnToolPan = findViewById<ImageButton>(R.id.btnToolPan)
        val btnResetCrop = findViewById<ImageButton>(R.id.btnResetCrop)
        val btnToolDone = findViewById<ImageButton>(R.id.btnToolDone)

        val btnSizeThin = findViewById<ImageButton>(R.id.btnSizeThin)
        val btnSizeMedium = findViewById<ImageButton>(R.id.btnSizeMedium)
        val btnSizeThick = findViewById<ImageButton>(R.id.btnSizeThick)

        val colorRed = findViewById<View>(R.id.colorRed)
        val colorYellow = findViewById<View>(R.id.colorYellow)
        val colorWhite = findViewById<View>(R.id.colorWhite)
        val colorGreen = findViewById<View>(R.id.colorGreen)
        val colorBlue = findViewById<View>(R.id.colorBlue)
        val colorBlack = findViewById<View>(R.id.colorBlack)

        // Apply real DisplayCutout & SystemBar safe insets dynamically so toolbars never collide with notches or gesture bars
        val density = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val topMargin = bars.top + (12 * density).toInt()
            val bottomMargin = bars.bottom + (16 * density).toInt()
            (layoutTopBar.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = topMargin
            (layoutBottomBar.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = bottomMargin
            (layoutEditTools.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = bottomMargin
            layoutTopBar.requestLayout()
            layoutBottomBar.requestLayout()
            layoutEditTools.requestLayout()

            cropImageView.setSafeInsets(
                topPx = topMargin + (62 * density).toInt(),
                bottomPx = bottomMargin + (116 * density).toInt(),
                leftPx = bars.left + (14 * density).toInt(),
                rightPx = bars.right + (14 * density).toInt()
            )
            insets
        }

        // Load bitmap from static handoff, recreation backup, or path extra
        saveToken = if (pendingSaveToken != 0L) pendingSaveToken else (savedInstanceState?.getLong(KEY_SAVED_TOKEN, 0L) ?: 0L)
        pendingSaveToken = 0L
        activeInstance = WeakReference(this)
        replaceUriOnSave = pendingReplaceUri ?: savedInstanceState?.getString(KEY_REPLACE_URI)?.let { Uri.parse(it) }
        pendingReplaceUri = null

        val restoredBackup = savedInstanceState?.getString(KEY_RECREATE_BACKUP_PATH)
        recreationBackupPath = restoredBackup
        val fromStatic = pendingBitmap
        val bmp = fromStatic ?: run {
            val path = intent.getStringExtra("screenshot_path") ?: restoredBackup
            if (path != null && File(path).exists()) BitmapFactory.decodeFile(path) else null
        }
        pendingBitmap = null
        clearPendingRunnable?.let { mainHandler.removeCallbacks(it) }

        if (bmp == null) {
            Toast.makeText(this, getString(R.string.editor_load_failed), Toast.LENGTH_SHORT).show()
            fastExit()
            return
        }

        originalBitmap = bmp
        cropImageView.setBitmap(bmp)

        // Dual-purpose async cache in cacheDir/shared/:
        // 1) Survives multi-window / config recreation
        // 2) Makes unedited Copy (even on 14,000px scrolling screenshots!) truly instant (<2ms, 0 encoding wait!)
        if (fromStatic != null && recreationBackupPath == null) {
            val appCtx = applicationContext
            val shareDir = File(appCtx.cacheDir, "shared").apply { mkdirs() }
            val readyFile = File(shareDir, "editor_ready_${System.currentTimeMillis()}.jpg")
            recreationBackupPath = readyFile.absolutePath
            exportExecutor.execute {
                try {
                    if (!bmp.isRecycled) {
                        val ok = java.io.BufferedOutputStream(FileOutputStream(readyFile), 65536).use { out ->
                            val compressed = bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                            out.flush()
                            compressed
                        }
                        if (ok) {
                            readyUneditedClipboardUri = FileProvider.getUriForFile(
                                appCtx,
                                "${appCtx.packageName}.fileprovider",
                                readyFile
                            )
                        } else {
                            try { readyFile.delete() } catch (_: Exception) {}
                        }
                    }
                    // Prune older pre-cached files AFTER publishing URI so readyUneditedClipboardUri is live ASAP
                    shareDir.listFiles { _, name ->
                        name.startsWith("editor_ready_") && name != readyFile.name
                    }?.sortedByDescending { it.lastModified() }
                        ?.drop(1)
                        ?.forEach { try { it.delete() } catch (_: Exception) {} }
                } catch (_: Exception) {}
            }
        }

        fun updateHistoryButtons() {
            val canUndo = cropImageView.canUndo()
            val canRedo = cropImageView.canRedo()
            val isZoomed = cropImageView.isZoomed()
            val canReset = cropImageView.isCropped() || isZoomed
            val isPanMode = cropImageView.currentMode == CropImageView.EditMode.PAN
            val canPan = isZoomed || isPanMode

            btnToolUndo.isEnabled = canUndo
            btnToolUndo.alpha = if (canUndo) 1f else 0.32f
            btnToolRedo.isEnabled = canRedo
            btnToolRedo.alpha = if (canRedo) 1f else 0.32f

            btnToolPan.isSelected = isPanMode
            btnToolPan.isEnabled = canPan
            btnToolPan.alpha = if (canPan) 1f else 0.32f
            btnToolPan.setColorFilter(if (isPanMode) Color.parseColor("#FF38BDF8") else Color.WHITE)

            btnResetCrop.isEnabled = canReset
            btnResetCrop.alpha = if (canReset) 1f else 0.38f
        }

        cropImageView.onStateChanged = { updateHistoryButtons() }
        updateHistoryButtons()

        fun confirmOrExit() {
            if (isExportInProgress) return
            if (!cropImageView.hasUnsavedChanges()) {
                fastExit()
                return
            }
            discardDialog?.dismiss()
            discardDialog = AlertDialog.Builder(this)
                .setTitle(R.string.editor_discard_title)
                .setMessage(R.string.editor_discard_message)
                .setPositiveButton(R.string.action_discard) { _, _ -> fastExit() }
                .setNegativeButton(R.string.action_keep_editing, null)
                .show()
        }

        btnCancel.setOnClickListener { confirmOrExit() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (layoutEditTools.visibility == View.VISIBLE) {
                    layoutEditTools.visibility = View.GONE
                    layoutBottomBar.visibility = View.VISIBLE
                    cropImageView.setMode(CropImageView.EditMode.CROP)
                } else {
                    confirmOrExit()
                }
            }
        })

        // Tool Selection (uses View.isSelected with bg_editor_tool_btn so ripple NEVER disappears!)
        fun updateToolSelection(selected: CropImageView.EditMode) {
            if (selected != CropImageView.EditMode.CROP && selected != CropImageView.EditMode.PAN) {
                lastAnnotationMode = selected
            }
            cropImageView.setMode(selected)

            btnToolPen.isSelected = (selected == CropImageView.EditMode.PEN)
            btnToolHighlighter.isSelected = (selected == CropImageView.EditMode.HIGHLIGHTER)
            btnToolBlur.isSelected = (selected == CropImageView.EditMode.BLUR)

            val activeTint = Color.WHITE
            val inactiveTint = Color.parseColor("#B0CBD5E1")
            btnToolPen.setColorFilter(if (btnToolPen.isSelected) activeTint else inactiveTint)
            btnToolHighlighter.setColorFilter(if (btnToolHighlighter.isSelected) activeTint else inactiveTint)
            btnToolBlur.setColorFilter(if (btnToolBlur.isSelected) activeTint else inactiveTint)

            layoutColors.visibility = if (selected == CropImageView.EditMode.BLUR || selected == CropImageView.EditMode.PAN) {
                View.GONE
            } else {
                View.VISIBLE
            }
            updateHistoryButtons()
        }

        fun updateSizeSelection(size: CropImageView.StrokeSize) {
            cropImageView.setStrokeSize(size)
            btnSizeThin.isSelected = (size == CropImageView.StrokeSize.THIN)
            btnSizeMedium.isSelected = (size == CropImageView.StrokeSize.MEDIUM)
            btnSizeThick.isSelected = (size == CropImageView.StrokeSize.THICK)
        }

        btnSizeThin.setOnClickListener { updateSizeSelection(CropImageView.StrokeSize.THIN) }
        btnSizeMedium.setOnClickListener { updateSizeSelection(CropImageView.StrokeSize.MEDIUM) }
        btnSizeThick.setOnClickListener { updateSizeSelection(CropImageView.StrokeSize.THICK) }

        btnPen.setOnClickListener {
            layoutBottomBar.visibility = View.GONE
            layoutEditTools.visibility = View.VISIBLE
            updateToolSelection(lastAnnotationMode)
        }

        btnToolPen.setOnClickListener { updateToolSelection(CropImageView.EditMode.PEN) }
        btnToolHighlighter.setOnClickListener { updateToolSelection(CropImageView.EditMode.HIGHLIGHTER) }
        btnToolBlur.setOnClickListener {
            updateToolSelection(CropImageView.EditMode.BLUR)
            val prefs = getSharedPreferences(PREFS_EDITOR, MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_BLUR_HINT_SHOWN, false)) {
                prefs.edit().putBoolean(KEY_BLUR_HINT_SHOWN, true).apply()
                Toast.makeText(this, getString(R.string.editor_blur_hint), Toast.LENGTH_SHORT).show()
            }
        }

        btnToolUndo.setOnClickListener { cropImageView.undo() }
        btnToolRedo.setOnClickListener { cropImageView.redo() }
        btnToolPan.setOnClickListener {
            if (cropImageView.currentMode == CropImageView.EditMode.PAN) {
                if (layoutEditTools.visibility == View.VISIBLE) {
                    updateToolSelection(lastAnnotationMode)
                } else {
                    cropImageView.setMode(CropImageView.EditMode.CROP)
                }
            } else {
                updateToolSelection(CropImageView.EditMode.PAN)
            }
        }
        btnResetCrop.setOnClickListener {
            cropImageView.resetCrop()
            if (cropImageView.currentMode == CropImageView.EditMode.PAN) {
                if (layoutEditTools.visibility == View.VISIBLE) {
                    updateToolSelection(lastAnnotationMode)
                } else {
                    cropImageView.setMode(CropImageView.EditMode.CROP)
                }
            }
        }

        btnToolDone.setOnClickListener {
            layoutEditTools.visibility = View.GONE
            layoutBottomBar.visibility = View.VISIBLE
            cropImageView.setMode(CropImageView.EditMode.CROP)
        }

        val allColorContainers = listOf(colorRed, colorYellow, colorWhite, colorGreen, colorBlue, colorBlack)
        fun selectColor(color: Int, selectedView: View) {
            cropImageView.setColor(color)
            for (v in allColorContainers) {
                val active = (v == selectedView)
                v.setBackgroundResource(if (active) R.drawable.bg_color_ring_selected else 0)
                v.scaleX = if (active) 1.08f else 1.0f
                v.scaleY = if (active) 1.08f else 1.0f
            }
        }

        colorRed.setOnClickListener { selectColor(Color.parseColor("#FF4D4D"), it) }
        colorYellow.setOnClickListener { selectColor(Color.parseColor("#FFD700"), it) }
        colorWhite.setOnClickListener { selectColor(Color.WHITE, it) }
        colorGreen.setOnClickListener { selectColor(Color.parseColor("#34D399"), it) }
        colorBlue.setOnClickListener { selectColor(Color.parseColor("#38BDF8"), it) }
        colorBlack.setOnClickListener { selectColor(Color.parseColor("#111111"), it) }

        selectColor(Color.parseColor("#FF4D4D"), colorRed)
        updateSizeSelection(CropImageView.StrokeSize.MEDIUM)

        fun setExportBusy(busy: Boolean) {
            isExportInProgress = busy
            btnSave.isEnabled = !busy
            btnCopy.isEnabled = !busy
            btnShare.isEnabled = !busy
            btnPen.isEnabled = !busy
            btnCancel.isEnabled = !busy
            btnSave.alpha = if (busy) 0.45f else 1f
            btnCopy.alpha = if (busy) 0.45f else 1f
            btnShare.alpha = if (busy) 0.45f else 1f
        }

        // Copy: ultra-fast bullet copy (<2ms instant if unedited & pre-cached, ~15-35ms SIMD JPEG92 if edited!)
        btnCopy.setOnClickListener {
            if (isExportInProgress) return@setOnClickListener
            val hadEdits = cropImageView.hasUnsavedChanges()
            val appContext = applicationContext

            // Fast Path A (<2ms): Unedited screenshot already pre-encoded to FileProvider cacheDir/shared/!
            val preReadyUri = if (!hadEdits) readyUneditedClipboardUri else null
            if (preReadyUri != null) {
                try {
                    val cm = appContext.getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                    if (cm != null) {
                        usedReadyUriForClipboard = true
                        cm.setPrimaryClip(ClipData.newUri(appContext.contentResolver, "Screenshot", preReadyUri))
                        // Android 13+ already displays the system clipboard popup — avoid duplicate app Toast!
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            Toast.makeText(appContext, appContext.getString(R.string.popup_screenshot_copied), Toast.LENGTH_SHORT).show()
                        }
                        fastExit()
                        return@setOnClickListener
                    }
                } catch (e: Exception) {
                    usedReadyUriForClipboard = false
                    Log.w(TAG, "Fast clipboard pre-cached URI fallback: ${e.message}")
                }
            }

            // Fast Path B (~15-40ms): Render + SIMD JPEG92 on dedicated high-priority copyExecutor;
            // put onto clipboard FIRST and defer all file/MediaStore cleanup until AFTER clipboard succeeds!
            val snapshot = cropImageView.createExportSnapshot() ?: return@setOnClickListener
            setExportBusy(true)
            val uriToDelete = replaceUriOnSave
            val tokenToSupersede = saveToken
            copyExecutor.execute {
                var cropped: Bitmap? = null
                var clipUri: Uri? = null
                var writtenFileName: String? = null
                try {
                    cropped = cropImageView.renderExportSnapshot(snapshot)
                    if (cropped != null) {
                        val (uri, fname) = writeFastClipboardJpeg(appContext, cropped)
                        clipUri = uri
                        writtenFileName = fname
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error copying edited screenshot to clipboard", e)
                } finally {
                    if (cropped != null && cropped !== snapshot.source && !cropped.isRecycled) {
                        try { cropped.recycle() } catch (_: Exception) {}
                    }
                }
                val finalUri = clipUri
                mainHandler.post {
                    var copiedOk = false
                    if (finalUri != null) {
                        try {
                            val cm = appContext.getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newUri(appContext.contentResolver, "Screenshot", finalUri))
                                copiedOk = true
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "ClipboardManager.setPrimaryClip failed in editor", e)
                        }
                    }
                    // On Android 13+, only show Toast on failure (system clipboard card already confirms copy!)
                    if (!copiedOk || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(
                            appContext,
                            appContext.getString(if (copiedOk) R.string.popup_screenshot_copied else R.string.popup_screenshot_copy_failed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    if (!isFinishing && !isDestroyed) {
                        if (copiedOk) fastExit() else setExportBusy(false)
                    }
                    // Prune old clipboard cache ONLY — NEVER delete the saved Gallery screenshot on Copy!
                    // (Deleting the original without saving the edited copy causes permanent data loss once clipboard changes.)
                    if (copiedOk) {
                        exportExecutor.execute {
                            pruneOldClipboardCache(appContext, writtenFileName)
                        }
                    }
                }
            }
        }

        // Save: render cropped bitmap AND write to MediaStore off the Main Thread; report real outcome!
        btnSave.setOnClickListener {
            if (isExportInProgress) return@setOnClickListener
            val snapshot = cropImageView.createExportSnapshot() ?: return@setOnClickListener
            setExportBusy(true)
            val uriToDelete = replaceUriOnSave
            val tokenToSupersede = saveToken
            val appContext = applicationContext
            ThreeFingerAccessibilityService.markOwnScreenshotSave()
            exportExecutor.execute {
                var cropped: Bitmap? = null
                var savedUri: Uri? = null
                try {
                    cropped = cropImageView.renderExportSnapshot(snapshot)
                    if (cropped != null) {
                        savedUri = saveBitmapToGallery(appContext, cropped)
                        if (savedUri != null) {
                            // Only supersede / delete the pre-edit original AFTER the new save actually succeeded!
                            if (uriToDelete != null) {
                                try { appContext.contentResolver.delete(uriToDelete, null, null) } catch (_: Exception) {}
                            } else if (tokenToSupersede > 0L) {
                                markTokenSuperseded(tokenToSupersede)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error saving cropped screenshot", e)
                } finally {
                    ThreeFingerAccessibilityService.finishOwnScreenshotSave(2000L)
                    if (cropped != null && cropped !== snapshot.source && !cropped.isRecycled) {
                        try { cropped.recycle() } catch (_: Exception) {}
                    }
                }
                val ok = savedUri != null
                mainHandler.post {
                    if (ok) {
                        val lateUri = replaceUriOnSave
                        replaceUriOnSave = null
                        if (lateUri != null && lateUri != uriToDelete) {
                            exportExecutor.execute {
                                try { appContext.contentResolver.delete(lateUri, null, null) } catch (_: Exception) {}
                            }
                        }
                    }
                    Toast.makeText(
                        appContext,
                        if (ok) appContext.getString(R.string.editor_saved) else appContext.getString(R.string.editor_save_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                    if (!isFinishing && !isDestroyed) {
                        if (ok) {
                            fastExit()
                        } else {
                            setExportBusy(false)
                        }
                    }
                }
            }
        }

        // Share: render + save (with FileProvider fallback inside cacheDir/shared/) off Main Thread
        btnShare.setOnClickListener {
            if (isExportInProgress) return@setOnClickListener
            val snapshot = cropImageView.createExportSnapshot() ?: return@setOnClickListener
            setExportBusy(true)
            val uriToDelete = replaceUriOnSave
            val tokenToSupersede = saveToken
            val appContext = applicationContext
            ThreeFingerAccessibilityService.markOwnScreenshotSave()
            exportExecutor.execute {
                var cropped: Bitmap? = null
                var galleryUri: Uri? = null
                var shareUri: Uri? = null
                try {
                    cropped = cropImageView.renderExportSnapshot(snapshot)
                    if (cropped != null) {
                        galleryUri = saveBitmapToGallery(appContext, cropped)
                        if (galleryUri != null) {
                            if (uriToDelete != null) {
                                try { appContext.contentResolver.delete(uriToDelete, null, null) } catch (_: Exception) {}
                            } else if (tokenToSupersede > 0L) {
                                markTokenSuperseded(tokenToSupersede)
                            }
                            shareUri = galleryUri
                        } else {
                            shareUri = writeShareCacheFile(appContext, cropped)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error preparing screenshot for sharing", e)
                } finally {
                    ThreeFingerAccessibilityService.finishOwnScreenshotSave(2000L)
                    if (cropped != null && cropped !== snapshot.source && !cropped.isRecycled) {
                        try { cropped.recycle() } catch (_: Exception) {}
                    }
                }
                val finalUri = shareUri
                val replacedGallery = galleryUri != null
                mainHandler.post {
                    if (replacedGallery) {
                        val lateUri = replaceUriOnSave
                        replaceUriOnSave = null
                        if (lateUri != null && lateUri != uriToDelete) {
                            exportExecutor.execute {
                                try { appContext.contentResolver.delete(lateUri, null, null) } catch (_: Exception) {}
                            }
                        }
                    }
                    if (isFinishing || isDestroyed) return@post
                    if (finalUri != null) {
                        try {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/jpeg"
                                putExtra(Intent.EXTRA_STREAM, finalUri)
                                clipData = ClipData.newRawUri("screenshot", finalUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            val chooser = Intent.createChooser(shareIntent, getString(R.string.editor_share_chooser)).apply {
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(chooser)
                            fastExit()
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed launching share chooser", e)
                            setExportBusy(false)
                            Toast.makeText(appContext, getString(R.string.editor_share_failed), Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        setExportBusy(false)
                        Toast.makeText(appContext, getString(R.string.editor_share_failed), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun writeFastClipboardJpeg(context: Context, bitmap: Bitmap): Pair<Uri?, String?> {
        return try {
            val shareDir = File(context.cacheDir, "shared").apply { mkdirs() }
            val file = File(shareDir, "clip_edit_${System.currentTimeMillis()}.jpg")
            val ok = java.io.BufferedOutputStream(FileOutputStream(file), 65536).use { out ->
                val compressed = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                out.flush()
                compressed
            }
            if (!ok) {
                try { file.delete() } catch (_: Exception) {}
                return Pair(null, null)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            Pair(uri, file.name)
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing fast clipboard JPEG file", e)
            Pair(null, null)
        }
    }

    private fun pruneOldClipboardCache(context: Context, keepFileName: String?) {
        try {
            val shareDir = File(context.cacheDir, "shared")
            if (!shareDir.exists()) return
            shareDir.listFiles { _, name ->
                (name.startsWith("clip_edit_") || name.startsWith("editor_ready_")) && name != keepFileName
            }?.sortedByDescending { it.lastModified() }
                ?.drop(1)
                ?.forEach { try { it.delete() } catch (_: Exception) {} }
        } catch (_: Exception) {}
    }

    private fun writeShareCacheFile(context: Context, bitmap: Bitmap): Uri? {
        return try {
            val shareDir = File(context.cacheDir, "shared").apply { mkdirs() }
            val file = File(shareDir, "shared_edit_${System.currentTimeMillis()}.jpg")
            shareDir.listFiles { _, name -> name.startsWith("shared_edit_") && name != file.name }?.forEach {
                try { it.delete() } catch (_: Exception) {}
            }
            val ok = FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (!ok) {
                try { file.delete() } catch (_: Exception) {}
                return null
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing fallback share file", e)
            null
        }
    }

    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap): Uri? {
        ThreeFingerAccessibilityService.markOwnScreenshotSave()
        val filename = "Screenshot_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Screenshots")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null

        try {
            val ok = context.contentResolver.openOutputStream(uri)?.use { stream ->
                val compressed = bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
                stream.flush()
                compressed
            } ?: throw IllegalStateException("openOutputStream returned null for $uri")

            if (!ok) {
                throw IllegalStateException("Bitmap.compress returned false")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
        } catch (e: Exception) {
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }

        ThreeFingerAccessibilityService.markOwnScreenshotSave()
        return uri
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun fastExit() {
        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        recreationBackupPath?.let { outState.putString(KEY_RECREATE_BACKUP_PATH, it) }
        if (saveToken != 0L) outState.putLong(KEY_SAVED_TOKEN, saveToken)
        replaceUriOnSave?.let { outState.putString(KEY_REPLACE_URI, it.toString()) }
    }

    override fun onDestroy() {
        super.onDestroy()
        discardDialog?.dismiss()
        discardDialog = null
        val isLatestInstance = (activeInstance?.get() === this)
        if (isLatestInstance) {
            activeInstance = null
        }
        if (isFinishing) {
            val backup = recreationBackupPath
            recreationBackupPath = null
            // Keep file intact if it was just copied to Clipboard so target apps can paste it cleanly!
            if (backup != null && !usedReadyUriForClipboard) {
                exportExecutor.execute {
                    try { File(backup).delete() } catch (_: Exception) {}
                }
            }
        }
        if (::cropImageView.isInitialized) {
            cropImageView.releaseResources()
        }
        // Only clear pendingBitmap if it still references our own bitmap (never clobber a newer launched editor!)
        if (pendingBitmap === originalBitmap) {
            pendingBitmap = null
            pendingReplaceUri = null
            clearPendingRunnable?.let { mainHandler.removeCallbacks(it) }
        }
        originalBitmap = null
    }
}
