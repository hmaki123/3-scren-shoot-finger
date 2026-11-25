package com.fasha.threefingershot

import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AppCompatDelegate

/**
 * Zero-overhead user preferences with volatile in-memory caching for `:main` hot paths
 * (0 disk reads during touch, swipe, or volume-key events!).
 */
object ThreeFingerPreferences {

    const val PREFS_NAME = "fasha_user_settings"
    const val ACTION_SETTINGS_CHANGED = "com.fasha.threefingershot.ACTION_SETTINGS_CHANGED"

    private const val KEY_SMART_LENS_SWIPE_UP = "smart_lens_swipe_up_enabled"
    private const val KEY_VOLUME_SHORTCUT = "volume_shortcut_enabled"
    private const val KEY_SECRET_CAMERA = "secret_camera_enabled"
    private const val KEY_SECRET_VIB_QUIET = "secret_camera_vib_quiet"
    private const val KEY_SHUTTER_SOUND = "shutter_sound_enabled"
    private const val KEY_PREVIEW_DURATION_MS = "preview_duration_ms"
    private const val KEY_THEME_MODE = "app_theme_mode"

    const val DEFAULT_PREVIEW_DURATION_MS = 4000L

    /** Follow phone's system Light/Dark setting (default). */
    const val THEME_SYSTEM = 0
    /** Force crisp Light Mode. */
    const val THEME_LIGHT = 1
    /** Force Obsidian Dark Mode. */
    const val THEME_DARK = 2

    @Volatile private var loaded = false
    @Volatile var smartLensSwipeUpEnabled: Boolean = true
        private set
    @Volatile var volumeShortcutEnabled: Boolean = true
        private set
    /**
     * Disabled by default so idle phones enter Deep Sleep / Deep Doze normally overnight
     * without holding a silent AudioTrack/MediaSession wakelock unless the user opts in.
     */
    @Volatile var secretCameraEnabled: Boolean = false
        private set
    @Volatile var secretVibrationQuiet: Boolean = false
        private set
    @Volatile var shutterSoundEnabled: Boolean = true
        private set
    @Volatile var previewDurationMs: Long = DEFAULT_PREVIEW_DURATION_MS
        private set
    @Volatile var themeMode: Int = THEME_SYSTEM
        private set

    fun ensureLoaded(context: Context) {
        if (loaded) return
        reloadFromDisk(context)
    }

    fun reloadFromDisk(context: Context) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            smartLensSwipeUpEnabled = prefs.getBoolean(KEY_SMART_LENS_SWIPE_UP, true)
            volumeShortcutEnabled = prefs.getBoolean(KEY_VOLUME_SHORTCUT, true)
            secretCameraEnabled = prefs.getBoolean(KEY_SECRET_CAMERA, false)
            secretVibrationQuiet = prefs.getBoolean(KEY_SECRET_VIB_QUIET, false)
            shutterSoundEnabled = prefs.getBoolean(KEY_SHUTTER_SOUND, true)
            previewDurationMs = prefs.getLong(KEY_PREVIEW_DURATION_MS, DEFAULT_PREVIEW_DURATION_MS)
                .coerceIn(2000L, 6000L)
            themeMode = prefs.getInt(KEY_THEME_MODE, THEME_SYSTEM).coerceIn(THEME_SYSTEM, THEME_DARK)
            loaded = true
        } catch (_: Throwable) {}
    }

    fun setSmartLensSwipeUpEnabled(context: Context, enabled: Boolean) {
        smartLensSwipeUpEnabled = enabled
        saveBooleanAndNotify(context, KEY_SMART_LENS_SWIPE_UP, enabled)
    }

    fun setVolumeShortcutEnabled(context: Context, enabled: Boolean) {
        volumeShortcutEnabled = enabled
        saveBooleanAndNotify(context, KEY_VOLUME_SHORTCUT, enabled)
    }

    fun setSecretCameraEnabled(context: Context, enabled: Boolean) {
        secretCameraEnabled = enabled
        saveBooleanAndNotify(context, KEY_SECRET_CAMERA, enabled)
    }

    fun setSecretVibrationQuiet(context: Context, quiet: Boolean) {
        secretVibrationQuiet = quiet
        saveBooleanAndNotify(context, KEY_SECRET_VIB_QUIET, quiet)
    }

    fun setShutterSoundEnabled(context: Context, enabled: Boolean) {
        shutterSoundEnabled = enabled
        saveBooleanAndNotify(context, KEY_SHUTTER_SOUND, enabled)
    }

    fun cyclePreviewDurationMs(context: Context): Long {
        ensureLoaded(context)
        val next = when (previewDurationMs) {
            2000L -> 4000L
            4000L -> 6000L
            else -> 2000L
        }
        previewDurationMs = next
        try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_PREVIEW_DURATION_MS, next)
                .apply()
        } catch (_: Throwable) {}
        notifyChanged(context)
        return next
    }

    fun setThemeMode(context: Context, mode: Int) {
        val clamped = mode.coerceIn(THEME_SYSTEM, THEME_DARK)
        themeMode = clamped
        loaded = true
        try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_THEME_MODE, clamped)
                .apply()
        } catch (_: Throwable) {}
        applyThemeMode(clamped)
        notifyChanged(context)
    }

    fun cycleThemeMode(context: Context): Int {
        ensureLoaded(context)
        val next = when (themeMode) {
            THEME_SYSTEM -> THEME_LIGHT
            THEME_LIGHT -> THEME_DARK
            else -> THEME_SYSTEM
        }
        setThemeMode(context, next)
        return next
    }

    fun toAppCompatNightMode(mode: Int): Int = when (mode) {
        THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    fun applyThemeMode(mode: Int = themeMode) {
        try {
            AppCompatDelegate.setDefaultNightMode(toAppCompatNightMode(mode))
        } catch (_: Throwable) {}
    }

    private fun saveBooleanAndNotify(context: Context, key: String, value: Boolean) {
        loaded = true
        try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(key, value)
                .apply()
        } catch (_: Throwable) {}
        notifyChanged(context)
    }

    private fun notifyChanged(context: Context) {
        try {
            val appCtx = context.applicationContext
            appCtx.sendBroadcast(
                Intent(ACTION_SETTINGS_CHANGED).apply {
                    setPackage(appCtx.packageName)
                },
                AccessibilityHelper.PERMISSION_INTERNAL_CONTROL
            )
        } catch (_: Throwable) {}
    }
}
