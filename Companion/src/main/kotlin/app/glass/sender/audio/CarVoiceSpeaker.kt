package app.glass.sender.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified flagship automotive voice synthesizer on the phone Companion:
 *
 * 1. **Primary (Option 1):** Calls Gemini Native TTS (`gemini-3.8-flash-tts` →
 *    `gemini-3.8-flash-lite-tts` → `gemini-2.5-flash-preview-tts`) with the user's chosen human
 *    voice (`Kore`, `Aoede`, `Puck`, `Charon`, `Fenrir`, `Leda`) and streams the 24 kHz PCM
 *    over **`USAGE_MEDIA`** (`CHANNEL_OUT_STEREO`) straight through `REMOTE_SUBMIX` to the car speakers.
 * 2. **Instant Offline / `429` Fallback (Option 3):** Seamlessly switches to Android `TextToSpeech`
 *    explicitly locked to Google's highest-quality neural voice (`Voice.QUALITY_VERY_HIGH`),
 *    also routed over `USAGE_MEDIA` so speech is NEVER silent or stuck.
 * 3. **Smooth Music Ducking (`duckMedia`):** For Notification "Listen", requests
 *    `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` on the phone so Spotify smoothly ducks to ~20% while
 *    the human voice reads at 100% clarity, then fades music right back up when finished.
 */
class CarVoiceSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val readySignal = CompletableDeferred<Boolean>()
    private val lock = Any()

    @Volatile
    private var activeSessionCancelled: AtomicBoolean? = null

    @Volatile
    private var activeCompletion: CompletableDeferred<Boolean>? = null

    @Volatile
    private var activeUtteranceId: String? = null

    @Volatile
    private var activePcmTrack: AudioTrack? = null

    @Volatile
    private var activeHttpConn: HttpURLConnection? = null

    @Volatile
    private var activeChunkQueue: LinkedBlockingQueue<ByteArray>? = null

    private var tts: TextToSpeech? = null

    init {
        tts = runCatching {
            TextToSpeech(appContext) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (ok) {
                    tts?.let { engine ->
                        configureBestNeuralVoice(engine)
                        runCatching {
                            engine.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                        }
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit

                            override fun onDone(utteranceId: String?) {
                                finishUtterance(utteranceId, success = true)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                finishUtterance(utteranceId, success = false)
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                finishUtterance(utteranceId, success = false)
                            }
                        })
                    }
                } else {
                    Log.w(TAG, "Phone TextToSpeech init failed (status=$status)")
                }
                readySignal.complete(ok)
            }
        }.onFailure {
            Log.w(TAG, "Unable to create phone TextToSpeech: ${it.message}")
            readySignal.complete(false)
        }.getOrNull()
    }

    /**
     * Speaks [text] using Gemini Native TTS when [useGeminiTts] & [apiKey] are active,
     * falling back automatically to the phone's `QUALITY_VERY_HIGH` neural TTS if offline or throttled.
     */
    suspend fun speakAndWait(
        text: String,
        apiKey: String = "",
        voiceName: String = GlassGeminiVoice.KORE.voiceName,
        useGeminiTts: Boolean = true,
        duckMedia: Boolean = false,
        timeoutMs: Long = 26_000L,
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val sessionCancelled = AtomicBoolean(false)
        activeSessionCancelled?.set(true)
        activeSessionCancelled = sessionCancelled

        val focusReq = if (duckMedia) requestTransientDuckFocus() else null
        try {
            if (useGeminiTts && apiKey.isNotBlank()) {
                val playedViaGemini = withContext(Dispatchers.IO) {
                    streamAndPlayGeminiTts(
                        apiKey = apiKey,
                        text = clean,
                        voiceName = voiceName,
                        sessionCancelled = sessionCancelled,
                    )
                }
                if (playedViaGemini || sessionCancelled.get()) {
                    return playedViaGemini
                }
                Log.i(TAG, "Gemini TTS stream unavailable; seamlessly falling back to phone neural TTS")
            }

            if (sessionCancelled.get()) return false
            return speakWithAndroidNeuralTts(clean, timeoutMs, sessionCancelled)
        } finally {
            if (activeSessionCancelled === sessionCancelled) {
                activeSessionCancelled = null
            }
            abandonDuckFocus(focusReq)
        }
    }

    fun stop() {
        activeSessionCancelled?.set(true)
        synchronized(lock) {
            activeUtteranceId = null
            activeCompletion?.complete(false)
            activeCompletion = null
        }
        val conn = activeHttpConn
        activeHttpConn = null
        runCatching { conn?.disconnect() }

        activeChunkQueue?.offer(EOF_SENTINEL)

        val track = activePcmTrack
        activePcmTrack = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
    }

    /**
     * Streams real-time 24 kHz PCM chunks from Gemini 3.8 TTS (`:streamGenerateContent?alt=sse`)
     * directly into a decoupled [AudioTrack] playback thread after a tiny ~120 ms jitter prebuffer.
     * Returns `true` if Gemini audio played (or was cancelled mid-speech), or `false` if zero audio
     * chunks arrived so the caller can fall back to on-device neural TTS.
     */
    private fun streamAndPlayGeminiTts(
        apiKey: String,
        text: String,
        voiceName: String,
        sessionCancelled: AtomicBoolean,
    ): Boolean {
        val chunkQueue = LinkedBlockingQueue<ByteArray>()
        activeChunkQueue = chunkQueue
        val emittedAnyChunk = AtomicBoolean(false)
        var playerThread: Thread? = null

        try {
            val result = GeminiVoiceClient.streamSynthesizeSpeechPcm(
                apiKey = apiKey,
                text = text,
                voiceName = voiceName,
                cancelledFlag = sessionCancelled,
                onConnectionOpen = { conn -> activeHttpConn = conn },
                onPcmChunk = { pcm16Le, sampleRate, channels, modelUsed ->
                    if (sessionCancelled.get() || pcm16Le.isEmpty()) return@streamSynthesizeSpeechPcm
                    val isFirst = emittedAnyChunk.compareAndSet(false, true)
                    if (isFirst) {
                        Log.i(TAG, "Streaming Gemini TTS via $modelUsed (voice=$voiceName, ${sampleRate}Hz)")
                        playerThread = Thread(
                            { runStreamingAudioTrackConsumer(chunkQueue, sampleRate, sessionCancelled) },
                            "GlassGeminiTtsPlayer",
                        ).apply { start() }
                    }
                    val stereoChunk = if (channels == 1) {
                        monoToStereo(pcm16Le, sampleRate, fadeIn = isFirst)
                    } else {
                        pcm16Le
                    }
                    chunkQueue.offer(stereoChunk)
                },
            )
            // Signal clean EOF to player thread so buffered tail finishes smoothly
            chunkQueue.offer(EOF_SENTINEL)
            playerThread?.let { thread ->
                runCatching { thread.join(25_000L) }
            }
            return emittedAnyChunk.get() || result.isSuccess
        } finally {
            if (activeChunkQueue === chunkQueue) activeChunkQueue = null
            activeHttpConn = null
            chunkQueue.offer(EOF_SENTINEL)
        }
    }

    private fun runStreamingAudioTrackConsumer(
        chunkQueue: LinkedBlockingQueue<ByteArray>,
        sampleRate: Int,
        sessionCancelled: AtomicBoolean,
    ) {
        // Prebuffer ~120 ms of stereo PCM (4 bytes/frame) to absorb SSE burst gaps without stuttering
        val prebufferBytes = ((sampleRate * 4L * PREBUFFER_MS) / 1_000L).toInt().coerceAtLeast(4_096)
        val initialChunks = ArrayList<ByteArray>(8)
        var bufferedBytes = 0
        var sawEof = false

        try {
            while (!sessionCancelled.get() && bufferedBytes < prebufferBytes) {
                val next = chunkQueue.take()
                if (next.isEmpty()) {
                    sawEof = true
                    break
                }
                initialChunks.add(next)
                bufferedBytes += next.size
            }
            if (sessionCancelled.get() || initialChunks.isEmpty()) return

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(8_192)
            val bufSize = maxOf(minBuf * 2, 16_384)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.onFailure {
                Log.w(TAG, "Failed creating streaming Gemini TTS AudioTrack: ${it.message}")
            }.getOrNull() ?: return

            activePcmTrack = track
            try {
                if (sessionCancelled.get()) return
                track.setVolume(1.0f)
                track.play()

                fun writeFullChunk(stereoChunk: ByteArray) {
                    var offset = 0
                    val step = 4_096
                    while (offset < stereoChunk.size && !sessionCancelled.get()) {
                        val toWrite = minOf(step, stereoChunk.size - offset)
                        val written = track.write(stereoChunk, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                        if (written <= 0) break
                        offset += written
                    }
                }

                for (chunk in initialChunks) {
                    if (sessionCancelled.get()) break
                    writeFullChunk(chunk)
                }
                initialChunks.clear()

                while (!sawEof && !sessionCancelled.get()) {
                    val next = chunkQueue.take()
                    if (next.isEmpty()) {
                        sawEof = true
                        break
                    }
                    writeFullChunk(next)
                }

                if (!sessionCancelled.get()) {
                    val drainMs = ((bufSize * 1_000L) / (sampleRate * 4L)).coerceIn(180L, 380L)
                    Thread.sleep(drainMs)
                    runCatching { track.stop() }
                    Thread.sleep(70L)
                } else {
                    runCatching { track.pause() }
                    runCatching { track.flush() }
                    runCatching { track.stop() }
                }
            } finally {
                if (activePcmTrack === track) activePcmTrack = null
                if (sessionCancelled.get()) {
                    runCatching { track.pause() }
                    runCatching { track.flush() }
                }
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.d(TAG, "Streaming Gemini TTS consumer ended: ${e.message}")
        }
    }

    /**
     * Converts mono 16-bit LE PCM to stereo L/R interleaved PCM, applying a gentle 10 ms fade-in
     * on the very first chunk so `REMOTE_SUBMIX` starts cleanly with zero pop.
     */
    private fun monoToStereo(monoLe: ByteArray, sampleRate: Int, fadeIn: Boolean): ByteArray {
        val sampleCount = monoLe.size / 2
        val out = ByteArray(sampleCount * 4)
        val fadeSamples = if (fadeIn) ((sampleRate * 10) / 1_000).coerceIn(1, sampleCount.coerceAtLeast(1)) else 0

        for (i in 0 until sampleCount) {
            val lo = monoLe[i * 2].toInt() and 0xFF
            val hi = monoLe[i * 2 + 1].toInt()
            var sample = (hi shl 8) or lo
            if (fadeIn && i < fadeSamples) {
                sample = (sample * i) / fadeSamples
            }
            val bLo = (sample and 0xFF).toByte()
            val bHi = ((sample shr 8) and 0xFF).toByte()
            val dst = i * 4
            out[dst] = bLo
            out[dst + 1] = bHi
            out[dst + 2] = bLo
            out[dst + 3] = bHi
        }
        return out
    }

    private suspend fun speakWithAndroidNeuralTts(
        cleanText: String,
        timeoutMs: Long,
        sessionCancelled: AtomicBoolean,
    ): Boolean {
        val isReady = withTimeoutOrNull(2_500L) { readySignal.await() } ?: false
        val engine = tts ?: return false
        if (!isReady || sessionCancelled.get()) return false

        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Boolean>()
        synchronized(lock) {
            activeCompletion?.complete(false)
            activeUtteranceId = id
            activeCompletion = deferred
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val queued = runCatching {
            engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)

        if (!queued) {
            finishUtterance(id, success = false)
            return false
        }

        val completed = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (!completed) {
            runCatching { engine.stop() }
        }
        return completed
    }

    /**
     * Selects Google's highest-quality neural voice (`QUALITY_VERY_HIGH`, preferring network-neural
     * or latest local neural packs) instead of Android's flat default voice.
     */
    private fun configureBestNeuralVoice(engine: TextToSpeech) {
        val locale = Locale.getDefault()
        runCatching { engine.language = locale }
        runCatching {
            val allVoices = engine.voices.orEmpty()
            val matching = allVoices.filter { v ->
                v.locale.language.equals(locale.language, ignoreCase = true) &&
                    (v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true)
            }
            val best = matching.maxWithOrNull(
                compareBy<Voice>(
                    { it.locale.country.equals(locale.country, ignoreCase = true) },
                    { it.quality >= Voice.QUALITY_VERY_HIGH },
                    { it.quality },
                    { it.name.contains("-network", ignoreCase = true) },
                    { it.name.contains("-x-", ignoreCase = true) },
                )
            )
            if (best != null) {
                engine.voice = best
                Log.i(TAG, "Selected phone neural fallback voice: ${best.name} (quality=${best.quality})")
            }
        }
    }

    private fun requestTransientDuckFocus(): AudioFocusRequest? {
        val am = audioManager ?: return null
        return runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            am.requestAudioFocus(req)
            req
        }.getOrNull()
    }

    private fun abandonDuckFocus(req: AudioFocusRequest?) {
        if (req == null) return
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }

    private fun finishUtterance(utteranceId: String?, success: Boolean) {
        synchronized(lock) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
                activeUtteranceId = null
                activeCompletion?.complete(success)
                activeCompletion = null
            }
        }
    }

    companion object {
        private const val TAG = "GlassCarVoiceSpeaker"
        private const val PREBUFFER_MS = 120L
        private val EOF_SENTINEL = ByteArray(0)
    }
}
