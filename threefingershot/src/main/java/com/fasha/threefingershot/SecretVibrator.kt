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
                if (started) {
                    // 1 strong distinct pulse (350ms) to confirm recording started
                    VibrationEffect.createOneShot(350L, 255)
                } else {
                    // 2 distinct pulses to confirm recording stopped
                    VibrationEffect.createWaveform(
                        longArrayOf(0, 160, 100, 160),
                        intArrayOf(0, 255, 0, 255),
                        -1
                    )
                }
            } else null

            val audioAttrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(AudioAttributes.USAGE_ALARM)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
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
                if (started) vib.vibrate(350L, audioAttrs)
                else vib.vibrate(longArrayOf(0, 160, 100, 160), -1, audioAttrs)
            }
            Log.w(TAG, "Secret Camera vibration fired successfully (started=$started)")
        } catch (e: Exception) {
            Log.e(TAG, "Error in SecretVibrator.vibrate", e)
        }
    }
}
