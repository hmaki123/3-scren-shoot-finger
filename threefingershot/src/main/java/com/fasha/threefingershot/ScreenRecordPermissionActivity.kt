package com.fasha.threefingershot

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log

import java.util.concurrent.atomic.AtomicLong

/**
 * Transparent 0ms permission trampoline that obtains the MediaProjection token
 * and immediately forwards it to ThreeFingerAccessibilityService / ScreenRecorderService.
 * Guarantees the callback is always invoked (even on system kill or cancellation)
 * so the region overlay is never stranded invisible.
 */
class ScreenRecordPermissionActivity : Activity() {

    companion object {
        private const val TAG = "ScreenRecordPermAct"
        private const val REQ_MEDIA_PROJECTION = 7401
        private const val KEY_REQUESTED = "key_projection_requested"
        private const val KEY_CALLBACK_TOKEN = "key_callback_token"
        private const val KEY_INSTANCE_TOKEN = "key_instance_token"
        const val EXTRA_IS_LANDSCAPE = "extra_is_landscape"

        private val callbackLock = Any()
        private val instanceSeq = AtomicLong(0L)
        private var callbackSeq = 0L
        private var activeCallbackOwnerToken = 0L
        private var activeCallback: ((Int, Intent?) -> Unit)? = null

        var onPermissionResult: ((Int, Intent?) -> Unit)?
            get() = synchronized(callbackLock) { activeCallback }
            set(value) {
                synchronized(callbackLock) {
                    callbackSeq++
                    activeCallback = value
                    activeCallbackOwnerToken = 0L
                }
            }
    }

    private var resultDispatched = false
    private var projectionRequested = false
    private var callbackToken = 0L
    private var instanceToken = 0L

    private fun dispatchResultOnce(resultCode: Int, data: Intent?) {
        if (resultDispatched) return
        resultDispatched = true
        val cb = synchronized(callbackLock) {
            if (callbackToken == callbackSeq && activeCallbackOwnerToken == instanceToken) {
                val current = activeCallback
                activeCallback = null
                activeCallbackOwnerToken = 0L
                current
            } else {
                null
            }
        }
        cb?.invoke(resultCode, data)
    }

    private fun finishWithoutAnimation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
            finish()
        } else {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_INSTANCE_TOKEN)) {
            instanceToken = savedInstanceState.getLong(KEY_INSTANCE_TOKEN, 0L)
            callbackToken = savedInstanceState.getLong(KEY_CALLBACK_TOKEN, 0L)
        } else {
            instanceToken = instanceSeq.incrementAndGet()
            synchronized(callbackLock) {
                callbackToken = callbackSeq
                activeCallbackOwnerToken = instanceToken
            }
        }
        if (intent?.getBooleanExtra(EXTRA_IS_LANDSCAPE, false) == true) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        projectionRequested = savedInstanceState?.getBoolean(KEY_REQUESTED, false) == true
        if (projectionRequested) return

        projectionRequested = true
        try {
            ThreeFingerAccessibilityService.instance?.startAutoConfirmMediaProjectionWatcher()
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                @Suppress("DEPRECATION")
                mpm.createScreenCaptureIntent()
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            val noAnimOpts = ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
            @Suppress("DEPRECATION")
            startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION, noAnimOpts)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request MediaProjection", e)
            dispatchResultOnce(RESULT_CANCELED, null)
            finishWithoutAnimation()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_REQUESTED, projectionRequested)
        outState.putLong(KEY_CALLBACK_TOKEN, callbackToken)
        outState.putLong(KEY_INSTANCE_TOKEN, instanceToken)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            dispatchResultOnce(resultCode, data)
        }
        finishWithoutAnimation()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations && !resultDispatched) {
            dispatchResultOnce(RESULT_CANCELED, null)
        }
        super.onDestroy()
    }
}
