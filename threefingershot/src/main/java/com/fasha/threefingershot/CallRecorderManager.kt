package com.fasha.threefingershot

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Lightweight cellular call state detector used to decide when volume-key chords should
 * trigger the phone's built-in dialer call-recording shortcut instead of taking a screenshot.
 * (Dead programmatic AudioRecord/MediaCodec call recording code has been removed.)
 */
object CallRecorderManager {

    @SuppressLint("MissingPermission")
    fun isCellularCallActive(context: Context): Boolean {
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

        if (hasPhoneState) {
            try {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                if (tm != null) {
                    @Suppress("DEPRECATION")
                    if (tm.callState == TelephonyManager.CALL_STATE_OFFHOOK) {
                        return true
                    }
                    val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                    @Suppress("DEPRECATION")
                    val subs = sm?.activeSubscriptionInfoList
                    if (subs != null) {
                        for (info in subs) {
                            @Suppress("DEPRECATION")
                            if (tm.createForSubscriptionId(info.subscriptionId).callState == TelephonyManager.CALL_STATE_OFFHOOK) {
                                return true
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        var audioMode = AudioManager.MODE_NORMAL
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioMode = am?.mode ?: AudioManager.MODE_NORMAL
            if (audioMode == AudioManager.MODE_IN_CALL) {
                return true
            }
        } catch (_: Throwable) {}

        // Optional Transsion OEM dialer state flags (safe no-op on other brands)
        if (DeviceCompatHelper.isTranssionDevice()) {
            try {
                val cr = context.contentResolver
                if (Settings.System.getInt(cr, "tran_os_dialer_is_calling", 0) == 1) return true
                if (Settings.System.getInt(cr, "tran_os_dialer_is_showing_incall_ui", 0) == 1) return true
                if (Settings.System.getInt(cr, "xos_incall_active", 0) == 1) return true
            } catch (_: Throwable) {}
        }

        if (hasPhoneState) {
            try {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (telecom?.isInCall == true && audioMode != AudioManager.MODE_IN_COMMUNICATION) {
                    return true
                }
            } catch (_: Throwable) {}
        }

        return false
    }
}
