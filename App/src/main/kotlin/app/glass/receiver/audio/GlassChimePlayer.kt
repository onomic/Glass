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
 * Pure-Kotlin synthesized automotive chimes (<5 KB, zero external assets, instant playback).
 *
 * Routed over `USAGE_MEDIA` (`STREAM_MUSIC`) at 48 kHz STEREO (`MODE_STREAM`) — the exact
 * proven path that plays loudly and reliably on BOTH Pixel Tablet and FYT UIS7862 head units
 * (where `USAGE_ASSISTANCE_SONIFICATION` / `MODE_STATIC` mono is frequently muted by the MCU HAL).
 */
class GlassChimePlayer {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GlassChimePlayer").apply { isDaemon = true }
    }

    private val wakePcm: ShortArray by lazy {
        synthesizeStereoTwoNoteChime(
            freq1Hz = 523.25,  // C5
            dur1Ms = 130,
            freq2Hz = 783.99,  // G5 (warm rising fifth)
            offset2Ms = 82,
            dur2Ms = 210,
            gain = 0.50,
        )
    }

    private val closePcm: ShortArray by lazy {
        synthesizeStereoTwoNoteChime(
            freq1Hz = 659.25,  // E5
            dur1Ms = 110,
            freq2Hz = 440.0,   // A4 (calm descending close)
            offset2Ms = 70,
            dur2Ms = 175,
            gain = 0.40,
        )
    }

    private val confirmPcm: ShortArray by lazy {
        synthesizeStereoTwoNoteChime(
            freq1Hz = 587.33,  // D5
            dur1Ms = 100,
            freq2Hz = 880.0,   // A5 (crisp confirmation)
            offset2Ms = 74,
            dur2Ms = 200,
            gain = 0.46,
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
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(8_192)
        val bufSize = maxOf(minBuf * 2, 16_384)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            Log.w(TAG, "Unable to build chime AudioTrack: ${it.message}")
        }.getOrNull() ?: return

        try {
            track.setVolume(1.0f)
            track.play()
            var offset = 0
            while (offset < pcm.size) {
                val chunk = minOf(2_048, pcm.size - offset)
                val written = track.write(pcm, offset, chunk, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            // Let hardware DMA buffer finish draining before stopping
            Thread.sleep(90L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.d(TAG, "Chime playback skipped: ${e.message}")
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun synthesizeStereoTwoNoteChime(
        freq1Hz: Double,
        dur1Ms: Int,
        freq2Hz: Double,
        offset2Ms: Int,
        dur2Ms: Int,
        gain: Double,
    ): ShortArray {
        val leadPadFrames = (SAMPLE_RATE * 18) / 1_000   // 18 ms warm-up pad prevents amp gate clipping
        val tailPadFrames = (SAMPLE_RATE * 55) / 1_000   // 55 ms clean decay tail
        val bodyMs = maxOf(dur1Ms, offset2Ms + dur2Ms) + 15
        val bodyFrames = (SAMPLE_RATE * bodyMs) / 1_000
        val totalFrames = leadPadFrames + bodyFrames + tailPadFrames
        val out = ShortArray(totalFrames * 2) // Stereo L/R interleaved

        val n1Len = (SAMPLE_RATE * dur1Ms) / 1_000
        val n2Start = (SAMPLE_RATE * offset2Ms) / 1_000
        val n2Len = (SAMPLE_RATE * dur2Ms) / 1_000
        val attackFrames = (SAMPLE_RATE * 8) / 1_000 // 8 ms soft attack eliminates clicks

        for (i in 0 until bodyFrames) {
            var mix = 0.0
            if (i < n1Len) {
                val t = i.toDouble() / SAMPLE_RATE
                val env = if (i < attackFrames) {
                    i.toDouble() / attackFrames
                } else {
                    exp(-4.6 * (i - attackFrames).toDouble() / n1Len.coerceAtLeast(1))
                }
                val tone = sin(2.0 * PI * freq1Hz * t) + 0.16 * sin(2.0 * PI * freq1Hz * 2.0 * t)
                mix += tone * env
            }
            if (i >= n2Start && i < n2Start + n2Len) {
                val localI = i - n2Start
                val t = localI.toDouble() / SAMPLE_RATE
                val env = if (localI < attackFrames) {
                    localI.toDouble() / attackFrames
                } else {
                    exp(-4.1 * (localI - attackFrames).toDouble() / n2Len.coerceAtLeast(1))
                }
                val tone = sin(2.0 * PI * freq2Hz * t) + 0.14 * sin(2.0 * PI * freq2Hz * 2.0 * t)
                mix += tone * env
            }
            val sample = (mix * gain * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            val stereoIdx = (leadPadFrames + i) * 2
            out[stereoIdx] = sample
            out[stereoIdx + 1] = sample
        }
        return out
    }

    companion object {
        private const val TAG = "GlassChimePlayer"
        private const val SAMPLE_RATE = 48_000
    }
}
