package app.glass.receiver.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.glass.protocol.AudioConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class AudioTelemetry(
    val connected: Boolean = false,
    val playing: Boolean = false,
    val sampleRate: Int = 0,
    val bitrateKbps: Int = 0,
)

/**
 * Low-latency automotive PCM audio playback engine (API 26+ compatible for FYT UIS7862 & Pixel Tablet).
 *
 * Features:
 * - Acquires standard Android `AUDIOFOCUS_GAIN` (`USAGE_MEDIA`) so FYT head units automatically
 *   route amplifier output to Glass without opening the bolt-on native Bluetooth Music app
 * - 40 ms jitter pre-buffer + 140 ms max queue cap for crackle-free, lip-synced playback
 * - 4 ms linear fade-in ramp on resume to eliminate amplifier pops/thumps
 * - Automatic ducking to 20% volume while Car Notification TTS ("Listen") reads aloud
 */
class CarAudioPlayer(context: Context) {

    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)

    private val _telemetry = MutableStateFlow(AudioTelemetry())
    val telemetry: StateFlow<AudioTelemetry> = _telemetry.asStateFlow()

    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val frameQueue = ArrayDeque<ByteArray>(MAX_QUEUED_CHUNKS + 2)

    @Volatile
    private var running = false

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var activeConfig: AudioConfig? = null

    @Volatile
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    private var hasAudioFocus = false

    @Volatile
    private var externalDucked = false

    @Volatile
    private var ttsDucked = false

    @Volatile
    private var voiceMuted = false

    @Volatile
    private var pausedByFocusLoss = false

    @Volatile
    private var needsFadeIn = true

    @Volatile
    private var silenceRequested = false

    private var playbackThread: Thread? = null
    private var statsWindowStartMs = SystemClock.elapsedRealtime()
    private var bytesInWindow = 0L

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                externalDucked = false
                pausedByFocusLoss = false
                applyEffectiveVolume()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                externalDucked = true
                applyEffectiveVolume()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS,
            -> {
                hasAudioFocus = false
                pausedByFocusLoss = true
                runCatching { activeTrack?.pause() }
                runCatching { activeTrack?.flush() }
                needsFadeIn = true
                _telemetry.value = _telemetry.value.copy(playing = false, bitrateKbps = 0)
            }
        }
    }

    fun onConnected(connected: Boolean) {
        if (!connected) {
            stopAndRelease()
        } else {
            _telemetry.value = _telemetry.value.copy(connected = true)
        }
    }

    fun setTtsDucking(ducking: Boolean) {
        if (ttsDucked == ducking) return
        ttsDucked = ducking
        applyEffectiveVolume()
    }

    /**
     * Mutes car speaker downlink cleanly to 0% during active Car Mic listening (strict half-duplex
     * so cabin speakers never bleed into the head-unit mic), with a pop-free ramp on unmute.
     */
    fun setVoiceMuted(muted: Boolean) {
        if (voiceMuted == muted) return
        voiceMuted = muted
        if (!muted) {
            needsFadeIn = true
        }
        applyEffectiveVolume()
    }

    fun onAudioConfig(config: AudioConfig) {
        if (config == activeConfig && activeTrack != null && running) {
            return
        }
        rebuildTrack(config)
    }

    fun onAudioFrame(pcmData: ByteArray) {
        if (pcmData.isEmpty()) return
        if (activeTrack == null) {
            rebuildTrack(activeConfig ?: AudioConfig())
        }
        if (pausedByFocusLoss) {
            return
        }
        if (!hasAudioFocus) {
            requestFocusIfNeeded()
        }

        queueLock.withLock {
            silenceRequested = false
            while (frameQueue.size >= MAX_QUEUED_CHUNKS) {
                frameQueue.removeFirst()
            }
            frameQueue.addLast(pcmData)
            queueNotEmpty.signal()
        }

        bytesInWindow += pcmData.size
        val now = SystemClock.elapsedRealtime()
        val elapsedMs = now - statsWindowStartMs
        if (elapsedMs >= STATS_WINDOW_MS) {
            val kbps = ((bytesInWindow * 8L) / elapsedMs).toInt()
            _telemetry.value = _telemetry.value.copy(
                connected = true,
                playing = true,
                sampleRate = activeConfig?.sampleRate ?: 48_000,
                bitrateKbps = kbps,
            )
            statsWindowStartMs = now
            bytesInWindow = 0L
        }
    }

    fun onSilence() {
        queueLock.withLock {
            silenceRequested = true
            queueNotEmpty.signal()
        }
        _telemetry.value = _telemetry.value.copy(playing = false, bitrateKbps = 0)
    }

    fun stopAndRelease() {
        running = false
        queueLock.withLock {
            frameQueue.clear()
            silenceRequested = false
            queueNotEmpty.signalAll()
        }
        val thread = playbackThread
        playbackThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300L) }
        }

        val track = activeTrack
        activeTrack = null
        activeConfig = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { track?.release() }

        abandonAudioFocus()
        pausedByFocusLoss = false
        externalDucked = false
        needsFadeIn = true
        _telemetry.value = AudioTelemetry()
    }

    private fun rebuildTrack(config: AudioConfig) {
        stopTrackOnly()
        activeConfig = config
        needsFadeIn = true

        val channelMask = if (config.channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            config.sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(config.bytesPerSecond / 25)
        val trackBufferBytes = maxOf(minBuf * 2, (config.bytesPerSecond * TARGET_TRACK_BUF_MS) / 1_000)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(config.sampleRate)
            .setChannelMask(channelMask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(trackBufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.recoverCatching {
            // Safe fallback for older head-unit HALs that reject PERFORMANCE_MODE_LOW_LATENCY
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(trackBufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            Log.e(TAG, "Failed creating AudioTrack (${config.sampleRate}Hz ${config.channels}ch): ${it.message}")
        }.getOrNull() ?: return

        activeTrack = track
        applyEffectiveVolume()
        running = true
        statsWindowStartMs = SystemClock.elapsedRealtime()
        bytesInWindow = 0L
        _telemetry.value = _telemetry.value.copy(
            connected = true,
            sampleRate = config.sampleRate,
        )

        val worker = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                var trackPlaying = false
                try {
                    while (running) {
                        val nextChunk = takeNextChunk(isPlaying = trackPlaying)
                        if (!running) break

                        if (nextChunk == null) {
                            // Idle silence timeout: pause AudioTrack cleanly to save CPU & avoid underrun clicks
                            if (trackPlaying) {
                                runCatching { track.pause() }
                                runCatching { track.flush() }
                                trackPlaying = false
                                needsFadeIn = true
                                _telemetry.value = _telemetry.value.copy(playing = false, bitrateKbps = 0)
                            }
                            continue
                        }

                        if (pausedByFocusLoss) continue

                        if (!trackPlaying) {
                            requestFocusIfNeeded()
                            applyEffectiveVolume()
                            runCatching { track.play() }
                            trackPlaying = true
                            _telemetry.value = _telemetry.value.copy(
                                playing = true,
                                sampleRate = config.sampleRate,
                            )
                        }

                        val pcmToWrite = if (needsFadeIn) {
                            needsFadeIn = false
                            applyLinearFadeIn(nextChunk, config.channels)
                        } else {
                            nextChunk
                        }

                        val written = track.write(pcmToWrite, 0, pcmToWrite.size, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            Log.w(TAG, "AudioTrack.write returned $written")
                            break
                        }
                    }
                } catch (e: Exception) {
                    if (running) {
                        Log.w(TAG, "AudioTrack playback loop ended: ${e.message}")
                    }
                } finally {
                    runCatching { track.pause() }
                    runCatching { track.flush() }
                    runCatching { track.stop() }
                }
            },
            "GlassCarAudioPlayer",
        )
        playbackThread = worker
        worker.start()
        Log.i(TAG, "Started CarAudioPlayer (${config.sampleRate}Hz ${config.channels}ch, trackBuf=${trackBufferBytes}B)")
    }

    private fun takeNextChunk(isPlaying: Boolean): ByteArray? {
        queueLock.withLock {
            if (!isPlaying) {
                // Wait until we have a small jitter cushion (2 chunks = 40ms) before starting playback
                while (running && frameQueue.size < PREBUFFER_CHUNKS && !silenceRequested) {
                    try {
                        queueNotEmpty.awaitNanos(IDLE_WAIT_NANOS)
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
                if (!running || frameQueue.isEmpty()) return null
                return frameQueue.removeFirst()
            } else {
                if (frameQueue.isEmpty()) {
                    if (silenceRequested) return null
                    try {
                        queueNotEmpty.awaitNanos(SILENCE_DRAIN_WAIT_NANOS)
                    } catch (_: InterruptedException) {
                        return null
                    }
                    if (!running || frameQueue.isEmpty()) return null
                }
                return frameQueue.removeFirst()
            }
        }
    }

    private fun stopTrackOnly() {
        running = false
        queueLock.withLock {
            frameQueue.clear()
            silenceRequested = false
            queueNotEmpty.signalAll()
        }
        val thread = playbackThread
        playbackThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300L) }
        }
        val track = activeTrack
        activeTrack = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
    }

    private fun requestFocusIfNeeded() {
        val am = audioManager ?: return
        if (hasAudioFocus) return
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
            .also { focusRequest = it }

        val result = runCatching { am.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        focusRequest = null
        hasAudioFocus = false
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    private fun applyEffectiveVolume() {
        val track = activeTrack ?: return
        val gain = when {
            voiceMuted -> 0.0f
            ttsDucked -> TTS_DUCK_VOLUME
            externalDucked -> EXTERNAL_DUCK_VOLUME
            else -> 1.0f
        }
        runCatching { track.setVolume(gain) }
    }

    private fun applyLinearFadeIn(src: ByteArray, channels: Int): ByteArray {
        val out = src.copyOf()
        val bytesPerFrame = channels * 2
        val totalFrames = out.size / bytesPerFrame
        val rampFrames = minOf(totalFrames, FADE_IN_FRAMES)
        if (rampFrames <= 1) return out

        for (frame in 0 until rampFrames) {
            val scale = frame.toFloat() / rampFrames.toFloat()
            val base = frame * bytesPerFrame
            for (ch in 0 until channels) {
                val idx = base + ch * 2
                val lo = out[idx].toInt() and 0xFF
                val hi = out[idx + 1].toInt()
                val sample = (hi shl 8) or lo
                val scaled = (sample * scale).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[idx] = (scaled and 0xFF).toByte()
                out[idx + 1] = ((scaled shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    companion object {
        private const val TAG = "GlassCarAudioPlayer"
        private const val TARGET_TRACK_BUF_MS = 80
        private const val PREBUFFER_CHUNKS = 2           // 40 ms jitter cushion before playback starts
        private const val MAX_QUEUED_CHUNKS = 7          // 140 ms hard cap for tight lip-sync
        private const val FADE_IN_FRAMES = 192           // 4 ms @ 48 kHz pop-free ramp
        private const val TTS_DUCK_VOLUME = 0.20f
        private const val EXTERNAL_DUCK_VOLUME = 0.25f
        private const val IDLE_WAIT_NANOS = 150_000_000L
        private const val SILENCE_DRAIN_WAIT_NANOS = 120_000_000L
        private const val STATS_WINDOW_MS = 1_000L
    }
}
