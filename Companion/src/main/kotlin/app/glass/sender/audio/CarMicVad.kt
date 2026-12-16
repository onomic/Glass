package app.glass.sender.audio

import app.glass.protocol.VoicePauseMode
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Pure-Kotlin automotive speech-band Voice Activity Detector (VAD) for 16 kHz mono 16-bit PCM
 * streamed in 20 ms chunks from the car head unit (`CarMicStreamer` -> `CarMicServer`).
 *
 * Key design properties for driving cabins (Subaru / FYT UIS7862 + Android `AGC` / `NoiseSuppressor`):
 * 1. **200 Hz – 3000 Hz 1-pole IIR band-pass** applied ONLY to VAD energy estimation (the raw PCM
 *    uploaded to Gemini remains completely untouched). Preserves ~0 dB gain across human vocal
 *    formants (300–2500 Hz) while attenuating DC offset, low-frequency engine/road rumble (<150 Hz),
 *    and high-frequency HVAC/mic/AGC hiss (>4 kHz).
 * 2. **Dual-window ambient floor tracker**:
 *    - A 4.0 s rolling 15th-percentile floor tracks ambient cabin noise reliably even during long
 *      continuous sentences.
 *    - A 1.0 s stationarity detector (`p85 <= 2.0 * p15 + 80`) detects when speech has stopped and
 *      hardware AGC or rising highway noise has elevated the steady background floor, immediately
 *      updating the floor to the stationary median so VAD can never freeze or deadlock on "Listening".
 * 3. **Proven automotive hold margin + SNR gating + 60 ms debounce**:
 *    - `holdThreshold = max(300, ambientFloor * 1.95, ambientFloor + 0.22 * (speechPeak - ambientFloor))`
 *    - Requires 60 ms (3 consecutive 20 ms chunks) to trigger onset OR reset trailing silence, so
 *      single 20–40 ms road bumps, turn-signal clicks, or mic-open pops never falsely trigger or
 *      reset the pause timer.
 */
internal class CarMicVad(
    val pauseMode: VoicePauseMode,
    val isReply: Boolean,
    val initialWaitMs: Long,
    val maxDurationMs: Long,
    val startMs: Long,
) {
    private val heardSpeechFlag = AtomicBoolean(false)
    private val receivedAnyPcmFlag = AtomicBoolean(false)
    private val firstPcmMs = AtomicLong(0L)
    private val firstSpeechMs = AtomicLong(0L)
    private val lastSpeechMs = AtomicLong(startMs)

    // 240 Hz 2nd-order HPF + 3000 Hz LPF band-pass filter state (VAD energy measurement only)
    private var filterInitialized = false
    private var prevSample = 0f
    private var hp1State = 0f
    private var prevHp1 = 0f
    private var hp2State = 0f
    private var lpState = 0f

    // Long (4.0 s) & short (1.0 s) energy rings
    private val longRing = FloatArray(LONG_WINDOW_CHUNKS)
    private val longSortScratch = FloatArray(LONG_WINDOW_CHUNKS)
    private var longCount = 0
    private var longIdx = 0

    private val shortRing = FloatArray(SHORT_WINDOW_CHUNKS)
    private val shortSortScratch = FloatArray(SHORT_WINDOW_CHUNKS)
    private var shortCount = 0
    private var shortIdx = 0

    @Volatile
    var ambientFloorRms: Float = INITIAL_NOISE_FLOOR_RMS
        private set

    @Volatile
    var speechPeakRms: Float = INITIAL_NOISE_FLOOR_RMS * 3f
        private set

    private var utterancePeakRms: Float = INITIAL_NOISE_FLOOR_RMS * 3f
    private var consecutiveOnsetChunks = 0
    private var consecutiveHoldChunks = 0

    @Volatile
    var firstSpeechByteOffset: Int = -1
        private set

    @Volatile
    var lastSpeechByteOffset: Int = 0
        private set

    val heardSpeech: Boolean
        get() = heardSpeechFlag.get()

    val receivedAnyPcm: Boolean
        get() = receivedAnyPcmFlag.get()

    /**
     * Feeds one incoming PCM16 little-endian audio chunk (typically 20 ms = 640 bytes @ 16 kHz mono).
     * Must be called sequentially from the audio reader thread.
     */
    fun processChunk(
        chunk: ByteArray,
        chunkStartByte: Int,
        chunkEndByte: Int,
        nowMs: Long,
    ) {
        if (chunk.isEmpty()) return
        if (receivedAnyPcmFlag.compareAndSet(false, true)) {
            firstPcmMs.set(nowMs)
        }

        val rms = computeBandPassRmsPcm16(chunk)

        longRing[longIdx] = rms
        longIdx = (longIdx + 1) % LONG_WINDOW_CHUNKS
        if (longCount < LONG_WINDOW_CHUNKS) longCount++

        shortRing[shortIdx] = rms
        shortIdx = (shortIdx + 1) % SHORT_WINDOW_CHUNKS
        if (shortCount < SHORT_WINDOW_CHUNKS) shortCount++

        val longFloor = computePercentile(longRing, longSortScratch, longCount, LONG_FLOOR_PERCENTILE)

        if (!heardSpeechFlag.get()) {
            ambientFloorRms = if (longCount <= CALIBRATION_CHUNKS) {
                // During the opening 160 ms, cap initial floor at 900 so speaking immediately at
                // t=0 triggers onset while loud cabin noise (~1000-1500) still won't false-trigger.
                longFloor.coerceIn(MIN_NOISE_FLOOR_RMS, INITIAL_CALIBRATION_FLOOR_CAP_RMS)
            } else {
                longFloor.coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
            }

            val onsetThreshold = maxOf(MIN_SPEECH_ONSET_RMS, ambientFloorRms * SPEECH_ONSET_MULTIPLIER)
                .coerceAtMost(MAX_SPEECH_ONSET_RMS)

            if (rms >= onsetThreshold) {
                consecutiveOnsetChunks++
                if (consecutiveOnsetChunks >= SPEECH_ONSET_CHUNKS) {
                    heardSpeechFlag.set(true)
                    firstSpeechMs.set(nowMs)
                    lastSpeechMs.set(nowMs)
                    speechPeakRms = maxOf(rms, ambientFloorRms * 2.5f)
                    utterancePeakRms = speechPeakRms
                    consecutiveHoldChunks = SPEECH_HOLD_CHUNKS
                    firstSpeechByteOffset =
                        (chunkStartByte - chunk.size * (SPEECH_ONSET_CHUNKS - 1)).coerceAtLeast(0)
                    lastSpeechByteOffset = chunkEndByte
                }
            } else {
                consecutiveOnsetChunks = 0
            }
            return
        }

        // Update speech envelopes
        if (rms > speechPeakRms) {
            speechPeakRms = speechPeakRms * 0.70f + rms * 0.30f
        } else {
            speechPeakRms = maxOf(ambientFloorRms * 2.0f, speechPeakRms * SPEECH_PEAK_DECAY_PER_CHUNK)
        }
        if (rms > utterancePeakRms) {
            utterancePeakRms = utterancePeakRms * 0.75f + rms * 0.25f
        } else {
            utterancePeakRms = maxOf(speechPeakRms, utterancePeakRms * UTTERANCE_PEAK_DECAY_PER_CHUNK)
        }

        // Dual-stage ambient floor update (active speech vs. stationary post-speech noise)
        val baseFloor = longFloor.coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
        var isStationaryBackground = false
        var shortP50 = baseFloor
        if (shortCount >= STATIONARY_MIN_CHUNKS) {
            System.arraycopy(shortRing, 0, shortSortScratch, 0, shortCount)
            Arrays.sort(shortSortScratch, 0, shortCount)
            val shortP15 = sortedPercentile(shortSortScratch, shortCount, 0.15f)
            shortP50 = sortedPercentile(shortSortScratch, shortCount, 0.50f)
            val shortP85 = sortedPercentile(shortSortScratch, shortCount, 0.85f)
            val stationary = shortP85 <= shortP15 * STATIONARY_SPREAD_MULTIPLIER + STATIONARY_SPREAD_BIAS
            val belowVoice = shortP50 < maxOf(speechPeakRms, utterancePeakRms * 0.75f) * STATIONARY_BELOW_VOICE_RATIO
            isStationaryBackground = stationary && belowVoice
        }

        ambientFloorRms = if (isStationaryBackground) {
            maxOf(baseFloor, shortP50).coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
        } else {
            // While speech is active (including immediate t=0 speech before any silence is seen),
            // never let unpaused speech energy push floorHold above the speaker's own voice level.
            baseFloor
                .coerceAtMost(speechPeakRms * CONTINUOUS_SPEECH_FLOOR_CAP_RATIO)
                .coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
        }

        val floorHold = ambientFloorRms * SPEECH_HOLD_MULTIPLIER
        val snrHold = ambientFloorRms +
            (speechPeakRms - ambientFloorRms).coerceAtLeast(0f) * SPEECH_SNR_HOLD_FRACTION
        val holdThreshold = maxOf(MIN_SPEECH_HOLD_RMS, floorHold, snrHold)

        if (rms >= holdThreshold) {
            consecutiveHoldChunks++
            if (consecutiveHoldChunks >= SPEECH_HOLD_CHUNKS) {
                lastSpeechMs.set(nowMs)
                lastSpeechByteOffset = chunkEndByte
            }
        } else {
            consecutiveHoldChunks = 0
        }
    }

    /**
     * Checks whether capture should stop at [nowMs]. Thread-safe to call from the watchdog coroutine.
     * Returns a short diagnostic stop reason if capture should finish, or `null` to keep listening.
     */
    fun checkStopReason(nowMs: Long): String? {
        if ((nowMs - startMs) >= maxDurationMs) {
            return "max_duration"
        }
        if (heardSpeechFlag.get() && pauseMode != VoicePauseMode.MANUAL) {
            val lastSp = lastSpeechMs.get()
            val firstSp = firstSpeechMs.get()
            val spokenSoFarMs = (lastSp - firstSp).coerceAtLeast(0L)
            val trailingSilenceMs = computeTrailingSilenceMs(pauseMode, isReply, spokenSoFarMs)
            if ((nowMs - lastSp) >= trailingSilenceMs) {
                return "vad_silence_${trailingSilenceMs}ms"
            }
        }
        val pcmStart = firstPcmMs.get()
        val waitAnchor = if (pcmStart > 0L) pcmStart else startMs
        val effectiveInitialWait = if (pauseMode == VoicePauseMode.MANUAL) {
            maxDurationMs
        } else {
            initialWaitMs
        }
        if (!heardSpeechFlag.get() && (nowMs - waitAnchor) >= effectiveInitialWait) {
            return "initial_timeout"
        }
        return null
    }

    /**
     * Cascaded 2nd-order IIR high-pass (~240 Hz, -12 dB/oct) + 1-pole low-pass (~3000 Hz) @ 16 kHz
     * for VAD energy only. Preserves human vocal formants (500–2500 Hz) while crushing DC bias,
     * heavy Subaru engine/exhaust drone (60–120 Hz, -15 to -21 dB), and >4 kHz HVAC/mic hiss.
     */
    private fun computeBandPassRmsPcm16(pcmLe: ByteArray): Float {
        var hp1 = hp1State
        var pHp1 = prevHp1
        var hp2 = hp2State
        var lp = lpState
        var prev = prevSample
        var initialized = filterInitialized
        var sumSq = 0.0
        var count = 0
        var i = 0
        val limit = pcmLe.size - 1
        while (i < limit) {
            val lo = pcmLe[i].toInt() and 0xFF
            val hi = pcmLe[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toFloat()
            if (!initialized) {
                prev = sample
                initialized = true
            }
            hp1 = HP_ALPHA * (hp1 + sample - prev)
            prev = sample
            hp2 = HP_ALPHA * (hp2 + hp1 - pHp1)
            pHp1 = hp1
            lp += LP_ALPHA * (hp2 - lp)
            sumSq += (lp * lp).toDouble()
            count++
            i += 2
        }
        hp1State = hp1
        prevHp1 = pHp1
        hp2State = hp2
        lpState = lp
        prevSample = prev
        filterInitialized = initialized
        return if (count > 0) sqrt(sumSq / count).toFloat() else 0f
    }

    private fun computePercentile(
        ring: FloatArray,
        scratch: FloatArray,
        count: Int,
        fraction: Float,
    ): Float {
        if (count <= 0) return INITIAL_NOISE_FLOOR_RMS
        System.arraycopy(ring, 0, scratch, 0, count)
        Arrays.sort(scratch, 0, count)
        return sortedPercentile(scratch, count, fraction)
    }

    private fun sortedPercentile(sorted: FloatArray, count: Int, fraction: Float): Float {
        if (count <= 0) return INITIAL_NOISE_FLOOR_RMS
        val idx = ((count - 1) * fraction).toInt().coerceIn(0, count - 1)
        return sorted[idx]
    }

    companion object {
        // Cascaded 2nd-order HPF (fc ≈ 240 Hz, -12 dB/oct) + 1-pole LPF (fc ≈ 3000 Hz) at 16 kHz
        private const val HP_ALPHA = 0.914f
        private const val LP_ALPHA = 0.54f

        private const val LONG_WINDOW_CHUNKS = 200 // 4.0 s @ 20 ms chunks
        private const val LONG_FLOOR_PERCENTILE = 0.15f
        private const val SHORT_WINDOW_CHUNKS = 50 // 1.0 s @ 20 ms chunks
        private const val STATIONARY_MIN_CHUNKS = 35 // 0.7 s before stationarity fast-track activates
        private const val STATIONARY_SPREAD_MULTIPLIER = 2.0f
        private const val STATIONARY_SPREAD_BIAS = 80f
        private const val STATIONARY_BELOW_VOICE_RATIO = 0.72f
        private const val CONTINUOUS_SPEECH_FLOOR_CAP_RATIO = 0.38f

        private const val CALIBRATION_CHUNKS = 8 // 160 ms initial calibration seed window
        private const val INITIAL_NOISE_FLOOR_RMS = 180f
        private const val INITIAL_CALIBRATION_FLOOR_CAP_RMS = 450f
        private const val MIN_NOISE_FLOOR_RMS = 80f
        private const val MAX_NOISE_FLOOR_RMS = 4_500f

        private const val MIN_SPEECH_ONSET_RMS = 420f
        private const val MAX_SPEECH_ONSET_RMS = 7_000f
        private const val MIN_SPEECH_HOLD_RMS = 300f
        private const val SPEECH_ONSET_MULTIPLIER = 2.55f
        private const val SPEECH_HOLD_MULTIPLIER = 1.95f
        private const val SPEECH_SNR_HOLD_FRACTION = 0.22f
        private const val SPEECH_PEAK_DECAY_PER_CHUNK = 0.992f
        private const val UTTERANCE_PEAK_DECAY_PER_CHUNK = 0.997f

        private const val SPEECH_ONSET_CHUNKS = 3 // 60 ms sustained speech ignores mic-open pops
        private const val SPEECH_HOLD_CHUNKS = 3 // 60 ms speech required to reset silence timer

        private const val LONG_SPEECH_THRESHOLD_MS = 3_000L

        fun computeTrailingSilenceMs(
            mode: VoicePauseMode,
            isReply: Boolean,
            spokenSoFarMs: Long,
        ): Long {
            val isLongUtterance = spokenSoFarMs >= LONG_SPEECH_THRESHOLD_MS
            return when (mode) {
                VoicePauseMode.FAST -> when {
                    isReply && isLongUtterance -> 1_750L
                    isReply -> 1_350L
                    isLongUtterance -> 1_550L
                    else -> 1_200L
                }
                VoicePauseMode.NATURAL -> when {
                    isReply && isLongUtterance -> 2_800L
                    isReply -> 2_300L
                    isLongUtterance -> 2_500L
                    else -> 2_000L
                }
                VoicePauseMode.MANUAL -> Long.MAX_VALUE
            }
        }
    }
}
