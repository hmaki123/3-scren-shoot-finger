package com.fasha.threefingershot

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Unified, lightweight haptic feedback helper for instant copy confirmations across the entire app
 * (floating preview copy, CropScreenshotActivity copy, Smart Lens copy, and MainActivity copy).
 */
object HapticFeedbackHelper {

    private const val LIGHT_COPY_DURATION_MS = 14L
    private const val LIGHT_COPY_AMPLITUDE = 90

    @Volatile
    private var cachedVibrator: Vibrator? = null

    private fun getVibrator(context: Context): Vibrator? {
        cachedVibrator?.let { return it }
        val appCtx = context.applicationContext ?: context
        val vib = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Throwable) {
            null
        }
        if (vib != null) {
            cachedVibrator = vib
        }
        return vib
    }

    /**
     * Plays a crisp, subtle light haptic pulse ("hiptic khafif") whenever a screenshot or text is copied.
     * Safe to invoke from any background thread; never throws if hardware lacks a vibrator.
     */
    fun playLightCopyHaptic(context: Context) {
        try {
            val vib = getVibrator(context) ?: return
            if (!vib.hasVibrator()) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = when {
                    vib.hasAmplitudeControl() ->
                        VibrationEffect.createOneShot(LIGHT_COPY_DURATION_MS, LIGHT_COPY_AMPLITUDE)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                        VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                    else ->
                        VibrationEffect.createOneShot(LIGHT_COPY_DURATION_MS, VibrationEffect.DEFAULT_AMPLITUDE)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    vib.vibrate(
                        effect,
                        VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
                    )
                } else {
                    vib.vibrate(effect)
                }
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(LIGHT_COPY_DURATION_MS)
            }
        } catch (_: Throwable) {
        }
    }
}
