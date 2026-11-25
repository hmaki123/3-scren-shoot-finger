package com.fasha.threefingershot

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Programmatic Call Recorder with isolated immutable session tracking, safe AudioRecord probing,
 * chunked MediaCodec input framing, sample-counted monotonic PTS, and strict deadlock-free cleanup.
 */
object CallRecorderManager {

    private const val TAG = "CallRecorderManager"
    private const val SAMPLE_RATE = 44100
    private const val BIT_RATE = 160_000

    private data class RecordingSession(
        val id: Long,
        val outputFile: File,
        @Volatile var thread: Thread? = null,
        @Volatile var activeRecord: AudioRecord? = null,
        @Volatile var startTimeoutRunnable: Runnable? = null,
        @Volatile var pendingServiceStart: Boolean = false
    )

    private val isRecording = AtomicBoolean(false)
    private val sessionSeq = AtomicLong(0L)
    private val threadLock = Any()
    @Volatile private var activeSession: RecordingSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isCurrentlyRecording(): Boolean = isRecording.get()

    @SuppressLint("MissingPermission")
    fun isCallActive(context: Context, includeVoip: Boolean = true): Boolean {
        if (isCellularCallActive(context)) return true

        val hasPhoneState = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        if (hasPhoneState) {
            try {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (telecom?.isInCall == true) return true
            } catch (_: Throwable) {}
        }

        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val mode = am?.mode ?: AudioManager.MODE_NORMAL
            if (mode == AudioManager.MODE_IN_COMMUNICATION ||
                (includeVoip && mode == AudioManager.MODE_RINGTONE)
            ) {
                return true
            }
        } catch (_: Throwable) {}

        if (hasPhoneState) {
            try {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                @Suppress("DEPRECATION")
                if (tm?.callState == TelephonyManager.CALL_STATE_RINGING) {
                    return true
                }
            } catch (_: Throwable) {}
        }

        return false
    }

    @SuppressLint("MissingPermission")
    fun isCellularCallActive(context: Context): Boolean {
        val hasPhoneState = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        if (hasPhoneState) {
            try {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                if (tm != null) {
                    @Suppress("DEPRECATION")
                    if (tm.callState == TelephonyManager.CALL_STATE_OFFHOOK) {
                        return true
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? android.telephony.SubscriptionManager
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

        try {
            val cr = context.contentResolver
            if (Settings.System.getInt(cr, "tran_os_dialer_is_calling", 0) == 1) return true
            if (Settings.System.getInt(cr, "tran_os_dialer_is_showing_incall_ui", 0) == 1) return true
            if (Settings.System.getInt(cr, "xos_incall_active", 0) == 1) return true
        } catch (_: Throwable) {}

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

    fun toggleCallRecording(context: Context): Boolean {
        return if (isRecording.get()) {
            stopCallRecording(context)
            false
        } else {
            startCallRecording(context)
        }
    }

    @SuppressLint("MissingPermission")
    fun startCallRecording(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mainHandler.post {
                Toast.makeText(appCtx, appCtx.getString(R.string.toast_call_rec_mic_error), Toast.LENGTH_SHORT).show()
            }
            return false
        }
        if (isRecording.get()) return true

        val dir = appCtx.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: appCtx.filesDir
        cleanupOrphanedTempFiles(dir)
        val outFile = File(dir, "CALL_REC_${System.currentTimeMillis()}.m4a")
        val session = synchronized(threadLock) {
            if (!isRecording.compareAndSet(false, true)) return true
            RecordingSession(
                id = sessionSeq.incrementAndGet(),
                outputFile = outFile,
                pendingServiceStart = true
            ).also { activeSession = it }
        }

        if (!CallRecorderService.start(appCtx)) {
            Log.e(TAG, "CallRecorderService.start failed; aborting cleanly")
            abortSession(appCtx, session, showErrorToast = true)
            return false
        }

        // Timeout guard if OEM blocks service bind >2500ms -> abort cleanly instead of recording silence
        val timeoutRunnable = Runnable {
            val timedOut = synchronized(threadLock) {
                val cur = activeSession
                cur === session && cur.pendingServiceStart && cur.thread == null
            }
            if (timedOut) {
                Log.e(TAG, "CallRecorderService bind timed out; aborting session cleanly")
                abortSession(appCtx, session, showErrorToast = true)
            }
        }
        session.startTimeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, 2500L)

        Log.w(TAG, "Programmatic call recording requested -> ${outFile.name}")
        return true
    }

    private fun cleanupOrphanedTempFiles(dir: File) {
        try {
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            dir.listFiles { _, name -> name.startsWith("CALL_REC_") && name.endsWith(".m4a") }?.forEach { f ->
                if (f.lastModified() < cutoff) {
                    try { f.delete() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun cancelStartTimeout(session: RecordingSession?) {
        val r = session?.startTimeoutRunnable ?: return
        session.startTimeoutRunnable = null
        mainHandler.removeCallbacks(r)
    }

    private fun abortSession(appCtx: Context, session: RecordingSession, showErrorToast: Boolean = false) {
        cancelStartTimeout(session)
        val wasCurrent: Boolean
        val shouldStopService: Boolean
        synchronized(threadLock) {
            if (activeSession === session) {
                activeSession = null
                isRecording.set(false)
                wasCurrent = true
                shouldStopService = true
            } else {
                wasCurrent = false
                shouldStopService = activeSession == null && !isRecording.get()
            }
        }
        try { session.outputFile.delete() } catch (_: Exception) {}
        if (shouldStopService) {
            CallRecorderService.stop(appCtx)
        }
        if (showErrorToast && wasCurrent) {
            mainHandler.post {
                Toast.makeText(appCtx, appCtx.getString(R.string.toast_call_rec_mic_error), Toast.LENGTH_SHORT).show()
            }
        }
    }

    internal fun onMicrophoneForegroundServiceReady(context: Context) {
        val appCtx = context.applicationContext
        val session = synchronized(threadLock) {
            val cur = activeSession
            if (!isRecording.get() || cur == null || cur.thread != null) {
                null
            } else {
                cur.pendingServiceStart = false
                cur
            }
        }
        if (session == null) {
            val shouldStopService = synchronized(threadLock) { activeSession == null && !isRecording.get() }
            if (shouldStopService) CallRecorderService.stop(appCtx)
            return
        }
        cancelStartTimeout(session)
        Log.w(TAG, "CallRecorderService active (FOREGROUND_SERVICE_TYPE_MICROPHONE) -> starting AudioRecord")
        launchRecordingThread(appCtx, session)
    }

    internal fun onMicrophoneForegroundServiceFailed(context: Context) {
        val appCtx = context.applicationContext
        val failedSession = synchronized(threadLock) {
            val cur = activeSession
            if (cur != null && cur.pendingServiceStart) {
                activeSession = null
                isRecording.set(false)
                cur
            } else {
                null
            }
        }
        if (failedSession == null) return
        cancelStartTimeout(failedSession)
        try { failedSession.outputFile.delete() } catch (_: Exception) {}
        val shouldStopService = synchronized(threadLock) { activeSession == null && !isRecording.get() }
        if (shouldStopService) {
            CallRecorderService.stop(appCtx)
        }
        mainHandler.post {
            Toast.makeText(appCtx, appCtx.getString(R.string.toast_call_rec_mic_error), Toast.LENGTH_SHORT).show()
        }
        Log.e(TAG, "CallRecorderService failed to enter foreground -> aborted cleanly without silent loop")
    }

    private fun launchRecordingThread(appCtx: Context, session: RecordingSession) {
        synchronized(threadLock) {
            val cur = activeSession
            if (!isRecording.get() || cur !== session || cur.thread != null) return
            val thread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                runProgrammaticCallRecordLoop(appCtx, session)
            }, "FashaCallRecorder-${session.id}")
            session.thread = thread
            thread.start()
        }
    }

    fun stopCallRecording(context: Context) {
        val appCtx = context.applicationContext
        val session = synchronized(threadLock) {
            if (!isRecording.compareAndSet(true, false)) return
            activeSession.also { activeSession = null }
        }
        cancelStartTimeout(session)
        if (session == null) {
            val shouldStopService = synchronized(threadLock) { activeSession == null && !isRecording.get() }
            if (shouldStopService) CallRecorderService.stop(appCtx)
            return
        }
        session.pendingServiceStart = false
        // Unblock any AudioRecord.read() immediately so the capture loop flushes EOS & finalizes MediaMuxer
        try { session.activeRecord?.stop() } catch (_: Throwable) {}
        val t = session.thread
        Thread({
            try {
                t?.join(3000L)
            } catch (_: Exception) {}
            val file = session.outputFile
            if (t?.isAlive == true) {
                Log.e(TAG, "Recording thread did not finish before stop timeout; skipping corrupt export")
            } else if (file.exists() && file.length() > 1024L) {
                val saved = exportCallRecordingToMediaStore(appCtx, file)
                mainHandler.post {
                    Toast.makeText(
                        appCtx,
                        if (saved) appCtx.getString(R.string.toast_call_rec_saved) else appCtx.getString(R.string.toast_call_rec_finished),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                try { file.delete() } catch (_: Exception) {}
            }
            val shouldStopService = synchronized(threadLock) {
                activeSession == null && !isRecording.get()
            }
            if (shouldStopService) {
                CallRecorderService.stop(appCtx)
            }
        }, "FashaCallStop-${session.id}").start()
    }

    private fun candidateSourceList(): IntArray = intArrayOf(
        MediaRecorder.AudioSource.VOICE_CALL,
        MediaRecorder.AudioSource.UNPROCESSED,
        MediaRecorder.AudioSource.CAMCORDER,
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.MIC
    )

    @SuppressLint("MissingPermission")
    private fun createBestCallAudioRecord(
        context: Context,
        session: RecordingSession,
        minBufBytes: Int,
        skipSources: Set<Int> = emptySet(),
        useTopMicPreference: Boolean = true
    ): AudioRecord? {
        if (!isRecording.get() || activeSession !== session) return null

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val preferredTopMic = if (useTopMicPreference && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && am != null) {
            try {
                am.microphones
                    ?.firstOrNull {
                        it.location == android.media.MicrophoneInfo.LOCATION_MAINBODY_MOVABLE ||
                            it.position.y > 0f
                    }
                    ?.let { info ->
                        am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { dev ->
                            dev.id == info.id
                        }
                    }
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        val candidateSources = candidateSourceList()
        var fallbackSource: Int? = null

        for (source in candidateSources) {
            if (!isRecording.get() || activeSession !== session) return null
            if (skipSources.contains(source)) continue
            var rec: AudioRecord? = null
            var handedOff = false
            try {
                rec = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes * 4
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    if (preferredTopMic != null &&
                        (source == MediaRecorder.AudioSource.UNPROCESSED ||
                            source == MediaRecorder.AudioSource.CAMCORDER)
                    ) {
                        try { rec.preferredDevice = preferredTopMic } catch (_: Throwable) {}
                    }
                    // Expose activeRecord BEFORE startRecording/read so stopCallRecording() can unblock slow HAL reads
                    session.activeRecord = rec
                    if (!isRecording.get() || activeSession !== session) {
                        return null
                    }
                    rec.startRecording()
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        val probe = ShortArray(256)
                        var readTotal = 0
                        var probePeak = 0
                        for (attempt in 0 until 4) {
                            if (!isRecording.get() || activeSession !== session) break
                            val r = rec.read(probe, 0, probe.size)
                            if (r <= 0) break
                            readTotal += r
                            for (i in 0 until r) {
                                val a = abs(probe[i].toInt())
                                if (a > probePeak) probePeak = a
                            }
                            if (probePeak > 0) break
                        }
                        if (!isRecording.get() || activeSession !== session) {
                            return null
                        }
                        if (readTotal > 0 && probePeak > 0) {
                            val routed = rec.routedDevice
                            Log.w(TAG, "Call AudioRecord ACTIVE source=$source peak=$probePeak routed=${routed?.id}:${routed?.type}")
                            handedOff = true
                            return rec
                        }
                        if (readTotal > 0 && fallbackSource == null) {
                            // Record source ID only and release immediately to prevent HAL multi-open contention!
                            fallbackSource = source
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (!handedOff) {
                    if (session.activeRecord === rec) {
                        session.activeRecord = null
                    }
                    try { rec?.stop() } catch (_: Exception) {}
                    try { rec?.release() } catch (_: Exception) {}
                }
            }
        }

        if (!isRecording.get() || activeSession !== session) return null
        // If every source returned initial silence, reopen the first initialized fallback source cleanly
        val fbSrc = fallbackSource ?: return null
        var fbRec: AudioRecord? = null
        var fbHandedOff = false
        return try {
            fbRec = AudioRecord(
                fbSrc,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes * 4
            )
            if (fbRec.state == AudioRecord.STATE_INITIALIZED) {
                session.activeRecord = fbRec
                if (!isRecording.get() || activeSession !== session) {
                    null
                } else {
                    fbRec.startRecording()
                    if (fbRec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        Log.w(TAG, "Using fallback AudioRecord source=$fbSrc")
                        fbHandedOff = true
                        fbRec
                    } else {
                        null
                    }
                }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (!fbHandedOff) {
                if (session.activeRecord === fbRec) {
                    session.activeRecord = null
                }
                try { fbRec?.stop() } catch (_: Exception) {}
                try { fbRec?.release() } catch (_: Exception) {}
            }
        }
    }

    private fun runProgrammaticCallRecordLoop(context: Context, session: RecordingSession) {
        val outFile = session.outputFile
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        var record: AudioRecord? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var aec: AcousticEchoCanceler? = null
        var agc: AutomaticGainControl? = null
        var ns: NoiseSuppressor? = null
        var failedEarly = false

        try {
            record = createBestCallAudioRecord(context, session, minBufBytes)
            if (record == null) {
                Log.e(TAG, "Could not initialize any AudioRecord source for call recording")
                failedEarly = true
                if (isRecording.get() && activeSession === session) {
                    mainHandler.post {
                        Toast.makeText(context, context.getString(R.string.toast_call_rec_mic_error), Toast.LENGTH_SHORT).show()
                    }
                }
                return
            }
            session.activeRecord = record

            var isUnprocessedSource = record.audioSource == MediaRecorder.AudioSource.UNPROCESSED
            var sessionId = record.audioSessionId
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = false }
                }
            } catch (_: Throwable) {}
            try {
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                }
            } catch (_: Throwable) {}
            try {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sessionId)?.apply { enabled = false }
                }
            } catch (_: Throwable) {}

            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            if (isRecording.get() && activeSession === session) {
                mainHandler.post {
                    Toast.makeText(context, context.getString(R.string.toast_call_rec_started), Toast.LENGTH_SHORT).show()
                }
            }

            val shortBuf = ShortArray(2048)
            val byteBuf = ByteArray(shortBuf.size * 2)
            val bufferInfo = MediaCodec.BufferInfo()
            var totalSamplesEncoded = 0L
            var currentGain = if (isUnprocessedSource) 8.5f else 4.2f
            var overallPeak = 0
            var zeroReadsForSource = 0
            val exhaustedZeroSources = mutableSetOf<Int>()

            while (isRecording.get() && activeSession === session) {
                val readShorts = record!!.read(shortBuf, 0, shortBuf.size)
                if (readShorts < 0) {
                    Log.e(TAG, "AudioRecord.read error=$readShorts -> exiting capture loop cleanly")
                    break
                }
                if (readShorts > 0) {
                    var framePeak = 0
                    for (i in 0 until readShorts) {
                        val a = abs(shortBuf[i].toInt())
                        if (a > framePeak) framePeak = a
                    }
                    if (framePeak > overallPeak) overallPeak = framePeak
                    if (framePeak == 0) {
                        zeroReadsForSource++
                        if (zeroReadsForSource == 16 && overallPeak == 0) {
                            val failedSrc = record.audioSource
                            exhaustedZeroSources.add(failedSrc)
                            Log.w(TAG, "Source=$failedSrc produced pure zeros; hot-swapping source")
                            try { aec?.release() } catch (_: Throwable) {}
                            aec = null
                            try { agc?.release() } catch (_: Throwable) {}
                            agc = null
                            try { ns?.release() } catch (_: Throwable) {}
                            ns = null
                            session.activeRecord = null
                            try { record.stop() } catch (_: Throwable) {}
                            try { record.release() } catch (_: Throwable) {}
                            record = null

                            val replacement = createBestCallAudioRecord(
                                context = context,
                                session = session,
                                minBufBytes = minBufBytes,
                                skipSources = exhaustedZeroSources,
                                useTopMicPreference = false
                            )
                            if (replacement == null) {
                                Log.w(TAG, "No remaining live audio sources; stopping call recorder")
                                break
                            }
                            record = replacement
                            session.activeRecord = replacement
                            sessionId = replacement.audioSessionId
                            isUnprocessedSource = replacement.audioSource == MediaRecorder.AudioSource.UNPROCESSED
                            currentGain = if (isUnprocessedSource) 8.5f else 4.2f
                            zeroReadsForSource = 0
                            try {
                                if (AcousticEchoCanceler.isAvailable()) {
                                    aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = false }
                                }
                            } catch (_: Throwable) {}
                            try {
                                if (AutomaticGainControl.isAvailable()) {
                                    agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                                }
                            } catch (_: Throwable) {}
                            try {
                                if (NoiseSuppressor.isAvailable()) {
                                    ns = NoiseSuppressor.create(sessionId)?.apply { enabled = false }
                                }
                            } catch (_: Throwable) {}
                        }
                    } else {
                        zeroReadsForSource = 0
                    }

                    val peak = framePeak.coerceAtLeast(1)
                    val targetGain = if (isUnprocessedSource) {
                        when {
                            peak < 450 -> 14.0f
                            peak < 1200 -> 9.5f
                            peak < 3500 -> 5.2f
                            peak < 8000 -> 2.6f
                            else -> 1.25f
                        }
                    } else {
                        when {
                            peak < 900 -> 7.5f
                            peak < 2200 -> 4.8f
                            peak < 6000 -> 2.5f
                            else -> 1.15f
                        }
                    }
                    currentGain = if (targetGain < currentGain) {
                        currentGain * 0.55f + targetGain * 0.45f
                    } else {
                        currentGain * 0.90f + targetGain * 0.10f
                    }

                    var bIdx = 0
                    for (i in 0 until readShorts) {
                        val amplified = (shortBuf[i] * currentGain).toInt().coerceIn(-32700, 32700)
                        byteBuf[bIdx++] = (amplified and 0xFF).toByte()
                        byteBuf[bIdx++] = ((amplified shr 8) and 0xFF).toByte()
                    }

                    val totalBytes = readShorts * 2
                    var offset = 0
                    var retryDrained = false
                    while (offset < totalBytes) {
                        val inIdx = encoder.dequeueInputBuffer(10_000L)
                        if (inIdx < 0) {
                            if (!retryDrained) {
                                retryDrained = true
                                drainEncoder(encoder, muxer, bufferInfo, endOfStream = false, trackIndex, muxerStarted) { newTrack, started ->
                                    trackIndex = newTrack
                                    muxerStarted = started
                                }
                                continue
                            }
                            break
                        }
                        retryDrained = false
                        val inBuf = encoder.getInputBuffer(inIdx) ?: break
                        inBuf.clear()
                        val chunk = minOf(totalBytes - offset, inBuf.remaining())
                        inBuf.put(byteBuf, offset, chunk)
                        val ptsUs = (totalSamplesEncoded * 1_000_000L) / SAMPLE_RATE
                        totalSamplesEncoded += (chunk / 2).coerceAtLeast(1)
                        encoder.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                        offset += chunk
                    }
                }

                drainEncoder(encoder, muxer, bufferInfo, endOfStream = false, trackIndex, muxerStarted) { newTrack, started ->
                    trackIndex = newTrack
                    muxerStarted = started
                }
            }

            // Signal EOS and flush final AAC frames; only spin waiting for EOS output if EOS input was actually queued
            val eosInIdx = encoder.dequeueInputBuffer(10_000L)
            val eosQueued = if (eosInIdx >= 0) {
                val eosPtsUs = (totalSamplesEncoded * 1_000_000L) / SAMPLE_RATE
                encoder.queueInputBuffer(eosInIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                true
            } else {
                false
            }
            drainEncoder(encoder, muxer, bufferInfo, endOfStream = eosQueued, trackIndex, muxerStarted) { newTrack, started ->
                trackIndex = newTrack
                muxerStarted = started
            }
            Log.w(TAG, "Call recording encode finished: overallPeak=$overallPeak source=${record?.audioSource}")
        } catch (e: Exception) {
            Log.e(TAG, "Error in programmatic call recording loop", e)
            failedEarly = true
        } finally {
            session.activeRecord = null
            try { aec?.release() } catch (_: Throwable) {}
            try { agc?.release() } catch (_: Throwable) {}
            try { ns?.release() } catch (_: Throwable) {}
            try { record?.stop() } catch (_: Throwable) {}
            try { record?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            try {
                if (muxerStarted && trackIndex >= 0) {
                    muxer?.stop()
                }
            } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}

            // Always release session lock & FGS ONLY if this session is still active (never kill a newer session!)
            val wasStillActiveSession = synchronized(threadLock) {
                if (activeSession === session) {
                    activeSession = null
                    isRecording.set(false)
                    true
                } else {
                    false
                }
            }
            if (wasStillActiveSession) {
                if (!failedEarly && muxerStarted && trackIndex >= 0 &&
                    outFile.exists() && outFile.length() > 1024L
                ) {
                    val saved = exportCallRecordingToMediaStore(context, outFile)
                    if (saved) {
                        mainHandler.post {
                            Toast.makeText(context, context.getString(R.string.toast_call_rec_saved), Toast.LENGTH_SHORT).show()
                        }
                    }
                } else if (failedEarly || !muxerStarted || outFile.length() <= 1024L) {
                    try { outFile.delete() } catch (_: Exception) {}
                }
                val shouldStopService = synchronized(threadLock) {
                    activeSession == null && !isRecording.get()
                }
                if (shouldStopService) {
                    CallRecorderService.stop(context)
                }
            } else if (failedEarly || !muxerStarted || outFile.length() <= 1024L) {
                try { outFile.delete() } catch (_: Exception) {}
            }
        }
    }

    private inline fun drainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        initialTrackIndex: Int,
        initialMuxerStarted: Boolean,
        updateState: (trackIdx: Int, started: Boolean) -> Unit
    ) {
        var muxerStarted = initialMuxerStarted
        var trackIndex = initialTrackIndex
        var loops = 0
        val maxLoops = if (endOfStream) 200 else 60
        while (loops < maxLoops) {
            loops++
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                        updateState(trackIndex, true)
                    }
                }
                outIdx >= 0 -> {
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null &&
                        bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        muxerStarted &&
                        trackIndex >= 0
                    ) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if (isEos) break
                }
                else -> break
            }
        }
    }

    private fun exportCallRecordingToMediaStore(context: Context, sourceFile: File): Boolean {
        var pendingUri: android.net.Uri? = null
        var exported = false
        return try {
            val filename = "CallRecord_${System.currentTimeMillis()}.m4a"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, filename)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/CallRecordings")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            pendingUri = uri

            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, 32 * 1024)
                }
                out.flush()
            } ?: throw IllegalStateException("openOutputStream returned null for $uri")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            pendingUri = null
            exported = true
            Log.w(TAG, "Call recording exported to MediaStore: $uri")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed exporting call recording to MediaStore (kept local backup at ${sourceFile.name})", e)
            if (pendingUri != null) {
                try { context.contentResolver.delete(pendingUri, null, null) } catch (_: Exception) {}
            }
            false
        } finally {
            if (exported) {
                try { sourceFile.delete() } catch (_: Exception) {}
            }
        }
    }
}
