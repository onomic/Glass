package app.glass.sender.audio

import android.app.ActivityOptions
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import app.glass.protocol.AssistantPhase
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.MediaAction
import app.glass.protocol.PipAction
import app.glass.protocol.PipCorner
import app.glass.protocol.TargetPane
import app.glass.protocol.VoicePauseMode
import app.glass.protocol.VoiceSessionMode
import app.glass.protocol.VoiceTranscriptError
import app.glass.sender.media.MediaAndDockBridge
import app.glass.sender.shizuku.ShizukuController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Native Glass Car Voice Engine (Option A) on the phone Companion:
 *
 * - **Zero phone Gemini popup**: everything stays seamlessly inside Glass on the Car Display.
 * - **Car Mic over Wi-Fi (`TCP 52704`) -> Gemini 2.5 Flash Native Audio**:
 *   records 16 kHz mono PCM with smart VAD (auto-stops 1.25 s after speech finishes, or instant
 *   on tap) and sends raw WAV directly to Gemini 2.5 Flash for sub-second, noise-immune:
 *   1. Car OS voice commands (`NAVIGATE`, `PLAY_MEDIA`, `MEDIA_CONTROL`, `CALL`, `LAYOUT`, `OPEN_APP`)
 *      and concise driving Q&A spoken loudly over **`USAGE_MEDIA`** (`CarVoiceSpeaker`).
 *   2. Notification Voice Reply (`4A`) transcription with crisp capitalization & punctuation.
 * - **Zero-API-key fallback**: uses fixed `PhoneSpeechTranscriber` + local offline Car OS intent parser.
 */
class VoiceAssistantCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    private val shizukuController: ShizukuController,
    private val mediaDockBridge: MediaAndDockBridge,
    private val carMicServer: CarMicServer,
    private val apiKeyProvider: () -> String,
    private val voiceNameProvider: () -> String,
    private val useGeminiTtsProvider: () -> Boolean,
    private val primaryDisplayIdProvider: () -> Int,
    private val onLaunchApp: (TargetPane, String) -> Unit,
    private val onApplyLayoutMode: (CarLayoutMode) -> Unit,
    private val onSwapPanes: () -> Unit,
    private val onPipCommand: (ControlPacket.PipCommand) -> Unit,
    private val sendControlPacket: suspend (ControlPacket) -> Unit,
) {
    private val appContext = context.applicationContext
    private val voiceSpeaker = CarVoiceSpeaker(appContext)

    private val fallbackTranscriber = PhoneSpeechTranscriber(
        context = appContext,
        scope = scope,
        onTranscript = { key, text, isFinal, error ->
            if (key == ASSISTANT_FALLBACK_KEY) {
                if (isFinal) {
                    assistantFallbackDeferred?.complete(text)
                }
            } else {
                scope.launch(Dispatchers.IO) {
                    sendControlPacket(
                        ControlPacket.VoiceTranscript(
                            targetKey = key,
                            text = text,
                            isFinal = isFinal,
                            error = error,
                        )
                    )
                }
            }
        },
    )

    private var assistantJob: Job? = null
    private var voiceReplyJob: Job? = null
    private var speakRequestJob: Job? = null

    @Volatile
    private var activeSpeakRequestId: String? = null

    @Volatile
    private var activeCaptureStopSignal: CompletableDeferred<Unit>? = null

    @Volatile
    private var assistantFallbackDeferred: CompletableDeferred<String>? = null

    @Volatile
    private var currentAssistantPhase: AssistantPhase = AssistantPhase.IDLE

    @Volatile
    private var pausedMediaByVoice: Boolean = false

    @Volatile
    private var mediaFingerprintBeforeVoice: String = ""

    @Volatile
    private var activeVoiceReplyKey: String? = null

    @Volatile
    private var voicePauseMode: VoicePauseMode = VoicePauseMode.NATURAL

    fun setVoicePauseMode(mode: VoicePauseMode) {
        voicePauseMode = mode
        Log.i(TAG, "Updated VoicePauseMode -> ${mode.name}")
    }

    fun triggerAssistant() {
        // If already listening, a second tap finishes speaking early and processes immediately!
        if (currentAssistantPhase == AssistantPhase.LISTENING && activeCaptureStopSignal != null) {
            activeCaptureStopSignal?.complete(Unit)
            return
        }
        // If already thinking or speaking, tapping again cancels cleanly
        if (currentAssistantPhase == AssistantPhase.THINKING || currentAssistantPhase == AssistantPhase.SPEAKING) {
            cancelAssistant()
            return
        }

        assistantJob?.cancel()
        assistantJob = scope.launch(Dispatchers.IO) {
            stopNotificationReplyInternal(resumeMedia = false)
            voiceSpeaker.stop()
            pauseMediaForVoiceIfPlaying()

            val apiKey = apiKeyProvider().trim()
            val listeningHint = when {
                voicePauseMode == VoicePauseMode.MANUAL -> "Listening · Tap Mic when done"
                apiKey.isNotEmpty() -> "Car Mic · Listening…"
                else -> "Listening (Local)…"
            }
            publishAssistantState(
                phase = AssistantPhase.LISTENING,
                subtitle = listeningHint,
                carMicInjected = true,
            )

            try {
                if (apiKey.isNotEmpty()) {
                    runGeminiAssistantSession(apiKey)
                } else {
                    runLocalFallbackAssistantSession()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Glass Voice session error: ${e.message}", e)
            } finally {
                carMicServer.setPcmSink(null, null)
                activeCaptureStopSignal = null
                if (currentAssistantPhase != AssistantPhase.IDLE) {
                    publishAssistantState(AssistantPhase.IDLE, "", false)
                }
                resumeMediaIfPausedByVoice()
            }
        }
    }

    fun cancelAssistant() {
        scope.launch(Dispatchers.IO) {
            stopAssistantInternal(sendIdle = true, resumeMedia = true)
        }
    }

    fun handleVoiceSessionControl(packet: ControlPacket.VoiceSessionControl) {
        scope.launch(Dispatchers.IO) {
            when (packet.mode) {
                VoiceSessionMode.ASSISTANT -> {
                    if (packet.active) {
                        triggerAssistant()
                    } else if (currentAssistantPhase == AssistantPhase.LISTENING) {
                        activeCaptureStopSignal?.complete(Unit)
                    } else {
                        stopAssistantInternal(sendIdle = true, resumeMedia = true)
                    }
                }

                VoiceSessionMode.NOTIFICATION_REPLY -> {
                    if (packet.active) {
                        stopAssistantInternal(sendIdle = true, resumeMedia = false)
                        stopNotificationReplyInternal(resumeMedia = false)
                        pauseMediaForVoiceIfPlaying()

                        activeVoiceReplyKey = packet.targetKey
                        val apiKey = apiKeyProvider().trim()
                        if (apiKey.isNotEmpty()) {
                            startGeminiNotificationReply(packet.targetKey, apiKey)
                        } else {
                            startFallbackNotificationReply(packet.targetKey)
                        }
                    } else if (packet.targetKey.isNotBlank() && packet.targetKey == activeVoiceReplyKey) {
                        // User tapped "Done Speaking" -> finalize capture/transcription immediately
                        activeCaptureStopSignal?.complete(Unit)
                        fallbackTranscriber.finishInput()
                    } else {
                        // Sent or Cancelled -> tear down and resume paused music cleanly
                        stopNotificationReplyInternal(resumeMedia = true)
                    }
                }
            }
        }
    }

    fun handleSpeakText(packet: ControlPacket.SpeakText) {
        val cleanText = packet.text.trim()
        if (cleanText.isEmpty()) {
            val prevId = activeSpeakRequestId
            activeSpeakRequestId = null
            speakRequestJob?.cancel()
            speakRequestJob = null
            voiceSpeaker.stop()
            scope.launch(Dispatchers.IO) {
                sendControlPacket(ControlPacket.SpeakState(requestId = prevId.orEmpty(), speaking = false))
            }
            return
        }

        val reqId = packet.requestId
        activeSpeakRequestId = reqId
        speakRequestJob?.cancel()
        speakRequestJob = scope.launch(Dispatchers.IO) {
            try {
                voiceSpeaker.stop()
                sendControlPacket(ControlPacket.SpeakState(requestId = reqId, speaking = true))
                voiceSpeaker.speakAndWait(
                    text = cleanText,
                    apiKey = apiKeyProvider().trim(),
                    voiceName = voiceNameProvider(),
                    useGeminiTts = useGeminiTtsProvider(),
                    duckMedia = packet.duckMedia,
                )
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "SpeakText($reqId) failed: ${e.message}")
            } finally {
                if (activeSpeakRequestId == reqId) {
                    activeSpeakRequestId = null
                    withContext(NonCancellable) {
                        sendControlPacket(ControlPacket.SpeakState(requestId = reqId, speaking = false))
                    }
                }
            }
        }
    }

    fun previewVoice(
        apiKey: String,
        voiceName: String,
        useGeminiTts: Boolean,
        onComplete: () -> Unit = {},
    ) {
        speakRequestJob?.cancel()
        speakRequestJob = scope.launch(Dispatchers.IO) {
            try {
                voiceSpeaker.stop()
                val label = GlassGeminiVoice.fromName(voiceName).label
                voiceSpeaker.speakAndWait(
                    text = "Hi, I'm $label. Glass is ready whenever you are.",
                    apiKey = apiKey.trim(),
                    voiceName = voiceName,
                    useGeminiTts = useGeminiTts,
                    duckMedia = true,
                )
            } finally {
                onComplete()
            }
        }
    }

    fun onClientDisconnected() {
        scope.launch(Dispatchers.IO) {
            speakRequestJob?.cancel()
            speakRequestJob = null
            activeSpeakRequestId = null
            stopNotificationReplyInternal(resumeMedia = true)
            stopAssistantInternal(sendIdle = false, resumeMedia = true)
        }
    }

    fun shutdown() {
        speakRequestJob?.cancel()
        assistantJob?.cancel()
        voiceReplyJob?.cancel()
        fallbackTranscriber.cancel()
        voiceSpeaker.shutdown()
        carMicServer.setPcmSink(null, null)
    }

    private suspend fun runGeminiAssistantSession(apiKey: String) {
        val pcm = captureUtteranceFromCarMic(
            initialWaitMs = INITIAL_SPEECH_WAIT_MS,
            isReply = false,
            maxDurationMs = MAX_ASSISTANT_CAPTURE_MS,
        )
        if (pcm.size < MIN_VALID_PCM_BYTES) {
            Log.i(TAG, "Glass Voice: no speech detected (${pcm.size}B)")
            return
        }

        publishAssistantState(
            phase = AssistantPhase.THINKING,
            subtitle = "Thinking…",
            carMicInjected = false,
        )

        val installedApps = loadInstalledAppIndex()
        val result = GeminiVoiceClient.processCarVoiceCommand(
            apiKey = apiKey,
            pcm16Le = pcm,
            installedAppNames = installedApps.map { it.first },
        ).getOrElse { err ->
            Log.w(TAG, "Gemini Voice error: ${err.message}")
            speakAndShow("Sorry, I couldn't reach Gemini right now.")
            return
        }

        if (result.transcript.isBlank() && result.spokenReply.isBlank()) {
            Log.i(TAG, "Gemini Voice heard silence / unintelligible audio")
            return
        }

        Log.i(TAG, "Glass Voice heard='${result.transcript}' -> ${result.action}(${result.target})")
        executeCarVoiceAction(result, installedApps)

        val reply = result.spokenReply.ifBlank {
            when (result.action) {
                GlassVoiceAction.NAVIGATE -> "Navigating to ${result.target}"
                GlassVoiceAction.PLAY_MEDIA -> "Playing ${result.target}"
                GlassVoiceAction.OPEN_APP -> "Opening ${result.target}"
                else -> ""
            }
        }
        if (reply.isNotBlank()) {
            speakAndShow(reply)
        }
    }

    private suspend fun runLocalFallbackAssistantSession() {
        val deferred = CompletableDeferred<String>()
        assistantFallbackDeferred = deferred

        carMicServer.setPcmSink(
            sink = { pcm -> fallbackTranscriber.feedPcm(pcm) },
            onEnded = { fallbackTranscriber.finishInput() },
        )
        fallbackTranscriber.start(
            targetKey = ASSISTANT_FALLBACK_KEY,
            sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
            channels = GlassConstants.DEFAULT_MIC_CHANNELS,
            pauseMode = voicePauseMode,
        )

        val transcript = withTimeoutOrNull(MAX_ASSISTANT_CAPTURE_MS + 4_000L) { deferred.await() }.orEmpty().trim()
        assistantFallbackDeferred = null
        carMicServer.setPcmSink(null, null)

        if (transcript.isEmpty()) {
            speakAndShow("Add a Gemini API key in Glass Companion for hands-free voice.")
            return
        }

        publishAssistantState(AssistantPhase.THINKING, "“${transcript.take(40)}”", false)
        val cmd = GeminiVoiceClient.parseLocalCommand(transcript)
        executeCarVoiceAction(cmd, loadInstalledAppIndex())
        if (cmd.spokenReply.isNotBlank()) {
            speakAndShow(cmd.spokenReply)
        }
    }

    private fun startGeminiNotificationReply(targetKey: String, apiKey: String) {
        voiceReplyJob?.cancel()
        voiceReplyJob = scope.launch(Dispatchers.IO) {
            try {
                val pcm = captureUtteranceFromCarMic(
                    initialWaitMs = INITIAL_SPEECH_WAIT_MS,
                    isReply = true,
                    maxDurationMs = MAX_REPLY_CAPTURE_MS,
                )
                if (activeVoiceReplyKey != targetKey) return@launch

                if (pcm.size < MIN_VALID_PCM_BYTES) {
                    sendControlPacket(
                        ControlPacket.VoiceTranscript(
                            targetKey = targetKey,
                            text = "",
                            isFinal = true,
                            error = VoiceTranscriptError.NO_MATCH,
                        )
                    )
                    return@launch
                }

                // Notify card that audio finished & Gemini is transcribing
                sendControlPacket(
                    ControlPacket.VoiceTranscript(
                        targetKey = targetKey,
                        text = "Transcribing…",
                        isFinal = false,
                        error = VoiceTranscriptError.NONE,
                    )
                )

                val transcriptResult = GeminiVoiceClient.transcribeNotificationReply(apiKey, pcm)
                if (activeVoiceReplyKey != targetKey) return@launch

                val text = transcriptResult.getOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    sendControlPacket(
                        ControlPacket.VoiceTranscript(
                            targetKey = targetKey,
                            text = text,
                            isFinal = true,
                            error = VoiceTranscriptError.NONE,
                        )
                    )
                } else {
                    val err = if (transcriptResult.isFailure) {
                        VoiceTranscriptError.UNAVAILABLE
                    } else {
                        VoiceTranscriptError.NO_MATCH
                    }
                    sendControlPacket(
                        ControlPacket.VoiceTranscript(
                            targetKey = targetKey,
                            text = "",
                            isFinal = true,
                            error = err,
                        )
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Gemini notification voice reply failed: ${e.message}")
                if (activeVoiceReplyKey == targetKey) {
                    sendControlPacket(
                        ControlPacket.VoiceTranscript(
                            targetKey = targetKey,
                            text = "",
                            isFinal = true,
                            error = VoiceTranscriptError.UNAVAILABLE,
                        )
                    )
                }
            } finally {
                carMicServer.setPcmSink(null, null)
                activeCaptureStopSignal = null
            }
        }
    }

    private fun startFallbackNotificationReply(targetKey: String) {
        carMicServer.setPcmSink(
            sink = { pcm -> fallbackTranscriber.feedPcm(pcm) },
            onEnded = { fallbackTranscriber.finishInput() },
        )
        fallbackTranscriber.start(
            targetKey = targetKey,
            sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
            channels = GlassConstants.DEFAULT_MIC_CHANNELS,
            pauseMode = voicePauseMode,
        )
    }

    /**
     * Captures a single spoken utterance from the Car Mic TCP uplink (`16 kHz mono 16-bit PCM`)
     * using adaptive noise-floor RMS VAD with configurable pause tolerance:
     * - Continuously tracks ambient cabin RMS noise floor so road noise never falsely extends recording.
     * - Respects [VoicePauseMode]: Fast (~1.2s), Natural (~2.0s–2.8s adaptive for longer sentences),
     *   or Manual (no auto-cutoff on pauses — listens up to 35s–45s until user taps Mic / Done).
     * - Trims dead leading & trailing silence (keeping 200 ms / 300 ms padding) before upload.
     */
    private suspend fun captureUtteranceFromCarMic(
        initialWaitMs: Long,
        isReply: Boolean,
        maxDurationMs: Long,
    ): ByteArray {
        val pcmBuffer = ByteArrayOutputStream(96 * 1024)
        val stopSignal = CompletableDeferred<Unit>()
        activeCaptureStopSignal = stopSignal

        val pauseMode = voicePauseMode
        val heardSpeech = AtomicBoolean(false)
        val receivedAnyPcm = AtomicBoolean(false)
        var firstSpeechMs = 0L
        var lastSpeechMs = SystemClock.elapsedRealtime()
        var firstPcmMs = 0L
        val startMs = lastSpeechMs
        val bufLock = Any()

        var noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
        var consecutiveVoiceChunks = 0
        var firstSpeechByteOffset = -1
        var lastSpeechByteOffset = 0

        carMicServer.setPcmSink(
            sink = { chunk ->
                if (chunk.isEmpty() || stopSignal.isCompleted) return@setPcmSink
                val now = SystemClock.elapsedRealtime()
                if (receivedAnyPcm.compareAndSet(false, true)) {
                    firstPcmMs = now
                }
                val rms = computeRmsPcm16(chunk)
                val onsetThreshold = maxOf(MIN_SPEECH_ONSET_RMS, noiseFloorRms * 2.4f).coerceAtMost(MAX_SPEECH_ONSET_RMS)
                val holdThreshold = maxOf(MIN_SPEECH_HOLD_RMS, noiseFloorRms * 1.45f).coerceAtMost(MAX_SPEECH_HOLD_RMS)

                val chunkStartByte: Int
                val chunkEndByte: Int
                synchronized(bufLock) {
                    chunkStartByte = pcmBuffer.size()
                    if (chunkStartByte < MAX_CAPTURE_BYTES) {
                        pcmBuffer.write(chunk)
                    }
                    chunkEndByte = pcmBuffer.size()
                }

                if (!heardSpeech.get()) {
                    if (rms >= onsetThreshold) {
                        consecutiveVoiceChunks++
                        if (consecutiveVoiceChunks >= SPEECH_ONSET_CHUNKS) {
                            heardSpeech.set(true)
                            firstSpeechMs = now
                            firstSpeechByteOffset = (chunkStartByte - chunk.size * (SPEECH_ONSET_CHUNKS - 1)).coerceAtLeast(0)
                            lastSpeechByteOffset = chunkEndByte
                            lastSpeechMs = now
                        }
                    } else {
                        consecutiveVoiceChunks = 0
                        // Adapt ambient noise floor smoothly (fast downward, slow upward, clamped safely)
                        val alpha = if (rms < noiseFloorRms) 0.20f else 0.04f
                        noiseFloorRms = (noiseFloorRms * (1f - alpha) + rms * alpha)
                            .coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
                    }
                } else {
                    if (rms >= holdThreshold) {
                        lastSpeechMs = now
                        lastSpeechByteOffset = chunkEndByte
                    } else if (rms < noiseFloorRms * 1.20f) {
                        val alpha = if (rms < noiseFloorRms) 0.12f else 0.015f
                        noiseFloorRms = (noiseFloorRms * (1f - alpha) + rms * alpha)
                            .coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
                    }
                }
            },
            onEnded = {
                // Only treat TCP EOF as utterance end if we already received live audio!
                if (receivedAnyPcm.get()) {
                    stopSignal.complete(Unit)
                }
            },
        )

        val watchdog = scope.launch(Dispatchers.IO) {
            while (isActive && !stopSignal.isCompleted) {
                delay(60L)
                val now = SystemClock.elapsedRealtime()
                val elapsedTotal = now - startMs
                if (elapsedTotal >= maxDurationMs) {
                    stopSignal.complete(Unit)
                    break
                }
                if (heardSpeech.get() && pauseMode != VoicePauseMode.MANUAL) {
                    val spokenSoFarMs = (lastSpeechMs - firstSpeechMs).coerceAtLeast(0L)
                    val trailingSilenceMs = computeTrailingSilenceMs(pauseMode, isReply, spokenSoFarMs)
                    if ((now - lastSpeechMs) >= trailingSilenceMs) {
                        stopSignal.complete(Unit)
                        break
                    }
                }
                val waitAnchor = if (firstPcmMs > 0L) firstPcmMs else startMs
                val effectiveInitialWait = if (pauseMode == VoicePauseMode.MANUAL) {
                    maxDurationMs
                } else {
                    initialWaitMs
                }
                if (!heardSpeech.get() && (now - waitAnchor) >= effectiveInitialWait) {
                    stopSignal.complete(Unit)
                    break
                }
            }
        }

        try {
            stopSignal.await()
        } finally {
            watchdog.cancel()
            carMicServer.setPcmSink(null, null)
            if (activeCaptureStopSignal === stopSignal) {
                activeCaptureStopSignal = null
            }
        }

        val full = synchronized(bufLock) { pcmBuffer.toByteArray() }
        if (firstSpeechByteOffset >= 0 && lastSpeechByteOffset > firstSpeechByteOffset) {
            val start = (firstSpeechByteOffset - TRIM_PRE_PAD_BYTES).coerceAtLeast(0) and 1.inv()
            val end = (lastSpeechByteOffset + TRIM_POST_PAD_BYTES).coerceAtMost(full.size) and 1.inv()
            if (end - start >= MIN_VALID_PCM_BYTES) {
                return full.copyOfRange(start, end)
            }
        }
        return full
    }

    private suspend fun speakAndShow(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        publishAssistantState(
            phase = AssistantPhase.SPEAKING,
            subtitle = clean.take(120),
            carMicInjected = false,
        )
        // Streaming Gemini TTS already has ~300ms TTFA, giving Receiver ample time to unmute speakers
        voiceSpeaker.speakAndWait(
            text = clean,
            apiKey = apiKeyProvider().trim(),
            voiceName = voiceNameProvider(),
            useGeminiTts = useGeminiTtsProvider(),
            duckMedia = false,
        )
        delay(80L)
    }

    private fun executeCarVoiceAction(
        result: GlassVoiceCommandResult,
        installedApps: List<Pair<String, String>>,
    ) {
        val target = result.target.trim()
        when (result.action) {
            GlassVoiceAction.NAVIGATE -> {
                if (target.isEmpty()) return
                val uri = Uri.parse("google.navigation:q=${Uri.encode(target)}")
                val navIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage("com.google.android.apps.maps")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                launchIntentOnCarDisplay(navIntent)
            }

            GlassVoiceAction.PLAY_MEDIA -> {
                if (target.isEmpty()) return
                pausedMediaByVoice = false // Playing new media — don't resume old paused track
                val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                    putExtra(SearchManager.QUERY, target)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val spotifyPkg = installedApps.firstOrNull { it.second == "com.spotify.music" }?.second
                if (spotifyPkg != null) {
                    searchIntent.setPackage(spotifyPkg)
                }
                launchIntentOnCarDisplay(searchIntent)
            }

            GlassVoiceAction.MEDIA_CONTROL -> {
                val action = when (target.lowercase(Locale.US)) {
                    "play", "resume" -> MediaAction.PLAY
                    "pause", "stop" -> MediaAction.PAUSE
                    "next", "skip" -> MediaAction.NEXT
                    "previous", "prev", "back" -> MediaAction.PREVIOUS
                    else -> null
                } ?: return
                pausedMediaByVoice = false // Respect explicit user media command!
                mediaDockBridge.dispatchMediaAction(action) { keyCode ->
                    runCatching { shizukuController.currentService()?.injectGlobalKeyEvent(keyCode) == true }
                        .getOrDefault(false)
                }
            }

            GlassVoiceAction.CALL -> {
                if (target.isEmpty()) return
                val digits = target.filter { it.isDigit() || it == '+' }
                val dialIntent = if (digits.length >= 3) {
                    Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits"))
                } else {
                    Intent(Intent.ACTION_DIAL)
                }.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                launchIntentOnCarDisplay(dialIntent)
            }

            GlassVoiceAction.LAYOUT -> {
                when (target.lowercase(Locale.US)) {
                    "full", "fullscreen" -> onApplyLayoutMode(CarLayoutMode.FULL)
                    "split", "side_by_side" -> onApplyLayoutMode(CarLayoutMode.SPLIT_60_40)
                    "stacked", "top_bottom" -> onApplyLayoutMode(CarLayoutMode.STACK_50_50)
                    "swap" -> onSwapPanes()
                    "float_pip", "pip" -> onPipCommand(ControlPacket.PipCommand(PipAction.FLOAT_ACTIVE_PANE, PipCorner.BOTTOM_LEFT))
                    "close_pip" -> onPipCommand(ControlPacket.PipCommand(PipAction.CLOSE, PipCorner.BOTTOM_LEFT))
                }
            }

            GlassVoiceAction.OPEN_APP -> {
                if (target.isEmpty()) return
                val matchedPkg = matchInstalledPackage(target, installedApps)
                if (matchedPkg != null) {
                    onLaunchApp(TargetPane.ACTIVE, matchedPkg)
                }
            }

            GlassVoiceAction.SPEAK_ONLY -> Unit
        }
    }

    private fun launchIntentOnCarDisplay(intent: Intent) {
        val displayId = primaryDisplayIdProvider()
        runCatching {
            val options = ActivityOptions.makeBasic().apply {
                if (displayId > 0) {
                    launchDisplayId = displayId
                }
            }
            appContext.startActivity(intent, options.toBundle())
        }.onFailure { err ->
            Log.w(TAG, "Car display intent launch failed (${intent.action}): ${err.message}")
            // Fallback without package constraint if specific app wasn't installed
            if (intent.getPackage() != null) {
                intent.setPackage(null)
                runCatching { appContext.startActivity(intent) }
            }
        }
    }

    private fun loadInstalledAppIndex(): List<Pair<String, String>> {
        val pm = appContext.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = runCatching { pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL) }
            .getOrDefault(emptyList())
        return list.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == appContext.packageName) return@mapNotNull null
            val label = info.loadLabel(pm).toString().trim()
            if (label.isEmpty()) null else label to pkg
        }.distinctBy { it.second }
    }

    private fun matchInstalledPackage(query: String, apps: List<Pair<String, String>>): String? {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return null
        return apps.firstOrNull { it.first.lowercase(Locale.US) == q }?.second
            ?: apps.firstOrNull { it.first.lowercase(Locale.US).startsWith(q) }?.second
            ?: apps.firstOrNull { it.first.lowercase(Locale.US).contains(q) }?.second
            ?: apps.firstOrNull { q.contains(it.first.lowercase(Locale.US)) }?.second
    }

    private suspend fun stopAssistantInternal(
        sendIdle: Boolean,
        resumeMedia: Boolean,
    ) {
        val wasActive = currentAssistantPhase != AssistantPhase.IDLE
        activeCaptureStopSignal?.complete(Unit)
        activeCaptureStopSignal = null
        assistantFallbackDeferred?.complete("")
        assistantFallbackDeferred = null
        assistantJob?.cancel()
        assistantJob = null
        carMicServer.setPcmSink(null, null)
        voiceSpeaker.stop()

        if (sendIdle && wasActive) {
            publishAssistantState(AssistantPhase.IDLE, "", false)
        } else {
            currentAssistantPhase = AssistantPhase.IDLE
        }
        if (resumeMedia) {
            resumeMediaIfPausedByVoice()
        }
    }

    private suspend fun stopNotificationReplyInternal(resumeMedia: Boolean) {
        activeVoiceReplyKey = null
        activeCaptureStopSignal?.complete(Unit)
        activeCaptureStopSignal = null
        voiceReplyJob?.cancel()
        voiceReplyJob = null
        carMicServer.setPcmSink(null, null)
        fallbackTranscriber.cancel()
        if (resumeMedia) {
            resumeMediaIfPausedByVoice()
        }
    }

    private fun pauseMediaForVoiceIfPlaying() {
        val media = mediaDockBridge.mediaState.value
        if (media.isPlaying) {
            pausedMediaByVoice = true
            mediaFingerprintBeforeVoice = "${media.packageName}|${media.title}"
            mediaDockBridge.dispatchMediaAction(MediaAction.PAUSE) { keyCode ->
                runCatching {
                    shizukuController.currentService()?.injectGlobalKeyEvent(keyCode) == true
                }.getOrDefault(false)
            }
            Log.i(TAG, "Paused media (${media.appLabel}) for Glass Voice session")
        } else {
            pausedMediaByVoice = false
            mediaFingerprintBeforeVoice = ""
        }
    }

    private suspend fun resumeMediaIfPausedByVoice() {
        if (!pausedMediaByVoice) return
        pausedMediaByVoice = false
        val savedFingerprint = mediaFingerprintBeforeVoice
        mediaFingerprintBeforeVoice = ""

        delay(RESUME_MEDIA_DELAY_MS)
        val current = mediaDockBridge.mediaState.value
        val currentFingerprint = "${current.packageName}|${current.title}"
        if (!current.isPlaying && (savedFingerprint.isBlank() || currentFingerprint == savedFingerprint)) {
            mediaDockBridge.dispatchMediaAction(MediaAction.PLAY) { keyCode ->
                runCatching {
                    shizukuController.currentService()?.injectGlobalKeyEvent(keyCode) == true
                }.getOrDefault(false)
            }
            Log.i(TAG, "Auto-resumed media after Glass Voice session")
        }
    }

    private suspend fun publishAssistantState(
        phase: AssistantPhase,
        subtitle: String,
        carMicInjected: Boolean,
    ) {
        currentAssistantPhase = phase
        sendControlPacket(
            ControlPacket.AssistantState(
                phase = phase,
                subtitle = subtitle,
                carMicInjected = carMicInjected,
            )
        )
    }

    private fun computeTrailingSilenceMs(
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

    private fun computeRmsPcm16(pcmLe: ByteArray): Float {
        var sumSq = 0.0
        var count = 0
        var i = 0
        val limit = pcmLe.size - 1
        while (i < limit) {
            val lo = pcmLe[i].toInt() and 0xFF
            val hi = pcmLe[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toDouble()
            sumSq += sample * sample
            count++
            i += 2
        }
        return if (count > 0) sqrt(sumSq / count).toFloat() else 0f
    }

    companion object {
        private const val TAG = "GlassVoiceCoord"
        private const val ASSISTANT_FALLBACK_KEY = "__glass_assistant_fallback__"
        private const val INITIAL_NOISE_FLOOR_RMS = 180f
        private const val MIN_NOISE_FLOOR_RMS = 80f
        private const val MAX_NOISE_FLOOR_RMS = 1_600f
        private const val MIN_SPEECH_ONSET_RMS = 420f
        private const val MAX_SPEECH_ONSET_RMS = 3_200f
        private const val MIN_SPEECH_HOLD_RMS = 220f
        private const val MAX_SPEECH_HOLD_RMS = 1_900f
        private const val SPEECH_ONSET_CHUNKS = 2 // 40 ms sustained energy avoids click false triggers
        private const val TRIM_PRE_PAD_BYTES = 6_400 // 200 ms @ 16 kHz 16-bit mono
        private const val TRIM_POST_PAD_BYTES = 9_600 // 300 ms @ 16 kHz 16-bit mono
        private const val MIN_VALID_PCM_BYTES = 3_200 // >= 100 ms of 16 kHz mono audio
        private const val MAX_CAPTURE_BYTES = 16_000 * 2 * 50 // 50 s cap (~1.6 MB)
        private const val INITIAL_SPEECH_WAIT_MS = 8_000L
        private const val LONG_SPEECH_THRESHOLD_MS = 3_000L
        private const val MAX_ASSISTANT_CAPTURE_MS = 35_000L
        private const val MAX_REPLY_CAPTURE_MS = 45_000L
        private const val RESUME_MEDIA_DELAY_MS = 260L
    }
}
