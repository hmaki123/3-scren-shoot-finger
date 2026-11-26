package com.fasha.threefingershot

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import android.media.AudioAttributes
import android.media.AudioManager

/**
 * Pure-Kotlin snapshot of an active audio playback configuration used for
 * unit-testable discrimination between our screen-off silent keep-detect track
 * and external media players.
 */
data class PlaybackUsageSample(
    val usage: Int,
    val contentType: Int
)

object ScreenOffAudioPolicy {
    // Distinct content type for our 0-gain screen-off keep-detect AudioTrack;
    // USAGE_MEDIA routes it to STREAM_MUSIC so PhoneWindowManager/MediaSessionService
    // keeps hardware volume buttons active while the screen is dark, while
    // CONTENT_TYPE_SONIFICATION distinguishes it from music/video players.
    const val SILENT_TRACK_USAGE = AudioAttributes.USAGE_MEDIA
    const val SILENT_TRACK_CONTENT_TYPE = AudioAttributes.CONTENT_TYPE_SONIFICATION

    fun isExternalMediaPlaying(
        audioMode: Int,
        isMusicActive: Boolean,
        silentKeepAliveActive: Boolean,
        activeSamples: List<PlaybackUsageSample>
    ): Boolean {
        if (audioMode != AudioManager.MODE_NORMAL) {
            return true
        }
        val expectedOwnCount = if (silentKeepAliveActive) 1 else 0
        if (hasExternalMediaSample(activeSamples, expectedOwnCount)) {
            return true
        }
        // When our silent track is not playing, AudioManager.isMusicActive reflects real external audio directly.
        return !silentKeepAliveActive && isMusicActive
    }

    fun hasExternalMediaSample(
        activeSamples: List<PlaybackUsageSample>,
        expectedOwnCount: Int
    ): Boolean {
        var matchingOwnSignatureCount = 0
        for (sample in activeSamples) {
            if (sample.usage == AudioAttributes.USAGE_GAME ||
                sample.usage == AudioAttributes.USAGE_ALARM ||
                sample.usage == AudioAttributes.USAGE_ASSISTANT ||
                sample.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            ) {
                return true
            }
            if (sample.usage == AudioAttributes.USAGE_MEDIA) {
                if (sample.contentType != SILENT_TRACK_CONTENT_TYPE) {
                    return true
                }
                matchingOwnSignatureCount++
                if (matchingOwnSignatureCount > expectedOwnCount) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Returns true when the screen-off secret-camera volume listener needs (re-)arming:
     * heals whenever either the silent AudioTrack was stopped/suspended by AudioFlinger/Doze
     * OR the MediaSession is missing/inactive while screen is off and no external media is playing.
     */
    fun shouldRearmScreenOffCapture(
        screenInteractive: Boolean,
        externalMediaPlaying: Boolean,
        isRecording: Boolean,
        isInstaPayPaused: Boolean,
        silentTrackPlaying: Boolean,
        mediaSessionActive: Boolean
    ): Boolean {
        if (screenInteractive || isInstaPayPaused) return false
        if (externalMediaPlaying && !isRecording) return false
        return !silentTrackPlaying || !mediaSessionActive
    }
}

object SecretCameraTriggerPolicy {
    /**
     * Determines whether a Camera app should pass Volume Up through natively instead of triggering
     * Secret Camera. On the lockscreen, Face Unlock frequently opens the front camera briefly and
     * `currentTopPackage` may still hold a pre-lock Camera app; neither should block Secret Camera.
     */
    fun shouldBlockSecretTriggerForCameraApp(
        isLocked: Boolean,
        isInteractive: Boolean,
        isCameraTopPackage: Boolean,
        lastTopPackageChangeElapsed: Long,
        lastScreenOnElapsed: Long,
        otherCameraHardwareInUse: Boolean
    ): Boolean {
        if (!isInteractive) return false
        if (isLocked) {
            return isCameraTopPackage &&
                lastScreenOnElapsed > 0L &&
                lastTopPackageChangeElapsed >= lastScreenOnElapsed
        }
        return otherCameraHardwareInUse || isCameraTopPackage
    }
}

object SecretCameraRetryPolicy {
    const val MAX_OPEN_RETRIES = 10
    const val RETRY_DELAY_MS = 100L
    const val DISCONNECTED_BEFORE_START = -1

    fun shouldRetryAccessException(
        attempt: Int,
        sessionActive: Boolean,
        alreadyStarted: Boolean,
        reason: Int
    ): Boolean {
        if (!sessionActive || alreadyStarted || attempt >= MAX_OPEN_RETRIES) return false
        return reason == CameraAccessException.CAMERA_IN_USE ||
            reason == CameraAccessException.MAX_CAMERAS_IN_USE ||
            reason == CameraAccessException.CAMERA_DISCONNECTED ||
            reason == CameraAccessException.CAMERA_ERROR
    }

    fun shouldRetryStateFailure(
        attempt: Int,
        sessionActive: Boolean,
        alreadyStarted: Boolean,
        errorCode: Int
    ): Boolean {
        if (!sessionActive || alreadyStarted || attempt >= MAX_OPEN_RETRIES) return false
        return errorCode == DISCONNECTED_BEFORE_START ||
            errorCode == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
            errorCode == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ||
            errorCode == CameraDevice.StateCallback.ERROR_CAMERA_DEVICE ||
            errorCode == CameraDevice.StateCallback.ERROR_CAMERA_SERVICE
    }

    fun shouldRetrySessionFailure(
        attempt: Int,
        sessionActive: Boolean,
        alreadyStarted: Boolean
    ): Boolean {
        return sessionActive && !alreadyStarted && attempt < MAX_OPEN_RETRIES
    }
}

