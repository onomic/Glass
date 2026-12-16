package app.glass.sender.audio

import app.glass.protocol.VoicePauseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class CarMicVadTest {

    private val sampleRate = 16_000
    private val chunkSamples = 320 // 20 ms @ 16 kHz mono
    private val chunkBytes = chunkSamples * 2

    private data class SimResult(
        val stopReason: String?,
        val stopTimeMs: Long,
        val heardSpeech: Boolean,
        val floorRms: Float,
        val peakRms: Float,
    )

    private fun synthesizeChunk(
        chunkIndex: Int,
        speechAmp: Double = 0.0,
        speechFreqHz: Double = 650.0,
        noiseAmp: Double = 0.0,
        rumbleAmp: Double = 0.0,
        hissAmp: Double = 0.0,
        dcOffset: Double = 0.0,
        rng: Random = Random(chunkIndex * 7919 + 17),
    ): ByteArray {
        val out = ByteArray(chunkBytes)
        val baseSample = chunkIndex * chunkSamples
        for (i in 0 until chunkSamples) {
            val t = (baseSample + i).toDouble() / sampleRate
            var v = dcOffset
            if (speechAmp > 0.0) {
                // Multi-harmonic speech-like vocal tone (F0 + F1 + F2)
                v += speechAmp * (
                    0.55 * sin(2.0 * PI * speechFreqHz * t) +
                        0.30 * sin(2.0 * PI * (speechFreqHz * 2.1) * t) +
                        0.15 * sin(2.0 * PI * (speechFreqHz * 3.3) * t)
                    )
            }
            if (rumbleAmp > 0.0) {
                // Low-frequency Subaru engine / road drone (~80 Hz)
                v += rumbleAmp * sin(2.0 * PI * 80.0 * t)
            }
            if (hissAmp > 0.0) {
                // High-frequency HVAC/mic hiss (~6 kHz)
                v += hissAmp * sin(2.0 * PI * 6_000.0 * t)
            }
            if (noiseAmp > 0.0) {
                v += (rng.nextDouble() * 2.0 - 1.0) * noiseAmp
            }
            val s = v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun runSim(
        mode: VoicePauseMode,
        isReply: Boolean = false,
        maxSimMs: Long = 15_000L,
        maxDurationMs: Long = 35_000L,
        chunkProvider: (chunkIndex: Int, elapsedMs: Long) -> ByteArray,
    ): SimResult {
        val startMs = 10_000L
        val vad = CarMicVad(
            pauseMode = mode,
            isReply = isReply,
            initialWaitMs = 8_000L,
            maxDurationMs = maxDurationMs,
            startMs = startMs,
        )
        var byteOffset = 0
        val totalChunks = (maxSimMs / 20L).toInt()
        for (idx in 0 until totalChunks) {
            val elapsedMs = idx * 20L
            val nowMs = startMs + elapsedMs
            val chunk = chunkProvider(idx, elapsedMs)
            vad.processChunk(chunk, byteOffset, byteOffset + chunk.size, nowMs)
            byteOffset += chunk.size
            // Watchdog ticks every 60 ms just like VoiceAssistantCoordinator
            if (idx % 3 == 0) {
                val reason = vad.checkStopReason(nowMs)
                if (reason != null) {
                    return SimResult(
                        stopReason = reason,
                        stopTimeMs = elapsedMs,
                        heardSpeech = vad.heardSpeech,
                        floorRms = vad.ambientFloorRms,
                        peakRms = vad.speechPeakRms,
                    )
                }
            }
        }
        return SimResult(
            stopReason = null,
            stopTimeMs = maxSimMs,
            heardSpeech = vad.heardSpeech,
            floorRms = vad.ambientFloorRms,
            peakRms = vad.speechPeakRms,
        )
    }

    @Test
    fun fastModeStopsPromptlyAfterShortCommandInQuietCar() {
        val res = runSim(VoicePauseMode.FAST) { idx, t ->
            val talking = t in 400L..1_800L
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 3_500.0 else 0.0,
                noiseAmp = 220.0,
            )
        }
        assertTrue("Expected speech onset", res.heardSpeech)
        assertNotNull("Expected VAD stop", res.stopReason)
        assertTrue("Expected vad_silence reason, got ${res.stopReason}", res.stopReason!!.startsWith("vad_silence_"))
        // Speech ended at 1800ms + 1200ms trailing silence = ~3000ms
        assertTrue("Expected stop ~3000ms, got ${res.stopTimeMs}ms", res.stopTimeMs in 2_900L..3_300L)
    }

    @Test
    fun naturalModePreservesMidSentencePauseThenStopsCleanly() {
        val res = runSim(VoicePauseMode.NATURAL) { idx, t ->
            // Talk 400..1600ms, pause 1.4s (1600..3000ms), continue 3000..4400ms, then silence
            val talking = (t in 400L..1_600L) || (t in 3_000L..4_400L)
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 3_200.0 else 0.0,
                noiseAmp = 300.0,
            )
        }
        assertTrue(res.heardSpeech)
        assertNotNull("Expected VAD stop after full sentence", res.stopReason)
        assertTrue("Expected vad_silence reason, got ${res.stopReason}", res.stopReason!!.startsWith("vad_silence_"))
        // Spoken span > 3s (400..4400ms = 4000ms) -> 2500ms trailing silence -> stop around ~6900ms
        assertTrue("Should NOT cut off during 1.4s mid-sentence pause; stopped at ${res.stopTimeMs}ms", res.stopTimeMs >= 6_600L)
        assertTrue("Should stop promptly after full sentence; stopped at ${res.stopTimeMs}ms", res.stopTimeMs <= 7_300L)
    }

    @Test
    fun manualModeNeverAutoStopsOnLongPause() {
        val res = runSim(VoicePauseMode.MANUAL, maxSimMs = 10_000L) { idx, t ->
            val talking = t in 400L..1_800L
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 3_500.0 else 0.0,
                noiseAmp = 250.0,
            )
        }
        assertTrue(res.heardSpeech)
        assertNull("Manual mode should wait for tap instead of auto-stopping", res.stopReason)
    }

    @Test
    fun highwayNoiseWithFluctuatingRoadGustsDoesNotHangListening() {
        val res = runSim(VoicePauseMode.NATURAL, maxSimMs = 12_000L) { idx, t ->
            val talking = t in 500L..2_200L
            // Fluctuating highway cabin noise: base 550 with periodic 120ms asphalt gusts up to 900
            val gust = if ((t / 600L) % 2L == 0L && (t % 600L) < 120L) 900.0 else 550.0
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 4_200.0 else 0.0,
                noiseAmp = gust,
                rumbleAmp = 2_400.0,
                hissAmp = 900.0,
            )
        }
        assertTrue(res.heardSpeech)
        assertNotNull("Must stop in fluctuating highway noise, not hang!", res.stopReason)
        assertTrue("Expected vad_silence, got ${res.stopReason}", res.stopReason!!.startsWith("vad_silence_"))
        assertTrue("Expected stop within ~2-3.5s after speech ended at 2200ms, got ${res.stopTimeMs}ms", res.stopTimeMs in 4_000L..5_800L)
    }

    @Test
    fun agcGainPumpingAfterSpeechBreaksOutInsteadOfDeadlocking() {
        // Reproduces the exact v0.8.4 bug: hardware AGC doubles background hiss right after speech stops!
        val res = runSim(VoicePauseMode.FAST, maxSimMs = 12_000L) { idx, t ->
            val talking = t in 400L..2_000L
            // Before & during speech: noiseAmp=500. After speech stops: AGC ramps noise up to 1300!
            val noise = when {
                t < 2_000L -> 500.0
                t < 2_600L -> 500.0 + (t - 2_000L) * (800.0 / 600.0)
                else -> 1_300.0
            }
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 4_000.0 else 0.0,
                noiseAmp = noise,
            )
        }
        assertTrue(res.heardSpeech)
        assertNotNull("AGC gain-pumping must NEVER deadlock VAD!", res.stopReason)
        assertTrue("Expected vad_silence, got ${res.stopReason}", res.stopReason!!.startsWith("vad_silence_"))
        // Should adapt to stationary elevated floor and stop well before 6s (not hang to 35s!)
        assertTrue("Expected breakout stop <= 5500ms, got ${res.stopTimeMs}ms", res.stopTimeMs <= 5_500L)
    }

    @Test
    fun heavyLowFrequencyEngineRumbleAndDcOffsetAreRejected() {
        val res = runSim(VoicePauseMode.FAST, maxSimMs = 10_000L) { idx, t ->
            val talking = t in 500L..1_900L
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 3_500.0 else 0.0,
                noiseAmp = 250.0,
                rumbleAmp = 3_800.0, // Strong 80 Hz engine drone
                dcOffset = 1_500.0, // FYT mic DC bias
            )
        }
        assertTrue(res.heardSpeech)
        assertNotNull("Engine rumble must not keep VAD listening forever", res.stopReason)
        assertTrue("Expected vad_silence, got ${res.stopReason}", res.stopReason!!.startsWith("vad_silence_"))
        assertTrue("Expected stop ~3100ms, got ${res.stopTimeMs}ms", res.stopTimeMs in 2_900L..3_600L)
    }

    @Test
    fun single20MsRoadBumpClicksDuringSilenceDoNotResetPauseTimer() {
        val res = runSim(VoicePauseMode.FAST, maxSimMs = 8_000L) { idx, t ->
            val talking = t in 400L..1_800L
            // Inject loud 20ms road-bump/turn-signal clicks every 400ms during trailing silence
            val click = !talking && t > 1_800L && (t % 400L == 0L)
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 3_500.0 else if (click) 6_000.0 else 0.0,
                noiseAmp = 260.0,
            )
        }
        assertTrue(res.heardSpeech)
        assertNotNull("20ms clicks must not reset silence timer", res.stopReason)
        assertTrue("Expected stop ~3000ms despite clicks, got ${res.stopTimeMs}ms", res.stopTimeMs in 2_900L..3_300L)
    }

    @Test
    fun longContinuousMonologueDoesNotCutOffEarly() {
        val res = runSim(VoicePauseMode.FAST, maxSimMs = 12_000L) { idx, t ->
            // 6 seconds of realistic syllable-modulated continuous speech (500..6500ms)
            val inSpeech = t in 500L..6_500L
            val syllablePhase = (t % 260L)
            val amp = if (inSpeech && syllablePhase < 200L) 3_200.0 else 0.0
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = amp,
                noiseAmp = 350.0,
            )
        }
        assertTrue(res.heardSpeech)
        assertNotNull("Should stop after monologue ends", res.stopReason)
        assertTrue("Must NOT cut off mid-monologue! Stopped at ${res.stopTimeMs}ms", res.stopTimeMs >= 7_800L)
        assertTrue("Should stop promptly after monologue ends at 6500ms, stopped at ${res.stopTimeMs}ms", res.stopTimeMs <= 8_500L)
    }

    @Test
    fun immediateSpeechAtZeroMsStillTriggersAndStopsCleanly() {
        val res = runSim(VoicePauseMode.FAST, maxSimMs = 8_000L) { idx, t ->
            val talking = t in 0L..1_200L
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 3_800.0 else 0.0,
                noiseAmp = 250.0,
            )
        }
        assertTrue("Immediate speech at t=0 must trigger onset", res.heardSpeech)
        assertNotNull(res.stopReason)
        assertTrue("Expected stop ~2400ms, got ${res.stopTimeMs}ms", res.stopTimeMs in 2_200L..2_700L)
    }

    @Test
    fun loudCabinOpeningSilenceDoesNotFalseTriggerBeforeDriverSpeaks() {
        val res = runSim(VoicePauseMode.FAST, maxSimMs = 10_000L) { idx, t ->
            // Loud steady cabin noise (RMS ~1100) for first 2.5s, driver speaks 2500..3700ms
            val talking = t in 2_500L..3_700L
            synthesizeChunk(
                chunkIndex = idx,
                speechAmp = if (talking) 5_500.0 else 0.0,
                noiseAmp = 2_400.0,
            )
        }
        assertTrue("Driver speech at 2500ms should trigger onset", res.heardSpeech)
        assertNotNull(res.stopReason)
        // Must NOT have false-triggered at t=60ms and stopped at t=1260ms!
        assertTrue("Must wait for driver speech at 2500ms; stopped early at ${res.stopTimeMs}ms", res.stopTimeMs >= 4_700L)
        assertTrue("Should stop promptly after speech ends at 3700ms; stopped at ${res.stopTimeMs}ms", res.stopTimeMs <= 5_400L)
        assertEquals("vad_silence_1200ms", res.stopReason)
    }
}
