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
import app.glass.sender.data.AssistantEngineMode
import app.glass.sender.media.GlassNotificationListenerService
import app.glass.sender.media.MediaAndDockBridge
import app.glass.sender.shizuku.ShizukuController
import app.glass.sender.touch.GlassAccessibilityService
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
import java.util.concurrent.atomic.AtomicReference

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
    private val assistantEngineModeProvider: () -> AssistantEngineMode = { AssistantEngineMode.NATIVE_GEMINI },
    private val primaryDisplayIdProvider: () -> Int,
    private val activeDisplayIdProvider: () -> Int = primaryDisplayIdProvider,
    private val visiblePackageDisplayIdProvider: (String) -> Int = { -1 },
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
    private var externalMonitorJob: Job? = null

    @Volatile
    private var externalAssistantActive: Boolean = false

    @Volatile
    private var externalAssistantTarget: ExternalAssistantTarget = ExternalAssistantTarget.NONE

    private enum class ExternalAssistantTarget {
        NONE,
        MAPS,
        PHONE_SYSTEM,
    }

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
        // If already listening on Car Mic, a second tap finishes speaking early and processes immediately!
        if (currentAssistantPhase == AssistantPhase.LISTENING && activeCaptureStopSignal != null) {
            activeCaptureStopSignal?.complete(Unit)
            return
        }
        // If already listening on Native Gemini (Maps or Phone), or thinking/speaking, tapping again cancels cleanly
        if ((currentAssistantPhase == AssistantPhase.LISTENING && externalAssistantActive) ||
            currentAssistantPhase == AssistantPhase.THINKING ||
            currentAssistantPhase == AssistantPhase.SPEAKING
        ) {
            cancelAssistant()
            return
        }

        assistantJob?.cancel()
        assistantJob = scope.launch(Dispatchers.IO) {
            stopNotificationReplyInternal(resumeMedia = false)
            voiceSpeaker.stop()

            val engineMode = assistantEngineModeProvider()

            // Native Gemini (Default):
            // 1. When Google Maps is actively navigating on a Car Display, tap Maps' native
            //    in-app Gemini button directly (zero phone popup, route-aware stops).
            // 2. Everywhere else, trigger the phone's built-in system Gemini via KEYCODE_ASSIST
            //    (exact same assistant as holding your phone's side button — full Google account,
            //    weather, calendar, reminders, smart home — while Glass's taskbar pill mirrors
            //    Listening / Thinking / Speaking live and OLED Screen Off keeps the phone dark!).
            if (engineMode == AssistantEngineMode.NATIVE_GEMINI) {
                if (tryTriggerNativeMapsGemini()) {
                    externalAssistantTarget = ExternalAssistantTarget.MAPS
                    externalAssistantActive = true
                    publishAssistantState(AssistantPhase.LISTENING, "Gemini in Maps", false)
                    return@launch
                }
                // Tell the Car Display immediately that native Phone Gemini is handling this turn
                // (cancels CarMicStreamer before its 220ms wake-chime delay while Phone Gemini opens).
                publishAssistantState(AssistantPhase.LISTENING, "Gemini · Listening…", false)
                if (tryTriggerPhoneSystemGemini()) {
                    externalAssistantTarget = ExternalAssistantTarget.PHONE_SYSTEM
                    externalAssistantActive = true
                    return@launch
                }
            }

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
                    } else if (currentAssistantPhase == AssistantPhase.LISTENING && activeCaptureStopSignal != null) {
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

    fun onClientConnected() {
        startExternalAssistantMonitor()
    }

    fun onClientDisconnected() {
        externalMonitorJob?.cancel()
        externalMonitorJob = null
        externalAssistantActive = false
        externalAssistantTarget = ExternalAssistantTarget.NONE
        scope.launch(Dispatchers.IO) {
            speakRequestJob?.cancel()
            speakRequestJob = null
            activeSpeakRequestId = null
            stopNotificationReplyInternal(resumeMedia = true)
            stopAssistantInternal(sendIdle = false, resumeMedia = true)
        }
    }

    fun shutdown() {
        externalMonitorJob?.cancel()
        externalMonitorJob = null
        externalAssistantActive = false
        externalAssistantTarget = ExternalAssistantTarget.NONE
        speakRequestJob?.cancel()
        assistantJob?.cancel()
        voiceReplyJob?.cancel()
        fallbackTranscriber.cancel()
        voiceSpeaker.shutdown()
        carMicServer.setPcmSink(null, null)
    }

    /**
     * Lightweight passive monitor that reflects native Gemini sessions (tapped inside Google Maps,
     * triggered via Hybrid/Gemini-App handoff, or invoked via "Hey Google") right inside Glass's
     * center taskbar pill (`Listening…` -> `Thinking…` -> `Gemini · Speaking`) using Shizuku's
     * live `AudioManager` recording & `USAGE_ASSISTANT` playback inspection.
     */
    private fun startExternalAssistantMonitor() {
        if (externalMonitorJob?.isActive == true) return
        externalMonitorJob = scope.launch(Dispatchers.IO) {
            var lastActiveMs = 0L
            var sawListeningOrSpeaking = false
            while (isActive) {
                delay(EXTERNAL_MONITOR_POLL_MS)
                // Never interfere while Glass's own voice capture or notification reply is active
                if (assistantJob?.isActive == true || voiceReplyJob?.isActive == true) {
                    externalAssistantActive = false
                    sawListeningOrSpeaking = false
                    continue
                }
                val svc = shizukuController.currentService() ?: continue
                val audioState = runCatching { svc.getAssistantAudioState() }
                    .getOrDefault(SHELL_STATE_IDLE)
                val now = SystemClock.elapsedRealtime()

                when (audioState) {
                    SHELL_STATE_LISTENING -> {
                        lastActiveMs = now
                        sawListeningOrSpeaking = true
                        externalAssistantActive = true
                        if (currentAssistantPhase != AssistantPhase.LISTENING) {
                            publishAssistantState(AssistantPhase.LISTENING, "Gemini · Listening…", false)
                        }
                    }

                    SHELL_STATE_SPEAKING -> {
                        lastActiveMs = now
                        sawListeningOrSpeaking = true
                        externalAssistantActive = true
                        if (currentAssistantPhase != AssistantPhase.SPEAKING) {
                            publishAssistantState(AssistantPhase.SPEAKING, "Speaking via Car Audio", false)
                        }
                    }

                    else -> {
                        if (externalAssistantActive) {
                            val idleElapsed = if (lastActiveMs > 0L) now - lastActiveMs else 0L
                            when {
                                // Handed off from Hybrid/Gemini-App but native mic hasn't opened yet
                                !sawListeningOrSpeaking && lastActiveMs == 0L -> {
                                    lastActiveMs = now
                                }
                                !sawListeningOrSpeaking && idleElapsed >= EXTERNAL_HANDOFF_GRACE_MS -> {
                                    externalAssistantActive = false
                                    externalAssistantTarget = ExternalAssistantTarget.NONE
                                    lastActiveMs = 0L
                                    if (currentAssistantPhase != AssistantPhase.IDLE) {
                                        publishAssistantState(AssistantPhase.IDLE, "", false)
                                    }
                                }
                                // Just finished listening -> show Thinking… while native Gemini fetches answer
                                currentAssistantPhase == AssistantPhase.LISTENING && sawListeningOrSpeaking -> {
                                    publishAssistantState(AssistantPhase.THINKING, "Gemini · Thinking…", false)
                                }
                                currentAssistantPhase == AssistantPhase.THINKING && idleElapsed >= EXTERNAL_THINKING_TIMEOUT_MS -> {
                                    externalAssistantActive = false
                                    externalAssistantTarget = ExternalAssistantTarget.NONE
                                    sawListeningOrSpeaking = false
                                    lastActiveMs = 0L
                                    publishAssistantState(AssistantPhase.IDLE, "", false)
                                }
                                currentAssistantPhase == AssistantPhase.SPEAKING && idleElapsed >= EXTERNAL_SPEAK_TAIL_MS -> {
                                    externalAssistantActive = false
                                    externalAssistantTarget = ExternalAssistantTarget.NONE
                                    sawListeningOrSpeaking = false
                                    lastActiveMs = 0L
                                    publishAssistantState(AssistantPhase.IDLE, "", false)
                                }
                            }
                        }
                    }
                }
            }
        }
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
     * using [CarMicVad] (200 Hz–3000 Hz speech-band energy + dual-window stationary noise floor
     * tracker + 60 ms onset/hold debounce) so cabin rumble, road bumps, and hardware AGC
     * gain-pumping can never freeze or deadlock "Listening".
     */
    private suspend fun captureUtteranceFromCarMic(
        initialWaitMs: Long,
        isReply: Boolean,
        maxDurationMs: Long,
    ): ByteArray {
        val pcmBuffer = ByteArrayOutputStream(96 * 1024)
        val stopSignal = CompletableDeferred<Unit>()
        activeCaptureStopSignal = stopSignal

        val startMs = SystemClock.elapsedRealtime()
        val vad = CarMicVad(
            pauseMode = voicePauseMode,
            isReply = isReply,
            initialWaitMs = initialWaitMs,
            maxDurationMs = maxDurationMs,
            startMs = startMs,
        )
        val bufLock = Any()
        val stopReason = AtomicReference("manual_or_eof")

        carMicServer.setPcmSink(
            sink = { chunk ->
                if (chunk.isEmpty() || stopSignal.isCompleted) return@setPcmSink
                val now = SystemClock.elapsedRealtime()
                val chunkStartByte: Int
                val chunkEndByte: Int
                synchronized(bufLock) {
                    chunkStartByte = pcmBuffer.size()
                    if (chunkStartByte < MAX_CAPTURE_BYTES) {
                        pcmBuffer.write(chunk)
                    }
                    chunkEndByte = pcmBuffer.size()
                }
                vad.processChunk(chunk, chunkStartByte, chunkEndByte, now)
            },
            onEnded = {
                // Only treat TCP EOF as utterance end if we already received live audio!
                if (vad.receivedAnyPcm) {
                    stopReason.compareAndSet("manual_or_eof", "mic_eof")
                    stopSignal.complete(Unit)
                }
            },
        )

        val watchdog = scope.launch(Dispatchers.IO) {
            while (isActive && !stopSignal.isCompleted) {
                delay(60L)
                val reason = vad.checkStopReason(SystemClock.elapsedRealtime())
                if (reason != null) {
                    stopReason.compareAndSet("manual_or_eof", reason)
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
        val totalMs = SystemClock.elapsedRealtime() - startMs
        Log.i(
            TAG,
            "CarMic VAD finished: reason=${stopReason.get()} mode=${vad.pauseMode.name} " +
                "heard=${vad.heardSpeech} dur=${totalMs}ms floor=${vad.ambientFloorRms.toInt()} " +
                "peak=${vad.speechPeakRms.toInt()} bytes=${full.size}",
        )
        val firstOff = vad.firstSpeechByteOffset
        val lastOff = vad.lastSpeechByteOffset
        if (firstOff >= 0 && lastOff > firstOff) {
            val start = (firstOff - TRIM_PRE_PAD_BYTES).coerceAtLeast(0) and 1.inv()
            val end = (lastOff + TRIM_POST_PAD_BYTES).coerceAtMost(full.size) and 1.inv()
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
        val wasExternal = externalAssistantActive
        val prevTarget = externalAssistantTarget
        externalAssistantActive = false
        externalAssistantTarget = ExternalAssistantTarget.NONE
        assistantJob?.cancel()
        assistantJob = null
        carMicServer.setPcmSink(null, null)
        voiceSpeaker.stop()
        if (wasExternal && sendIdle) {
            if (prevTarget == ExternalAssistantTarget.PHONE_SYSTEM) {
                // Dismiss Phone System Gemini on Display 0 without pressing Back inside Maps/Music on Car Display!
                runCatching { shizukuController.currentService()?.injectGlobalKeyEvent(android.view.KeyEvent.KEYCODE_BACK) }
            } else {
                val targetDisplay = visiblePackageDisplayIdProvider(MAPS_PACKAGE)
                    .takeIf { it > 0 }
                    ?: activeDisplayIdProvider()
                if (targetDisplay > 0) {
                    runCatching { shizukuController.currentService()?.injectKeyAction(android.view.KeyEvent.KEYCODE_BACK, targetDisplay) }
                }
            }
        }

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

    private fun tryTriggerNativeMapsGemini(): Boolean {
        val accessibility = GlassAccessibilityService.instance ?: return false
        val nav = GlassNotificationListenerService.rawNavigationState.value
        if (!nav.active || nav.packageName != MAPS_PACKAGE) return false
        val mapsDisplayId = visiblePackageDisplayIdProvider(MAPS_PACKAGE)
        if (mapsDisplayId <= 0) return false

        val tapped = accessibility.tapMatchingNodeOnDisplay(
            displayId = mapsDisplayId,
            allowedPackages = setOf(MAPS_PACKAGE),
            matchKeywords = MAPS_GEMINI_BUTTON_KEYWORDS,
            excludeKeywords = MAPS_GEMINI_EXCLUDE_KEYWORDS,
        )
        if (tapped) {
            Log.i(TAG, "Hybrid Assistant handed off to native Google Maps Gemini on display $mapsDisplayId")
        }
        return tapped
    }

    private suspend fun tryTriggerPhoneSystemGemini(): Boolean {
        val svc = shizukuController.currentService() ?: shizukuController.ensureBound() ?: return false
        val triggered = runCatching { svc.triggerVoiceAssistant() }.getOrDefault(false)
        if (!triggered) return false

        // Verify whether Gemini immediately opened the microphone (expected via SearchManager /
        // KEYCODE_VOICE_ASSIST / non-keyboard KEYCODE_ASSIST). If Gemini opened its Display 0
        // bottom sheet in idle/text mode on OxygenOS 16, auto-tap its Mic button via Accessibility!
        val alreadyListening = runCatching { svc.getAssistantAudioState() == SHELL_STATE_LISTENING }
            .getOrDefault(false)
        if (!alreadyListening) {
            val accessibility = GlassAccessibilityService.instance
            if (accessibility != null) {
                for (attempt in 0 until 4) {
                    if (attempt > 0) delay(160L)
                    if (runCatching { svc.getAssistantAudioState() == SHELL_STATE_LISTENING }.getOrDefault(false)) {
                        break
                    }
                    val tapped = accessibility.tapMatchingNodeOnDisplay(
                        displayId = 0,
                        allowedPackages = PHONE_GEMINI_OVERLAY_PACKAGES,
                        matchKeywords = PHONE_GEMINI_MIC_KEYWORDS,
                        excludeKeywords = PHONE_GEMINI_MIC_EXCLUDES,
                    )
                    if (tapped) {
                        Log.i(TAG, "Auto-tapped Phone Gemini mic button on Display 0 via Accessibility")
                        break
                    }
                }
            }
        }
        Log.i(TAG, "Triggered native Phone System Gemini via Shizuku")
        return true
    }

    companion object {
        private const val TAG = "GlassVoiceCoord"
        private const val SHELL_STATE_IDLE = 0
        private const val SHELL_STATE_LISTENING = 1
        private const val SHELL_STATE_SPEAKING = 3
        private const val EXTERNAL_MONITOR_POLL_MS = 280L
        private const val EXTERNAL_HANDOFF_GRACE_MS = 4_000L
        private const val EXTERNAL_THINKING_TIMEOUT_MS = 12_000L
        private const val EXTERNAL_SPEAK_TAIL_MS = 700L
        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
        private val PHONE_GEMINI_OVERLAY_PACKAGES = setOf(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.bard",
        )
        private val PHONE_GEMINI_MIC_KEYWORDS = listOf(
            "use microphone",
            "voice input",
            "ask with voice",
            "microphone",
            "speak",
            "mic",
        )
        private val PHONE_GEMINI_MIC_EXCLUDES = listOf(
            "live",
            "close",
            "back",
            "keyboard",
            "camera",
            "gallery",
            "photo",
            "image",
            "upload",
            "attach",
            "plus",
            "mute",
            "settings",
        )
        private val MAPS_GEMINI_BUTTON_KEYWORDS = listOf(
            "ask gemini",
            "gemini",
            "voice commands",
            "google assistant",
            "assistant",
            "voice search",
            "microphone",
        )
        private val MAPS_GEMINI_EXCLUDE_KEYWORDS = listOf(
            "mute",
            "unmute",
            "exit",
            "close",
            "stop navigation",
            "report",
            "re-center",
            "recenter",
        )
        private const val ASSISTANT_FALLBACK_KEY = "__glass_assistant_fallback__"
        private const val TRIM_PRE_PAD_BYTES = 6_400 // 200 ms @ 16 kHz 16-bit mono
        private const val TRIM_POST_PAD_BYTES = 9_600 // 300 ms @ 16 kHz 16-bit mono
        private const val MIN_VALID_PCM_BYTES = 3_200 // >= 100 ms of 16 kHz mono audio
        private const val MAX_CAPTURE_BYTES = 16_000 * 2 * 50 // 50 s cap (~1.6 MB)
        private const val INITIAL_SPEECH_WAIT_MS = 8_000L
        private const val MAX_ASSISTANT_CAPTURE_MS = 35_000L
        private const val MAX_REPLY_CAPTURE_MS = 45_000L
        private const val RESUME_MEDIA_DELAY_MS = 260L
    }
}
