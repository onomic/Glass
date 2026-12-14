package app.glass.receiver.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Pure-Kotlin synthesized automotive chimes (<5 KB, zero external audio assets, <15 ms playback).
 *
 * Uses lush warm harmonic fifths/octaves with soft exponential bell decay instead of harsh stock
 * Android DTMF beeps, routed over `USAGE_ASSISTANCE_SONIFICATION` directly to the car speakers.
 */
class GlassChimePlayer {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GlassChimePlayer").apply { isDaemon = true }
    }

    private val wakePcm: ShortArray by lazy {
        synthesizeTwoNoteChime(
            freq1Hz = 523.25,  // C5
            dur1Ms = 120,
            freq2Hz = 783.99,  // G5 (warm rising fifth)
            offset2Ms = 78,
            dur2Ms = 190,
            gain = 0.28,
        )
    }

    private val closePcm: ShortArray by lazy {
        synthesizeTwoNoteChime(
            freq1Hz = 659.25,  // E5
            dur1Ms = 105,
            freq2Hz = 440.0,   // A4 (calm descending close)
            offset2Ms = 68,
            dur2Ms = 155,
            gain = 0.22,
        )
    }

    private val confirmPcm: ShortArray by lazy {
        synthesizeTwoNoteChime(
            freq1Hz = 587.33,  // D5
            dur1Ms = 95,
            freq2Hz = 880.0,   // A5 (crisp confirmation)
            offset2Ms = 72,
            dur2Ms = 185,
            gain = 0.26,
        )
    }

    fun playWakeChime() = playAsync(wakePcm)

    fun playCloseChime() = playAsync(closePcm)

    fun playConfirmChime() = playAsync(confirmPcm)

    fun release() {
        runCatching { executor.shutdownNow() }
    }

    private fun playAsync(pcm: ShortArray) {
        runCatching {
            executor.execute {
                playBlocking(pcm)
            }
        }
    }

    private fun playBlocking(pcm: ShortArray) {
        val byteLen = pcm.size * 2
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(byteLen)
        val bufSize = maxOf(minBuf, byteLen)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.onFailure {
            Log.w(TAG, "Unable to build chime AudioTrack: ${it.message}")
        }.getOrNull() ?: return

        try {
            val written = track.write(pcm, 0, pcm.size)
            if (written > 0) {
                track.play()
                val durationMs = (pcm.size * 1_000L / SAMPLE_RATE) + 45L
                Thread.sleep(durationMs)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.d(TAG, "Chime playback skipped: ${e.message}")
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun synthesizeTwoNoteChime(
        freq1Hz: Double,
        dur1Ms: Int,
        freq2Hz: Double,
        offset2Ms: Int,
        dur2Ms: Int,
        gain: Double,
    ): ShortArray {
        val totalMs = maxOf(dur1Ms, offset2Ms + dur2Ms) + 15
        val totalSamples = (SAMPLE_RATE * totalMs) / 1_000
        val out = ShortArray(totalSamples)

        val n1Len = (SAMPLE_RATE * dur1Ms) / 1_000
        val n2Start = (SAMPLE_RATE * offset2Ms) / 1_000
        val n2Len = (SAMPLE_RATE * dur2Ms) / 1_000
        val attackSamples = (SAMPLE_RATE * 10) / 1_000 // 10 ms soft attack prevents clicks

        for (i in 0 until totalSamples) {
            var mix = 0.0
            if (i < n1Len) {
                val t = i.toDouble() / SAMPLE_RATE
                val env = if (i < attackSamples) {
                    i.toDouble() / attackSamples
                } else {
                    exp(-5.2 * (i - attackSamples).toDouble() / n1Len.coerceAtLeast(1))
                }
                val tone = sin(2.0 * PI * freq1Hz * t) + 0.14 * sin(2.0 * PI * freq1Hz * 2.0 * t)
                mix += tone * env
            }
            if (i >= n2Start && i < n2Start + n2Len) {
                val localI = i - n2Start
                val t = localI.toDouble() / SAMPLE_RATE
                val env = if (localI < attackSamples) {
                    localI.toDouble() / attackSamples
                } else {
                    exp(-4.6 * (localI - attackSamples).toDouble() / n2Len.coerceAtLeast(1))
                }
                val tone = sin(2.0 * PI * freq2Hz * t) + 0.12 * sin(2.0 * PI * freq2Hz * 2.0 * t)
                mix += tone * env
            }
            val scaled = (mix * gain * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = scaled.toShort()
        }
        return out
    }

    companion object {
        private const val TAG = "GlassChimePlayer"
        private const val SAMPLE_RATE = 48_000
    }
}
