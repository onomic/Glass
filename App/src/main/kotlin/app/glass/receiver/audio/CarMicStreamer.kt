package app.glass.receiver.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import app.glass.protocol.AudioConfig
import app.glass.protocol.AudioFraming
import app.glass.protocol.AudioPacket
import app.glass.protocol.GlassConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.sqrt
import kotlin.math.tanh

data class CarMicTelemetry(
    val streaming: Boolean = false,
    val testing: Boolean = false,
    val playingBackTest: Boolean = false,
    val rmsLevel: Float = 0f,
    val clipping: Boolean = false,
    val permissionMissing: Boolean = false,
    val statusLabel: String = "Idle · 0 kbps",
)

data class CarMicCaptureOptions(
    val gainMultiplier: Float = 1.5f,
    val useVoiceRecognitionSource: Boolean = false,
    val noiseFilterEnabled: Boolean = true,
)

/**
 * On-demand Car Head-Unit Microphone Capture & Wi-Fi PCM Uplink Engine (`TCP 52704`).
 *
 * Designed specifically around FYT UIS7862 head-unit quirks:
 * - Defaults to `MediaRecorder.AudioSource.MIC` (bypassing FYT's aggressive `VOICE_RECOGNITION`
 *   HAL noise-gate that clips the first word), with a Settings toggle to switch sources
 * - Soft-limiting gain booster (`1.0×` – `2.5×`) for quiet external/internal cabin mic wiring
 * - Optional Android `NoiseSuppressor` + `AutomaticGainControl` for highway road noise
 * - Live normalized RMS level (`0..1`) driving the 2B Taskbar Morph, 4A Voice Reply waveform,
 *   and Receiver Settings 16-segment VU meter + 2-second self-playback cabin test
 * - Strictly on-demand: `0 kbps` and mic hardware completely closed whenever idle
 */
class CarMicStreamer(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    private val _telemetry = MutableStateFlow(CarMicTelemetry())
    val telemetry: StateFlow<CarMicTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var activeSocket: Socket? = null

    private var captureJob: Job? = null

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startStreamingToPhone(
        hostIp: String,
        options: CarMicCaptureOptions,
        micPort: Int = GlassConstants.DEFAULT_MIC_PORT,
    ): Boolean {
        stop()
        if (!hasRecordPermission()) {
            _telemetry.value = CarMicTelemetry(
                permissionMissing = true,
                statusLabel = "Mic permission required",
            )
            return false
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val socket = Socket()
            var record: AudioRecord? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null
            try {
                socket.connect(InetSocketAddress(hostIp, micPort), CONNECT_TIMEOUT_MS)
                socket.tcpNoDelay = true
                socket.sendBufferSize = SEND_BUFFER_BYTES
                activeSocket = socket

                val built = buildAudioRecord(options)
                if (built == null) {
                    _telemetry.value = CarMicTelemetry(statusLabel = "Car mic unavailable")
                    return@launch
                }
                record = built
                val effects = attachAudioEffects(record, options.noiseFilterEnabled)
                ns = effects.first
                agc = effects.second

                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), OUT_STREAM_BUF_BYTES))
                val cfg = AudioConfig(
                    sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
                    channels = GlassConstants.DEFAULT_MIC_CHANNELS,
                    bitsPerSample = GlassConstants.DEFAULT_MIC_BITS_PER_SAMPLE,
                )
                AudioFraming.write(out, AudioPacket.Config(cfg, ptsUs = 0L), flush = true)

                val chunkBytes = (cfg.sampleRate / 50) * cfg.bytesPerFrame // 20 ms @ 16kHz mono = 640 B
                val pcmBuf = ByteArray(chunkBytes)
                val startNs = System.nanoTime()
                var lastUiUpdateMs = 0L

                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                record.startRecording()
                _telemetry.value = CarMicTelemetry(
                    streaming = true,
                    statusLabel = "Live 16 kHz · 256 kbps",
                )
                Log.i(TAG, "Car Mic streaming to $hostIp:$micPort (gain=${options.gainMultiplier}x)")

                while (isActive && !socket.isClosed) {
                    val read = record.read(pcmBuf, 0, pcmBuf.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) {
                        if (read < 0) Log.w(TAG, "Car Mic AudioRecord.read returned $read")
                        break
                    }
                    val (rms, clipped) = applyGainAndMeasure(pcmBuf, read, options.gainMultiplier)
                    val payload = if (read == pcmBuf.size) pcmBuf.copyOf() else pcmBuf.copyOf(read)
                    val ptsUs = (System.nanoTime() - startNs) / 1_000L
                    AudioFraming.write(out, AudioPacket.Frame(ptsUs = ptsUs, data = payload), flush = true)

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUiUpdateMs >= UI_METER_INTERVAL_MS) {
                        lastUiUpdateMs = now
                        _telemetry.value = CarMicTelemetry(
                            streaming = true,
                            rmsLevel = rms,
                            clipping = clipped,
                            statusLabel = if (clipped) "Hot / clipping" else "Live 16 kHz · 256 kbps",
                        )
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (isActive) {
                    Log.d(TAG, "Car Mic stream ended: ${e.message}")
                }
            } finally {
                releaseEffects(ns, agc)
                runCatching { record?.stop() }
                runCatching { record?.release() }
                if (activeSocket === socket) activeSocket = null
                runCatching { socket.close() }
                _telemetry.value = CarMicTelemetry(statusLabel = "Idle · 0 kbps")
                Log.i(TAG, "Car Mic streaming stopped")
            }
        }
        return true
    }

    /**
     * Local cabin calibration test in Receiver Settings: drives the live 16-segment VU meter
     * and optionally records ~2.2s and plays it back through the car speakers so the driver
     * can verify Subaru mic clarity & gain while parked.
     */
    fun startLocalCalibrationTest(
        optionsProvider: () -> CarMicCaptureOptions,
        playBackSampleAfter: Boolean = false,
    ): Boolean {
        stop()
        if (!hasRecordPermission()) {
            _telemetry.value = CarMicTelemetry(
                permissionMissing = true,
                statusLabel = "Tap again after allowing Mic permission",
            )
            return false
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val initialOpts = optionsProvider()
            var record: AudioRecord? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null
            val recordedSample = if (playBackSampleAfter) ByteArrayOutputStream(80_000) else null

            try {
                val built = buildAudioRecord(initialOpts)
                if (built == null) {
                    _telemetry.value = CarMicTelemetry(statusLabel = "Car mic unavailable")
                    return@launch
                }
                record = built
                val effects = attachAudioEffects(record, initialOpts.noiseFilterEnabled)
                ns = effects.first
                agc = effects.second

                val chunkBytes = (GlassConstants.DEFAULT_MIC_SAMPLE_RATE / 50) * 2
                val pcmBuf = ByteArray(chunkBytes)
                val startMs = SystemClock.elapsedRealtime()
                var lastUiUpdateMs = 0L

                record.startRecording()
                _telemetry.value = CarMicTelemetry(
                    testing = true,
                    statusLabel = if (playBackSampleAfter) "Recording 2.5s sample…" else "Live Cabin VU Test",
                )

                while (isActive) {
                    val elapsed = SystemClock.elapsedRealtime() - startMs
                    if (playBackSampleAfter && elapsed >= PLAYBACK_SAMPLE_MS) {
                        break
                    }
                    val read = record.read(pcmBuf, 0, pcmBuf.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) break

                    val liveOpts = optionsProvider()
                    val (rms, clipped) = applyGainAndMeasure(pcmBuf, read, liveOpts.gainMultiplier)
                    recordedSample?.write(pcmBuf, 0, read)

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUiUpdateMs >= UI_METER_INTERVAL_MS) {
                        lastUiUpdateMs = now
                        _telemetry.value = CarMicTelemetry(
                            testing = true,
                            rmsLevel = rms,
                            clipping = clipped,
                            statusLabel = when {
                                playBackSampleAfter -> "Speak now… (${((PLAYBACK_SAMPLE_MS - elapsed) / 1000L) + 1}s)"
                                clipped -> "Hot / clipping — lower gain"
                                rms > 0.14f -> "Crisp voice level"
                                else -> "Listening to cabin…"
                            },
                        )
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Cabin mic test ended: ${e.message}")
            } finally {
                releaseEffects(ns, agc)
                runCatching { record?.stop() }
                runCatching { record?.release() }
            }

            // Optional self-playback so the user immediately hears their Subaru mic clarity!
            val sampleBytes = recordedSample?.toByteArray()
            if (playBackSampleAfter && isActive && sampleBytes != null && sampleBytes.size > 3_200) {
                _telemetry.value = CarMicTelemetry(
                    testing = true,
                    playingBackTest = true,
                    rmsLevel = 0.45f,
                    statusLabel = "Playing back your cabin mic…",
                )
                playBackRecordedSample(sampleBytes)
            }
            _telemetry.value = CarMicTelemetry(statusLabel = "Idle · 0 kbps")
        }
        return true
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        val sock = activeSocket
        activeSocket = null
        runCatching { sock?.close() }
        _telemetry.value = CarMicTelemetry(statusLabel = "Idle · 0 kbps")
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(options: CarMicCaptureOptions): AudioRecord? {
        val sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE
        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(sampleRate / 10)
        val bufSize = maxOf(minBuf * 2, (sampleRate / 10) * 2)

        val preferredSources = if (options.useVoiceRecognitionSource) {
            listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        } else {
            listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT)
        }

        for (src in preferredSources) {
            val rec = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .build()
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun attachAudioEffects(
        record: AudioRecord,
        enabled: Boolean,
    ): Pair<NoiseSuppressor?, AutomaticGainControl?> {
        if (!enabled) return null to null
        val sessionId = record.audioSessionId
        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.apply { this.enabled = true }
            } else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(sessionId)?.apply { this.enabled = true }
            } else null
        }.getOrNull()
        return ns to agc
    }

    private fun releaseEffects(ns: NoiseSuppressor?, agc: AutomaticGainControl?) {
        runCatching { ns?.release() }
        runCatching { agc?.release() }
    }

    /**
     * Applies configurable gain with soft `tanh` limiting (eliminates harsh digital clipping on FYT)
     * and returns normalized visual RMS `[0f..1f]` + clipping flag.
     */
    private fun applyGainAndMeasure(
        pcmLe: ByteArray,
        length: Int,
        gain: Float,
    ): Pair<Float, Boolean> {
        val safeGain = gain.coerceIn(0.5f, 3.5f)
        var sumSq = 0.0
        var sampleCount = 0
        var peakNorm = 0f

        var i = 0
        val limit = length - 1
        while (i < limit) {
            val lo = pcmLe[i].toInt() and 0xFF
            val hi = pcmLe[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val normalized = (sample / 32768.0) * safeGain
            // Soft knee limiter above 0.85 so shouting never squares off into harsh distortion
            val limited = if (kotlin.math.abs(normalized) > 0.85) {
                tanh(normalized)
            } else {
                normalized
            }
            val outSample = (limited * 32767.0).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcmLe[i] = (outSample and 0xFF).toByte()
            pcmLe[i + 1] = ((outSample shr 8) and 0xFF).toByte()

            val absNorm = kotlin.math.abs(limited).toFloat()
            if (absNorm > peakNorm) peakNorm = absNorm
            sumSq += limited * limited
            sampleCount++
            i += 2
        }

        val rms = if (sampleCount > 0) sqrt(sumSq / sampleCount).toFloat() else 0f
        // Boost visual meter curve slightly so natural speech reads clearly in 0.25..0.85 range
        val visualLevel = (rms * 3.2f).coerceIn(0f, 1f)
        val clipping = peakNorm >= 0.94f
        return visualLevel to clipping
    }

    private fun playBackRecordedSample(pcmBytes: ByteArray) {
        val sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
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
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 16_384))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        try {
            track.play()
            var offset = 0
            while (offset < pcmBytes.size) {
                val chunk = minOf(3_200, pcmBytes.size - offset)
                val written = track.write(pcmBytes, offset, chunk, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            Thread.sleep(220L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    companion object {
        private const val TAG = "GlassCarMicStreamer"
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val SEND_BUFFER_BYTES = 32 * 1024
        private const val OUT_STREAM_BUF_BYTES = 4 * 1024
        private const val UI_METER_INTERVAL_MS = 45L
        private const val PLAYBACK_SAMPLE_MS = 2_500L
    }
}
