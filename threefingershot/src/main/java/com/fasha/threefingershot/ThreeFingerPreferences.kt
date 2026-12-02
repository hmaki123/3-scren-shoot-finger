package com.fasha.threefingershot

import android.content.Context
import android.content.Intent
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

/**
 * Zero-overhead, 100% cross-process consistent user preferences.
 *
 * Uses volatile in-memory caching for `:main` hot paths (0 disk reads during touch, swipe,
 * or volume-key events!) backed by an atomic Properties file in `filesDir` (with one-time
 * automatic migration from legacy SharedPreferences) so `:settings` (MainActivity) and `:main`
 * (ThreeFingerAccessibilityService) NEVER suffer from Android's per-process SharedPreferences cache staleness.
 */
object ThreeFingerPreferences {

    const val PREFS_NAME = "fasha_user_settings"
    private const val PROPS_FILE_NAME = "fasha_user_settings.properties"
    const val ACTION_SETTINGS_CHANGED = "com.fasha.threefingershot.ACTION_SETTINGS_CHANGED"

    private const val KEY_SMART_LENS_SWIPE_UP = "smart_lens_swipe_up_enabled"
    private const val KEY_VOLUME_SHORTCUT = "volume_shortcut_enabled"
    private const val KEY_SECRET_CAMERA = "secret_camera_enabled"
    private const val KEY_SECRET_VIB_QUIET = "secret_camera_vib_quiet"
    private const val KEY_SECRET_SAVE_MODE = "secret_camera_save_mode"
    private const val KEY_SECRET_TREE_URI = "secret_camera_tree_uri"
    private const val KEY_SECRET_FOLDER_LABEL = "secret_camera_folder_label"
    private const val KEY_SHUTTER_SOUND = "shutter_sound_enabled"
    private const val KEY_PREVIEW_DURATION_MS = "preview_duration_ms"
    private const val KEY_LIGHT_THEME = "app_light_theme"
    private const val KEY_APP_LANGUAGE = "app_language_code"

    const val SAVE_MODE_PRIVATE = "private"
    const val SAVE_MODE_CUSTOM = "custom"
    const val SAVE_MODE_GALLERY = "gallery"

    const val DEFAULT_PREVIEW_DURATION_MS = 4000L

    private val diskLock = Any()

    @Volatile private var loaded = false
    @Volatile var smartLensSwipeUpEnabled: Boolean = true
        private set
    // Default OFF for 0ms native volume keys & zero permanent AccessibilityInputFilter overhead!
    @Volatile var volumeShortcutEnabled: Boolean = false
        private set
    // Default OFF to avoid accidental lockscreen recordings & fake screen-off MediaSession conflicts!
    @Volatile var secretCameraEnabled: Boolean = false
        private set
    @Volatile var secretVibrationQuiet: Boolean = false
        private set
    /** Where Quick Lockscreen Camera saves videos: "private" (hidden .nomedia vault), "custom" (SAF folder), or "gallery" (DCIM/Camera). */
    @Volatile var secretCameraSaveMode: String = SAVE_MODE_PRIVATE
        private set
    @Volatile var secretCameraTreeUri: String = ""
        private set
    @Volatile var secretCameraFolderLabel: String = ""
        private set
    @Volatile var shutterSoundEnabled: Boolean = true
        private set
    @Volatile var previewDurationMs: Long = DEFAULT_PREVIEW_DURATION_MS
        private set
    @Volatile var isLightTheme: Boolean = false
        private set
    /** Empty string = follow device locale; "ar" = Arabic; "en" = English. */
    @Volatile var appLanguage: String = ""
        private set

    fun isArabicUi(context: Context): Boolean {
        ensureLoaded(context)
        val lang = appLanguage
        return when {
            lang.equals("ar", ignoreCase = true) -> true
            lang.equals("en", ignoreCase = true) -> false
            else -> java.util.Locale.getDefault().language.startsWith("ar", ignoreCase = true)
        }
    }

    fun createLocalizedContext(base: Context): Context {
        reloadFromDisk(base)
        val lang = appLanguage
        if (lang.isBlank()) return base
        val locale = if (lang.equals("ar", ignoreCase = true)) java.util.Locale("ar") else java.util.Locale.ENGLISH
        val cfg = android.content.res.Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        cfg.setLayoutDirection(locale)
        return base.createConfigurationContext(cfg)
    }

    fun ensureLoaded(context: Context) {
        if (loaded) return
        reloadFromDisk(context)
    }

    fun reloadFromDisk(context: Context) {
        synchronized(diskLock) {
            try {
                val appCtx = context.applicationContext
                val propsFile = File(appCtx.filesDir, PROPS_FILE_NAME)
                if (propsFile.exists()) {
                    val props = Properties()
                    FileInputStream(propsFile).use { props.load(it) }
                    smartLensSwipeUpEnabled = props.getProperty(KEY_SMART_LENS_SWIPE_UP)?.toBooleanStrictOrNull() ?: true
                    volumeShortcutEnabled = props.getProperty(KEY_VOLUME_SHORTCUT)?.toBooleanStrictOrNull() ?: false
                    secretCameraEnabled = props.getProperty(KEY_SECRET_CAMERA)?.toBooleanStrictOrNull() ?: false
                    secretVibrationQuiet = props.getProperty(KEY_SECRET_VIB_QUIET)?.toBooleanStrictOrNull() ?: false
                    secretCameraSaveMode = normalizeSaveMode(props.getProperty(KEY_SECRET_SAVE_MODE))
                    secretCameraTreeUri = props.getProperty(KEY_SECRET_TREE_URI) ?: ""
                    secretCameraFolderLabel = props.getProperty(KEY_SECRET_FOLDER_LABEL) ?: ""
                    shutterSoundEnabled = props.getProperty(KEY_SHUTTER_SOUND)?.toBooleanStrictOrNull() ?: true
                    previewDurationMs = (props.getProperty(KEY_PREVIEW_DURATION_MS)?.toLongOrNull() ?: DEFAULT_PREVIEW_DURATION_MS)
                        .coerceIn(2000L, 6000L)
                    isLightTheme = props.getProperty(KEY_LIGHT_THEME)?.toBooleanStrictOrNull() ?: false
                    appLanguage = props.getProperty(KEY_APP_LANGUAGE) ?: ""
                    loaded = true
                    return
                }

                // One-time migration from legacy SharedPreferences
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                smartLensSwipeUpEnabled = prefs.getBoolean(KEY_SMART_LENS_SWIPE_UP, true)
                volumeShortcutEnabled = prefs.getBoolean(KEY_VOLUME_SHORTCUT, false)
                secretCameraEnabled = prefs.getBoolean(KEY_SECRET_CAMERA, false)
                secretVibrationQuiet = prefs.getBoolean(KEY_SECRET_VIB_QUIET, false)
                secretCameraSaveMode = normalizeSaveMode(prefs.getString(KEY_SECRET_SAVE_MODE, SAVE_MODE_PRIVATE))
                secretCameraTreeUri = prefs.getString(KEY_SECRET_TREE_URI, "") ?: ""
                secretCameraFolderLabel = prefs.getString(KEY_SECRET_FOLDER_LABEL, "") ?: ""
                shutterSoundEnabled = prefs.getBoolean(KEY_SHUTTER_SOUND, true)
                previewDurationMs = prefs.getLong(KEY_PREVIEW_DURATION_MS, DEFAULT_PREVIEW_DURATION_MS)
                    .coerceIn(2000L, 6000L)
                isLightTheme = prefs.getBoolean(KEY_LIGHT_THEME, false)
                appLanguage = prefs.getString(KEY_APP_LANGUAGE, "") ?: ""
                loaded = true
                persistPropertiesLocked(appCtx)
            } catch (_: Throwable) {}
        }
    }

    fun setSmartLensSwipeUpEnabled(context: Context, enabled: Boolean) {
        ensureLoaded(context)
        smartLensSwipeUpEnabled = enabled
        persistAndNotify(context, notifyService = true)
    }

    fun setVolumeShortcutEnabled(context: Context, enabled: Boolean) {
        ensureLoaded(context)
        volumeShortcutEnabled = enabled
        persistAndNotify(context, notifyService = true)
    }

    fun setSecretCameraEnabled(context: Context, enabled: Boolean) {
        ensureLoaded(context)
        secretCameraEnabled = enabled
        persistAndNotify(context, notifyService = true)
    }

    fun setSecretVibrationQuiet(context: Context, quiet: Boolean) {
        ensureLoaded(context)
        secretVibrationQuiet = quiet
        persistAndNotify(context, notifyService = true)
    }

    private fun normalizeSaveMode(raw: String?): String = when (raw) {
        SAVE_MODE_PRIVATE, SAVE_MODE_CUSTOM, SAVE_MODE_GALLERY -> raw
        else -> SAVE_MODE_PRIVATE
    }

    fun setSecretCameraSaveMode(context: Context, mode: String) {
        ensureLoaded(context)
        secretCameraSaveMode = normalizeSaveMode(mode)
        persistAndNotify(context, notifyService = true)
    }

    fun setSecretCameraCustomFolder(context: Context, treeUri: String, folderLabel: String) {
        ensureLoaded(context)
        secretCameraTreeUri = treeUri
        secretCameraFolderLabel = folderLabel
        if (treeUri.isNotBlank()) {
            secretCameraSaveMode = SAVE_MODE_CUSTOM
        }
        persistAndNotify(context, notifyService = true)
    }

    fun setShutterSoundEnabled(context: Context, enabled: Boolean) {
        ensureLoaded(context)
        shutterSoundEnabled = enabled
        persistAndNotify(context, notifyService = true)
    }

    fun setPreviewDurationMs(context: Context, durationMs: Long) {
        ensureLoaded(context)
        previewDurationMs = durationMs.coerceIn(2000L, 6000L)
        persistAndNotify(context, notifyService = true)
    }

    fun setLightTheme(context: Context, light: Boolean) {
        ensureLoaded(context)
        isLightTheme = light
        persistAndNotify(context, notifyService = true)
    }

    fun setAppLanguage(context: Context, langCode: String) {
        ensureLoaded(context)
        appLanguage = langCode
        persistAndNotify(context, notifyService = true)
    }

    fun cyclePreviewDurationMs(context: Context): Long {
        ensureLoaded(context)
        val next = when (previewDurationMs) {
            2000L -> 4000L
            4000L -> 6000L
            else -> 2000L
        }
        previewDurationMs = next
        persistAndNotify(context, notifyService = true)
        return next
    }

    private fun persistAndNotify(context: Context, notifyService: Boolean) {
        val appCtx = context.applicationContext
        synchronized(diskLock) {
            loaded = true
            persistPropertiesLocked(appCtx)
        }
        if (notifyService) {
            notifyChanged(appCtx)
        }
    }

    private fun persistPropertiesLocked(appCtx: Context) {
        try {
            val props = Properties().apply {
                setProperty(KEY_SMART_LENS_SWIPE_UP, smartLensSwipeUpEnabled.toString())
                setProperty(KEY_VOLUME_SHORTCUT, volumeShortcutEnabled.toString())
                setProperty(KEY_SECRET_CAMERA, secretCameraEnabled.toString())
                setProperty(KEY_SECRET_VIB_QUIET, secretVibrationQuiet.toString())
                setProperty(KEY_SECRET_SAVE_MODE, secretCameraSaveMode)
                setProperty(KEY_SECRET_TREE_URI, secretCameraTreeUri)
                setProperty(KEY_SECRET_FOLDER_LABEL, secretCameraFolderLabel)
                setProperty(KEY_SHUTTER_SOUND, shutterSoundEnabled.toString())
                setProperty(KEY_PREVIEW_DURATION_MS, previewDurationMs.toString())
                setProperty(KEY_LIGHT_THEME, isLightTheme.toString())
                setProperty(KEY_APP_LANGUAGE, appLanguage)
            }
            val target = File(appCtx.filesDir, PROPS_FILE_NAME)
            val tmp = File(appCtx.filesDir, "$PROPS_FILE_NAME.tmp")
            FileOutputStream(tmp).use { props.store(it, null) }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { props.store(it, null) }
                tmp.delete()
            }
        } catch (_: Throwable) {}
    }

    private fun notifyChanged(appCtx: Context) {
        try {
            appCtx.sendBroadcast(
                Intent(ACTION_SETTINGS_CHANGED).apply {
                    setPackage(appCtx.packageName)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Throwable) {}
    }
}
