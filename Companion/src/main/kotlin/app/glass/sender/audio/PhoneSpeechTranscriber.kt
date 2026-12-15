package app.glass.sender.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import app.glass.protocol.GlassConstants
import app.glass.protocol.VoicePauseMode
import app.glass.protocol.VoiceTranscriptError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Phone-side streaming Speech-to-Text engine that transcribes raw 16 kHz mono PCM streamed
 * over Wi-Fi from the car head unit's microphone using the connected phone's native speech
 * recognition service (`EXTRA_AUDIO_SOURCE` kernel pipe on Android 13–16).
 *
 * Because transcription runs on whichever Android phone is connected, the car head unit stays
 * completely phone-agnostic and needs zero local speech setup.
 */
class PhoneSpeechTranscriber(
    context: Context,
    private val scope: CoroutineScope,
    private val onTranscript: (targetKey: String, text: String, isFinal: Boolean, error: VoiceTranscriptError) -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var recognizer: SpeechRecognizer? = null
    private var readPipe: ParcelFileDescriptor? = null
    private var writePipe: ParcelFileDescriptor? = null
    private var writerJob: Job? = null
    private var timeoutJob: Job? = null

    private val active = AtomicBoolean(false)
    private val inputClosed = AtomicBoolean(false)
    private val resultEmitted = AtomicBoolean(false)

    @Volatile
    private var activeTargetKey: String = ""

    @Volatile
    private var latestPartialText: String = ""

    private val pcmQueue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED_CHUNKS)

    fun start(
        targetKey: String,
        sampleRate: Int = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
        channels: Int = GlassConstants.DEFAULT_MIC_CHANNELS,
        useDirectAudioSourcePipe: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        pauseMode: VoicePauseMode = VoicePauseMode.NATURAL,
    ): Boolean {
        cancel()

        activeTargetKey = targetKey
        latestPartialText = ""
        inputClosed.set(false)
        resultEmitted.set(false)
        pcmQueue.clear()

        var pipeRead: ParcelFileDescriptor? = null
        var pipeWrite: ParcelFileDescriptor? = null
        val usePipe = useDirectAudioSourcePipe && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        if (usePipe) {
            val pair = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
            if (pair != null) {
                pipeRead = pair[0]
                pipeWrite = pair[1]
            }
        }

        synchronized(lock) {
            readPipe = pipeRead
            writePipe = pipeWrite
            active.set(true)
        }

        if (pipeWrite != null) {
            startPipeWriter(pipeWrite, targetKey, pauseMode)
        }

        // Wait briefly for the first live Car Mic PCM chunk from TCP 52704 before launching SpeechRecognizer
        // so Google's recognizer doesn't immediately time out on an empty pipe during TCP handshake!
        scope.launch(Dispatchers.IO) {
            if (usePipe) {
                var waitedMs = 0L
                while (active.get() && pcmQueue.isEmpty() && waitedMs < 1_500L) {
                    delay(40L)
                    waitedMs += 40L
                }
            }
            if (!active.get()) {
                runCatching { pipeRead?.close() }
                return@launch
            }
            launchRecognizerOnMain(targetKey, sampleRate, channels, usePipe, pipeRead, pauseMode)
        }

        // Safety cap so a hung recognizer never leaves the driver stuck in Listening
        timeoutJob = scope.launch(Dispatchers.IO) {
            delay(MAX_SESSION_DURATION_MS)
            if (active.get() && !resultEmitted.get()) {
                Log.i(TAG, "Voice reply max duration reached; finalizing input")
                finishInput()
                delay(FINALIZE_GRACE_MS)
                if (active.get() && !resultEmitted.get()) {
                    emitFinalFallback(targetKey)
                }
            }
        }
        return true
    }

    private fun launchRecognizerOnMain(
        targetKey: String,
        sampleRate: Int,
        channels: Int,
        usePipe: Boolean,
        pipeRead: ParcelFileDescriptor?,
        pauseMode: VoicePauseMode,
    ) {
        mainHandler.post {
            if (!active.get()) {
                runCatching { pipeRead?.close() }
                return@post
            }
            val sr = createBestSpeechRecognizer()
            if (sr == null) {
                Log.w(TAG, "No SpeechRecognizer available on connected phone")
                emitOnce(targetKey, "", isFinal = true, error = VoiceTranscriptError.UNAVAILABLE)
                cancel()
                return@post
            }

            synchronized(lock) {
                recognizer = sr
            }

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d(TAG, "PhoneSpeechTranscriber ready for speech (pipe=$usePipe)")
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!active.get() || resultEmitted.get()) return
                    val text = extractTopTranscript(partialResults)
                    if (text.isNotBlank() && text != latestPartialText) {
                        latestPartialText = text
                        onTranscript(targetKey, text, false, VoiceTranscriptError.NONE)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val finalText = extractTopTranscript(results).ifBlank { latestPartialText }
                    if (finalText.isNotBlank()) {
                        emitOnce(targetKey, finalText, isFinal = true, error = VoiceTranscriptError.NONE)
                    } else {
                        emitOnce(targetKey, "", isFinal = true, error = VoiceTranscriptError.NO_MATCH)
                    }
                    cleanupResources()
                }

                override fun onError(error: Int) {
                    Log.w(TAG, "SpeechRecognizer onError=$error (partial='${latestPartialText.take(32)}')")
                    val partial = latestPartialText.trim()
                    if (partial.isNotEmpty() && error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        // Preserve spoken words if recognizer errored right at EOF/tail silence!
                        emitOnce(targetKey, partial, isFinal = true, error = VoiceTranscriptError.NONE)
                    } else {
                        val mapped = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                            -> VoiceTranscriptError.NO_MATCH
                            else -> VoiceTranscriptError.UNAVAILABLE
                        }
                        emitOnce(targetKey, "", isFinal = true, error = mapped)
                    }
                    cleanupResources()
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val silenceMs = when (pauseMode) {
                VoicePauseMode.FAST -> 1_350L
                VoicePauseMode.NATURAL -> 2_400L
                VoicePauseMode.MANUAL -> 12_000L
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2_000L)
                if (usePipe && pipeRead != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipeRead)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, channels)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, sampleRate)
                }
            }

            runCatching {
                sr.startListening(intent)
            }.onFailure { e ->
                Log.e(TAG, "SpeechRecognizer.startListening failed: ${e.message}", e)
                emitOnce(targetKey, "", isFinal = true, error = VoiceTranscriptError.UNAVAILABLE)
                cleanupResources()
            }
        }
    }

    fun feedPcm(pcm16Le: ByteArray) {
        if (!active.get() || inputClosed.get() || pcm16Le.isEmpty()) return
        if (!pcmQueue.offer(pcm16Le)) {
            pcmQueue.poll()
            pcmQueue.offer(pcm16Le)
        }
    }

    /**
     * Signals EOF on the audio pipe (triggered when user taps "Done Speaking" or when the
     * car mic stream ends) so the phone recognizer immediately finalizes its transcription.
     */
    fun finishInput() {
        if (!inputClosed.compareAndSet(false, true)) return
        pcmQueue.offer(EOF_SENTINEL)
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
        }
        val key = activeTargetKey
        scope.launch(Dispatchers.IO) {
            delay(FINALIZE_GRACE_MS)
            if (active.get() && !resultEmitted.get() && activeTargetKey == key) {
                emitFinalFallback(key)
            }
        }
    }

    fun cancel() {
        active.set(false)
        inputClosed.set(true)
        resultEmitted.set(true)
        pcmQueue.clear()
        pcmQueue.offer(EOF_SENTINEL)
        cleanupResources()
    }

    private fun startPipeWriter(
        pipeWrite: ParcelFileDescriptor,
        targetKey: String,
        pauseMode: VoicePauseMode,
    ) {
        val endSilenceMs = when (pauseMode) {
            VoicePauseMode.FAST -> 1_350L
            VoicePauseMode.NATURAL -> 2_400L
            VoicePauseMode.MANUAL -> Long.MAX_VALUE
        }
        val initialTimeoutMs = if (pauseMode == VoicePauseMode.MANUAL) {
            MAX_SESSION_DURATION_MS
        } else {
            INITIAL_SPEECH_TIMEOUT_MS
        }
        writerJob = scope.launch(Dispatchers.IO) {
            var heardSpeech = false
            var lastSpeechMs = SystemClock.elapsedRealtime()
            val startMs = lastSpeechMs

            try {
                FileOutputStream(pipeWrite.fileDescriptor).use { out ->
                    while (active.get()) {
                        val chunk = pcmQueue.poll(80L, TimeUnit.MILLISECONDS)
                        if (chunk === EOF_SENTINEL) break
                        if (chunk == null) {
                            val now = SystemClock.elapsedRealtime()
                            if (heardSpeech && pauseMode != VoicePauseMode.MANUAL && (now - lastSpeechMs) >= endSilenceMs) {
                                Log.d(TAG, "Auto-VAD silence after speech (queue idle); closing PCM pipe")
                                break
                            }
                            if (!heardSpeech && (now - startMs) >= initialTimeoutMs) {
                                Log.d(TAG, "Initial speech timeout; closing PCM pipe")
                                break
                            }
                            continue
                        }

                        out.write(chunk)
                        val peak = computePeakPcm16(chunk)
                        val now = SystemClock.elapsedRealtime()
                        if (peak >= SPEECH_PEAK_THRESHOLD) {
                            heardSpeech = true
                            lastSpeechMs = now
                        } else if (heardSpeech && pauseMode != VoicePauseMode.MANUAL && (now - lastSpeechMs) >= endSilenceMs) {
                            Log.d(TAG, "Auto-VAD silence detected after speech; sending pipe EOF")
                            break
                        } else if (!heardSpeech && (now - startMs) >= initialTimeoutMs) {
                            Log.d(TAG, "No speech detected within timeout; sending pipe EOF")
                            break
                        }
                    }
                    runCatching { out.flush() }
                }
            } catch (e: Exception) {
                if (active.get()) {
                    Log.d(TAG, "Speech PCM pipe writer ended: ${e.message}")
                }
            } finally {
                runCatching { pipeWrite.close() }
                if (active.get() && !resultEmitted.get()) {
                    inputClosed.set(true)
                    mainHandler.post {
                        runCatching { recognizer?.stopListening() }
                    }
                    delay(FINALIZE_GRACE_MS)
                    if (active.get() && !resultEmitted.get() && activeTargetKey == targetKey) {
                        emitFinalFallback(targetKey)
                    }
                }
            }
        }
    }

    private fun createBestSpeechRecognizer(): SpeechRecognizer? {
        // 1. Prefer Google's on-device recognition service on Android 13+ (best EXTRA_AUDIO_SOURCE support)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val googleComponent = ComponentName(
                "com.google.android.tts",
                "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService",
            )
            val googleInstalled = runCatching {
                appContext.packageManager.getServiceInfo(googleComponent, PackageManager.MATCH_ALL)
                true
            }.getOrDefault(false)
            if (googleInstalled) {
                runCatching {
                    return SpeechRecognizer.createSpeechRecognizer(appContext, googleComponent)
                }
            }
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                runCatching {
                    return SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                }
            }
        }
        // 2. Fallback to system default SpeechRecognizer (works across Samsung/Pixel/OnePlus/etc.)
        if (SpeechRecognizer.isRecognitionAvailable(appContext)) {
            return runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
        }
        return null
    }

    private fun emitFinalFallback(targetKey: String) {
        val partial = latestPartialText.trim()
        if (partial.isNotEmpty()) {
            emitOnce(targetKey, partial, isFinal = true, error = VoiceTranscriptError.NONE)
        } else {
            emitOnce(targetKey, "", isFinal = true, error = VoiceTranscriptError.NO_MATCH)
        }
        cleanupResources()
    }

    private fun emitOnce(
        targetKey: String,
        text: String,
        isFinal: Boolean,
        error: VoiceTranscriptError,
    ) {
        if (isFinal && !resultEmitted.compareAndSet(false, true)) return
        onTranscript(targetKey, text, isFinal, error)
    }

    private fun cleanupResources() {
        active.set(false)
        timeoutJob?.cancel()
        timeoutJob = null
        writerJob?.cancel()
        writerJob = null

        val rPipe: ParcelFileDescriptor?
        val wPipe: ParcelFileDescriptor?
        val sr: SpeechRecognizer?
        synchronized(lock) {
            rPipe = readPipe
            wPipe = writePipe
            sr = recognizer
            readPipe = null
            writePipe = null
            recognizer = null
        }
        runCatching { wPipe?.close() }
        runCatching { rPipe?.close() }
        if (sr != null) {
            mainHandler.post {
                runCatching { sr.cancel() }
                runCatching { sr.destroy() }
            }
        }
    }

    private fun extractTopTranscript(bundle: Bundle?): String {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return ""
        return list.firstOrNull()?.trim().orEmpty()
    }

    private fun computePeakPcm16(pcmLe: ByteArray): Int {
        var peak = 0
        var i = 0
        val limit = pcmLe.size - 1
        while (i < limit) {
            val lo = pcmLe[i].toInt() and 0xFF
            val hi = pcmLe[i + 1].toInt()
            val mag = abs((hi shl 8) or lo)
            if (mag > peak) peak = mag
            i += 2
        }
        return peak
    }

    companion object {
        private const val TAG = "GlassPhoneSTT"
        private const val MAX_QUEUED_CHUNKS = 200 // 4 seconds burst cushion
        private const val SPEECH_PEAK_THRESHOLD = 750
        private const val INITIAL_SPEECH_TIMEOUT_MS = 8_000L
        private const val MAX_SESSION_DURATION_MS = 45_000L
        private const val FINALIZE_GRACE_MS = 2_200L
        private val EOF_SENTINEL = ByteArray(0)
    }
}
