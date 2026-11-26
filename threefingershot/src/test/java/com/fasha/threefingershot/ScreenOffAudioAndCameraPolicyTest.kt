package com.fasha.threefingershot

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import android.media.AudioAttributes
import android.media.AudioManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOffAudioAndCameraPolicyTest {

    @Test
    fun isExternalMediaPlaying_ignoresOwnSilentTrackOnly() {
        val ownOnly = listOf(
            PlaybackUsageSample(
                usage = ScreenOffAudioPolicy.SILENT_TRACK_USAGE,
                contentType = ScreenOffAudioPolicy.SILENT_TRACK_CONTENT_TYPE
            )
        )
        assertFalse(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = true, // true because our silent USAGE_MEDIA track is playing
                silentKeepAliveActive = true,
                activeSamples = ownOnly
            )
        )
        assertFalse(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = true,
                silentKeepAliveActive = true,
                activeSamples = emptyList()
            )
        )
    }

    @Test
    fun isExternalMediaPlaying_detectsExternalMediaAlongsideSilentTrack() {
        val ownAndSpotify = listOf(
            PlaybackUsageSample(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_SONIFICATION),
            PlaybackUsageSample(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC)
        )
        assertTrue(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = true,
                silentKeepAliveActive = true,
                activeSamples = ownAndSpotify
            )
        )

        val ownAndGame = listOf(
            PlaybackUsageSample(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_SONIFICATION),
            PlaybackUsageSample(AudioAttributes.USAGE_GAME, AudioAttributes.CONTENT_TYPE_UNKNOWN)
        )
        assertTrue(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = true,
                silentKeepAliveActive = true,
                activeSamples = ownAndGame
            )
        )

        val twoIdenticalMediaSonificationTracks = listOf(
            PlaybackUsageSample(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_SONIFICATION),
            PlaybackUsageSample(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_SONIFICATION)
        )
        assertTrue(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = true,
                silentKeepAliveActive = true,
                activeSamples = twoIdenticalMediaSonificationTracks
            )
        )
    }

    @Test
    fun isExternalMediaPlaying_detectsCallsAndInactiveSilentTrackMusic() {
        assertTrue(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_IN_CALL,
                isMusicActive = false,
                silentKeepAliveActive = true,
                activeSamples = emptyList()
            )
        )
        assertTrue(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = true,
                silentKeepAliveActive = false,
                activeSamples = emptyList()
            )
        )
        assertFalse(
            ScreenOffAudioPolicy.isExternalMediaPlaying(
                audioMode = AudioManager.MODE_NORMAL,
                isMusicActive = false,
                silentKeepAliveActive = false,
                activeSamples = listOf(
                    PlaybackUsageSample(
                        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                        AudioAttributes.CONTENT_TYPE_SONIFICATION
                    )
                )
            )
        )
        // Alarm, Assistant, and Navigation guidance MUST be treated as external audio so we yield MediaSession!
        assertTrue(
            ScreenOffAudioPolicy.hasExternalMediaSample(
                activeSamples = listOf(
                    PlaybackUsageSample(AudioAttributes.USAGE_ALARM, AudioAttributes.CONTENT_TYPE_SONIFICATION)
                ),
                expectedOwnCount = 0
            )
        )
        assertTrue(
            ScreenOffAudioPolicy.hasExternalMediaSample(
                activeSamples = listOf(
                    PlaybackUsageSample(AudioAttributes.USAGE_ASSISTANT, AudioAttributes.CONTENT_TYPE_SPEECH)
                ),
                expectedOwnCount = 0
            )
        )
        assertTrue(
            ScreenOffAudioPolicy.hasExternalMediaSample(
                activeSamples = listOf(
                    PlaybackUsageSample(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioAttributes.CONTENT_TYPE_SPEECH)
                ),
                expectedOwnCount = 0
            )
        )
    }

    @Test
    fun retryPolicy_retriesTransientBusyAndEvictionErrorsUpToLimit() {
        assertTrue(
            SecretCameraRetryPolicy.shouldRetryAccessException(
                attempt = 0,
                sessionActive = true,
                alreadyStarted = false,
                reason = CameraAccessException.MAX_CAMERAS_IN_USE
            )
        )
        assertTrue(
            SecretCameraRetryPolicy.shouldRetryAccessException(
                attempt = SecretCameraRetryPolicy.MAX_OPEN_RETRIES - 1,
                sessionActive = true,
                alreadyStarted = false,
                reason = CameraAccessException.CAMERA_IN_USE
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetryAccessException(
                attempt = SecretCameraRetryPolicy.MAX_OPEN_RETRIES,
                sessionActive = true,
                alreadyStarted = false,
                reason = CameraAccessException.CAMERA_IN_USE
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetryAccessException(
                attempt = 0,
                sessionActive = true,
                alreadyStarted = false,
                reason = CameraAccessException.CAMERA_DISABLED
            )
        )
    }

    @Test
    fun retryPolicy_stateFailureStopsOnDisabledCancelOrStarted() {
        assertTrue(
            SecretCameraRetryPolicy.shouldRetryStateFailure(
                attempt = 2,
                sessionActive = true,
                alreadyStarted = false,
                errorCode = CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
            )
        )
        assertTrue(
            SecretCameraRetryPolicy.shouldRetryStateFailure(
                attempt = 1,
                sessionActive = true,
                alreadyStarted = false,
                errorCode = SecretCameraRetryPolicy.DISCONNECTED_BEFORE_START
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetryStateFailure(
                attempt = 0,
                sessionActive = false,
                alreadyStarted = false,
                errorCode = CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetryStateFailure(
                attempt = 0,
                sessionActive = true,
                alreadyStarted = true,
                errorCode = CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetryStateFailure(
                attempt = 0,
                sessionActive = true,
                alreadyStarted = false,
                errorCode = CameraDevice.StateCallback.ERROR_CAMERA_DISABLED
            )
        )
    }

    @Test
    fun rearmPolicy_healsDeadAudioTrackEvenWhenMediaSessionObjectStillExists() {
        // Dead AudioTrack while MediaSession is still active -> MUST rearm!
        assertTrue(
            ScreenOffAudioPolicy.shouldRearmScreenOffCapture(
                screenInteractive = false,
                externalMediaPlaying = false,
                isRecording = false,
                isInstaPayPaused = false,
                silentTrackPlaying = false,
                mediaSessionActive = true
            )
        )
        // Inactive MediaSession while AudioTrack is alive -> MUST rearm!
        assertTrue(
            ScreenOffAudioPolicy.shouldRearmScreenOffCapture(
                screenInteractive = false,
                externalMediaPlaying = false,
                isRecording = false,
                isInstaPayPaused = false,
                silentTrackPlaying = true,
                mediaSessionActive = false
            )
        )
        // Both healthy -> no unnecessary churn
        assertFalse(
            ScreenOffAudioPolicy.shouldRearmScreenOffCapture(
                screenInteractive = false,
                externalMediaPlaying = false,
                isRecording = false,
                isInstaPayPaused = false,
                silentTrackPlaying = true,
                mediaSessionActive = true
            )
        )
        // External music playing & not recording -> yield, do NOT rearm
        assertFalse(
            ScreenOffAudioPolicy.shouldRearmScreenOffCapture(
                screenInteractive = false,
                externalMediaPlaying = true,
                isRecording = false,
                isInstaPayPaused = false,
                silentTrackPlaying = false,
                mediaSessionActive = false
            )
        )
        // Screen ON -> NEVER arm screen-off listener
        assertFalse(
            ScreenOffAudioPolicy.shouldRearmScreenOffCapture(
                screenInteractive = true,
                externalMediaPlaying = false,
                isRecording = false,
                isInstaPayPaused = false,
                silentTrackPlaying = false,
                mediaSessionActive = false
            )
        )
    }

    @Test
    fun lockscreenTriggerPolicy_ignoresFaceUnlockAndStaleCameraPackage() {
        // Lockscreen with Face Unlock actively holding front camera -> MUST NOT block Secret Camera!
        assertFalse(
            SecretCameraTriggerPolicy.shouldBlockSecretTriggerForCameraApp(
                isLocked = true,
                isInteractive = true,
                isCameraTopPackage = false,
                lastTopPackageChangeElapsed = 1000L,
                lastScreenOnElapsed = 2000L,
                otherCameraHardwareInUse = true
            )
        )
        // Lockscreen where Camera app was open BEFORE locking (stale package) -> MUST NOT block!
        assertFalse(
            SecretCameraTriggerPolicy.shouldBlockSecretTriggerForCameraApp(
                isLocked = true,
                isInteractive = true,
                isCameraTopPackage = true,
                lastTopPackageChangeElapsed = 1500L,
                lastScreenOnElapsed = 2000L,
                otherCameraHardwareInUse = false
            )
        )
        // Lockscreen where user explicitly launched Camera shortcut AFTER waking -> SHOULD block!
        assertTrue(
            SecretCameraTriggerPolicy.shouldBlockSecretTriggerForCameraApp(
                isLocked = true,
                isInteractive = true,
                isCameraTopPackage = true,
                lastTopPackageChangeElapsed = 2500L,
                lastScreenOnElapsed = 2000L,
                otherCameraHardwareInUse = true
            )
        )
        // Unlocked phone with Camera app open -> SHOULD pass volume through natively
        assertTrue(
            SecretCameraTriggerPolicy.shouldBlockSecretTriggerForCameraApp(
                isLocked = false,
                isInteractive = true,
                isCameraTopPackage = true,
                lastTopPackageChangeElapsed = 1000L,
                lastScreenOnElapsed = 2000L,
                otherCameraHardwareInUse = false
            )
        )
    }

    @Test
    fun retryPolicy_sessionConfigureFailureRetriesUntilLimit() {
        assertTrue(
            SecretCameraRetryPolicy.shouldRetrySessionFailure(
                attempt = 0,
                sessionActive = true,
                alreadyStarted = false
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetrySessionFailure(
                attempt = SecretCameraRetryPolicy.MAX_OPEN_RETRIES,
                sessionActive = true,
                alreadyStarted = false
            )
        )
        assertFalse(
            SecretCameraRetryPolicy.shouldRetrySessionFailure(
                attempt = 0,
                sessionActive = true,
                alreadyStarted = true
            )
        )
    }

    @Test
    fun secretCameraFastStart_usesFastRetryParallelEarlyPrepAndTap2Warmup() {
        assertTrue(
            "Retry delay should be <= 120ms for rapid Face Unlock recovery",
            SecretCameraRetryPolicy.RETRY_DELAY_MS <= 120L
        )
        val serviceSource = java.io.File("src/main/java/com/fasha/threefingershot/ThreeFingerAccessibilityService.kt").readText()
        val cameraSource = java.io.File("src/main/java/com/fasha/threefingershot/SecretCameraService.kt").readText()

        assertTrue(
            "Tap #2 should speculatively warm SecretCamera pipeline without activating hardware",
            serviceSource.contains("SecretCameraService.warmPipelineForImminentStart")
        )
        assertTrue(
            "Tap #3 should kick off T=0ms parallel MediaRecorder preparation before startForegroundService",
            serviceSource.contains("SecretCameraService.beginEarlyRecorderPrep")
        )
        assertFalse(
            "toggleSecretCameraRecording must not block Main Thread on synchronous StatFs",
            serviceSource.contains("hasEnoughStorageForSecretCamera")
        )
        assertTrue(
            "SecretCameraService must claim early prep future in attemptOpenAndRecord",
            cameraSource.contains("claimEarlyRecorderPrep(")
        )
        assertTrue(
            "SecretCameraService must boost Camera2/prep worker threads to URGENT_DISPLAY",
            cameraSource.contains("THREAD_PRIORITY_URGENT_DISPLAY")
        )
        assertTrue(
            "SecretCameraService must reuse prepared MediaRecorder across transient CAMERA_IN_USE retries",
            cameraSource.contains("keepPreparedTarget = true")
        )
    }
}

