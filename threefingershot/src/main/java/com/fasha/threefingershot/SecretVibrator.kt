package com.fasha.threefingershot

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

object SecretVibrator {
    private const val TAG = "SecretVibrator"

    fun vibrate(context: Context, started: Boolean) {
        try {
            ThreeFingerPreferences.ensureLoaded(context)
            val quietMode = ThreeFingerPreferences.secretVibrationQuiet

            val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }

            if (vib == null || !vib.hasVibrator()) {
                Log.w(TAG, "Device has no vibrator available")
                return
            }

            val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (quietMode) {
                    // Discreet silent desk pulse: felt clearly in hand, near-silent on hard surfaces
                    if (started) {
                        VibrationEffect.createOneShot(75L, 115)
                    } else {
                        VibrationEffect.createWaveform(
                            longArrayOf(0, 55, 65, 55),
                            intArrayOf(0, 115, 0, 115),
                            -1
                        )
                    }
                } else {
                    // Pocket-ready unmistakable confirmation pulse
                    if (started) {
                        VibrationEffect.createOneShot(260L, 255)
                    } else {
                        VibrationEffect.createWaveform(
                            longArrayOf(0, 140, 90, 140),
                            intArrayOf(0, 255, 0, 255),
                            -1
                        )
                    }
                }
            } else null

            val usageAttr = if (quietMode) AudioAttributes.USAGE_ASSISTANCE_SONIFICATION else AudioAttributes.USAGE_ALARM
            val audioAttrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(usageAttr)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val vibUsage = if (quietMode) VibrationAttributes.USAGE_TOUCH else VibrationAttributes.USAGE_ALARM
                val attrs = VibrationAttributes.createForUsage(vibUsage)
                if (effect != null) {
                    vib.vibrate(effect, attrs)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val attrs = VibrationAttributes.Builder(audioAttrs).build()
                if (effect != null) {
                    vib.vibrate(effect, attrs)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (effect != null) {
                    @Suppress("DEPRECATION")
                    vib.vibrate(effect, audioAttrs)
                }
            } else {
                @Suppress("DEPRECATION")
                if (started) vib.vibrate(if (quietMode) 75L else 260L, audioAttrs)
                else vib.vibrate(longArrayOf(0, 140, 90, 140), -1, audioAttrs)
            }
            Log.w(TAG, "Secret Camera vibration fired (started=$started, quiet=$quietMode)")
        } catch (e: Exception) {
            Log.e(TAG, "Error in SecretVibrator.vibrate", e)
        }
    }
}
