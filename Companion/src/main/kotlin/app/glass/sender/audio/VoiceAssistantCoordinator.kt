package app.glass.sender.audio

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import app.glass.protocol.AssistantPhase
import app.glass.protocol.ControlPacket
import app.glass.protocol.GlassConstants
import app.glass.protocol.MediaAction
import app.glass.protocol.VoiceSessionMode
import app.glass.protocol.VoiceTranscriptError
import app.glass.sender.media.MediaAndDockBridge
import app.glass.sender.shizuku.IGlassShellService
import app.glass.sender.shizuku.ShizukuController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified automotive Voice & Audio Coordinator on the phone Companion.
 *
 * Orchestrates:
 * 1. **Pause Media + Smart Auto-Resume:** Pauses Spotify/podcasts on voice start and resumes
 *    cleanly when finished — unless Gemini itself started/changed playback.
 * 2. **Gemini Car Experience (`2B`):** Starts on-demand Shizuku `AudioPolicy` car-mic injection,
 *    triggers Gemini with guaranteed audible assistant audio, monitors real-time Android
 *    `AudioRecording` / `AudioPlayback` states (`LISTENING → THINKING → SPEAKING → IDLE`),
 *    and enforces strict half-duplex turn-taking (zero speaker-to-mic echo!).
 * 3. **Notification Voice Reply (`4A`):** Pipes the incoming 16 kHz Wi-Fi car mic stream into
 *    the connected phone's native `PhoneSpeechTranscriber` and streams live partial + final
 *    transcripts right back to the head unit's Notification Alert Card.
 */
class VoiceAssistantCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    private val shizukuController: ShizukuController,
    private val mediaDockBridge: MediaAndDockBridge,
    private val carMicServer: CarMicServer,
    private val sendControlPacket: suspend (ControlPacket) -> Unit,
) {
    private val appContext = context.applicationContext

    private val transcriber = PhoneSpeechTranscriber(
        context = appContext,
        scope = scope,
        onTranscript = { key, text, isFinal, error ->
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
        },
    )

    private var assistantMonitorJob: Job? = null
    private var micInjectWriterJob: Job? = null

    @Volatile
    private var micInjectWritePipe: ParcelFileDescriptor? = null

    @Volatile
    private var activeShellForMic: IGlassShellService? = null

    private val micInjectQueue = LinkedBlockingQueue<ByteArray>(MIC_INJECT_MAX_CHUNKS)
    private val micInjectActive = AtomicBoolean(false)

    @Volatile
    private var currentAssistantPhase: AssistantPhase = AssistantPhase.IDLE

    @Volatile
    private var pausedMediaByVoice: Boolean = false

    @Volatile
    private var mediaFingerprintBeforeVoice: String = ""

    @Volatile
    private var activeVoiceReplyKey: String? = null

    fun triggerAssistant() {
        scope.launch(Dispatchers.IO) {
            // Cancel any in-flight voice reply or previous assistant monitor
            stopNotificationReplyInternal(resumeMedia = false)
            stopAssistantInternal(sendIdle = false, resumeMedia = false, dismissUi = false)

            pauseMediaForVoiceIfPlaying()

            val svc = shizukuController.currentService() ?: shizukuController.ensureBound()
            runCatching { svc?.ensureAssistantAudioAudible() }
            val carMicInjected = if (svc != null) startShizukuMicInjection(svc) else false

            publishAssistantState(
                phase = AssistantPhase.LISTENING,
                subtitle = if (carMicInjected) "Car Mic · Listening…" else "Listening…",
                carMicInjected = carMicInjected,
            )

            // Small beat (~140ms) lets Receiver's warm wake chime finish cleanly before Gemini opens mic
            delay(WAKE_CHIME_LEAD_MS)

            val triggeredViaShell = runCatching { svc?.triggerVoiceAssistant() == true }.getOrDefault(false)
            if (!triggeredViaShell) {
                runCatching {
                    val intent = Intent(Intent.ACTION_ASSIST).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    appContext.startActivity(intent)
                }.onFailure {
                    Log.w(TAG, "Assistant fallback intent failed: ${it.message}")
                }
            }

            startAssistantStateMonitor(svc, carMicInjected)
        }
    }

    fun cancelAssistant() {
        scope.launch(Dispatchers.IO) {
            stopAssistantInternal(sendIdle = true, resumeMedia = true, dismissUi = true)
        }
    }

    fun handleVoiceSessionControl(packet: ControlPacket.VoiceSessionControl) {
        scope.launch(Dispatchers.IO) {
            when (packet.mode) {
                VoiceSessionMode.ASSISTANT -> {
                    if (packet.active) {
                        triggerAssistant()
                    } else {
                        stopAssistantInternal(sendIdle = true, resumeMedia = true, dismissUi = true)
                    }
                }

                VoiceSessionMode.NOTIFICATION_REPLY -> {
                    if (packet.active) {
                        // Start fresh notification voice reply dictation
                        stopAssistantInternal(sendIdle = true, resumeMedia = false, dismissUi = false)
                        stopNotificationReplyInternal(resumeMedia = false)
                        pauseMediaForVoiceIfPlaying()

                        activeVoiceReplyKey = packet.targetKey
                        carMicServer.setPcmSink(
                            sink = { pcm -> transcriber.feedPcm(pcm) },
                            onEnded = { transcriber.finishInput() },
                        )

                        // Wait briefly for wake chime to clear cabin before opening recognizer
                        delay(WAKE_CHIME_LEAD_MS)
                        if (activeVoiceReplyKey == packet.targetKey) {
                            transcriber.start(
                                targetKey = packet.targetKey,
                                sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
                                channels = GlassConstants.DEFAULT_MIC_CHANNELS,
                            )
                        }
                    } else if (packet.targetKey.isNotBlank() && packet.targetKey == activeVoiceReplyKey) {
                        // User tapped "Done Speaking" -> finalize transcript, keep media paused for verify/TTS
                        carMicServer.setPcmSink(null, null)
                        transcriber.finishInput()
                    } else {
                        // Voice reply flow ended (Sent or Cancelled) -> tear down & resume media cleanly
                        stopNotificationReplyInternal(resumeMedia = true)
                    }
                }
            }
        }
    }

    fun onClientDisconnected() {
        scope.launch(Dispatchers.IO) {
            stopNotificationReplyInternal(resumeMedia = true)
            stopAssistantInternal(sendIdle = false, resumeMedia = true, dismissUi = false)
        }
    }

    fun shutdown() {
        transcriber.cancel()
        stopShizukuMicInjection()
        assistantMonitorJob?.cancel()
        assistantMonitorJob = null
    }

    private fun startAssistantStateMonitor(
        svc: IGlassShellService?,
        carMicInjected: Boolean,
    ) {
        assistantMonitorJob?.cancel()
        assistantMonitorJob = scope.launch(Dispatchers.IO) {
            val startedMs = SystemClock.elapsedRealtime()
            var sawRecording = false
            var sawSpeaking = false
            var thinkingSinceMs = 0L
            var silenceAfterSpeakSinceMs = 0L

            try {
                while (isActive) {
                    delay(POLL_INTERVAL_MS)
                    val now = SystemClock.elapsedRealtime()
                    val audioState = if (svc != null) {
                        runCatching { svc.getAssistantAudioState() }.getOrDefault(SHELL_STATE_IDLE)
                    } else {
                        SHELL_STATE_IDLE
                    }

                    when (audioState) {
                        SHELL_STATE_LISTENING -> {
                            sawRecording = true
                            thinkingSinceMs = 0L
                            silenceAfterSpeakSinceMs = 0L
                            if (currentAssistantPhase != AssistantPhase.LISTENING) {
                                publishAssistantState(
                                    phase = AssistantPhase.LISTENING,
                                    subtitle = if (carMicInjected) "Car Mic · Listening…" else "Listening…",
                                    carMicInjected = carMicInjected,
                                )
                            }
                            if ((now - startedMs) >= MAX_LISTENING_MS) {
                                Log.d(TAG, "Assistant listening reached safety timeout")
                                break
                            }
                        }

                        SHELL_STATE_SPEAKING -> {
                            sawSpeaking = true
                            silenceAfterSpeakSinceMs = 0L
                            // Strict half-duplex: close car mic injector the moment Gemini starts speaking!
                            stopShizukuMicInjection()
                            if (currentAssistantPhase != AssistantPhase.SPEAKING) {
                                publishAssistantState(
                                    phase = AssistantPhase.SPEAKING,
                                    subtitle = "Gemini speaking",
                                    carMicInjected = false,
                                )
                            }
                            if ((now - startedMs) >= MAX_TOTAL_ASSISTANT_MS) {
                                break
                            }
                        }

                        else -> {
                            if (sawSpeaking) {
                                if (silenceAfterSpeakSinceMs == 0L) {
                                    silenceAfterSpeakSinceMs = now
                                } else if ((now - silenceAfterSpeakSinceMs) >= SPEAK_TAIL_GRACE_MS) {
                                    break
                                }
                            } else if (sawRecording) {
                                // Gemini closed the mic -> now Thinking / processing response!
                                stopShizukuMicInjection()
                                if (thinkingSinceMs == 0L) {
                                    thinkingSinceMs = now
                                    publishAssistantState(
                                        phase = AssistantPhase.THINKING,
                                        subtitle = "Thinking…",
                                        carMicInjected = false,
                                    )
                                } else if ((now - thinkingSinceMs) >= THINKING_SILENT_TIMEOUT_MS) {
                                    // Silent action completed (e.g. navigation start / toggle)
                                    break
                                }
                            } else {
                                // Haven't seen recording start yet (or OEM hid recording config)
                                if ((now - startedMs) >= INITIAL_LISTEN_WAIT_MS) {
                                    break
                                }
                            }
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.d(TAG, "Assistant monitor ended: ${e.message}")
            } finally {
                stopShizukuMicInjection()
                if (currentAssistantPhase != AssistantPhase.IDLE) {
                    publishAssistantState(AssistantPhase.IDLE, "", false)
                }
                resumeMediaIfPausedByVoice()
            }
        }
    }

    private fun startShizukuMicInjection(svc: IGlassShellService): Boolean {
        stopShizukuMicInjection()
        val pair = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return false
        val pipeRead = pair[0]
        val pipeWrite = pair[1]

        val ok = runCatching {
            svc.startMicInjection(
                pipeRead,
                GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
                GlassConstants.DEFAULT_MIC_CHANNELS,
            )
        }.getOrDefault(false)

        // Close our local copy of read FD so EOF propagates cleanly on stop
        runCatching { pipeRead.close() }

        if (!ok) {
            runCatching { pipeWrite.close() }
            return false
        }

        activeShellForMic = svc
        micInjectWritePipe = pipeWrite
        micInjectQueue.clear()
        micInjectActive.set(true)

        carMicServer.setPcmSink(
            sink = { pcm ->
                if (micInjectActive.get()) {
                    if (!micInjectQueue.offer(pcm)) {
                        micInjectQueue.poll()
                        micInjectQueue.offer(pcm)
                    }
                }
            },
            onEnded = null,
        )

        micInjectWriterJob = scope.launch(Dispatchers.IO) {
            try {
                FileOutputStream(pipeWrite.fileDescriptor).use { out ->
                    while (isActive && micInjectActive.get()) {
                        val chunk = micInjectQueue.poll(80L, TimeUnit.MILLISECONDS) ?: continue
                        if (chunk.isEmpty()) break
                        out.write(chunk)
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (micInjectActive.get()) {
                    Log.d(TAG, "Mic injection pipe writer ended: ${e.message}")
                }
            } finally {
                runCatching { pipeWrite.close() }
            }
        }
        return true
    }

    private fun stopShizukuMicInjection() {
        if (!micInjectActive.compareAndSet(true, false) && micInjectWritePipe == null) {
            return
        }
        carMicServer.setPcmSink(null, null)
        micInjectQueue.clear()
        micInjectQueue.offer(ByteArray(0))
        micInjectWriterJob?.cancel()
        micInjectWriterJob = null

        val pipe = micInjectWritePipe
        micInjectWritePipe = null
        runCatching { pipe?.close() }

        val svc = activeShellForMic
        activeShellForMic = null
        runCatching { svc?.stopMicInjection() }
    }

    private suspend fun stopAssistantInternal(
        sendIdle: Boolean,
        resumeMedia: Boolean,
        dismissUi: Boolean,
    ) {
        val wasActive = currentAssistantPhase != AssistantPhase.IDLE
        assistantMonitorJob?.cancel()
        assistantMonitorJob = null
        stopShizukuMicInjection()

        if (dismissUi && wasActive) {
            runCatching {
                shizukuController.currentService()?.injectGlobalKeyEvent(KeyEvent.KEYCODE_BACK)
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
        carMicServer.setPcmSink(null, null)
        transcriber.cancel()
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
            Log.i(TAG, "Paused media (${media.appLabel}) for voice session")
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

        // Brief calm delay so Gemini's tail audio or confirmation chime finishes before music fades back
        delay(RESUME_MEDIA_DELAY_MS)
        val current = mediaDockBridge.mediaState.value
        val currentFingerprint = "${current.packageName}|${current.title}"
        // Only auto-resume if media is still paused on the same track (respects "play X" / "pause music"!)
        if (!current.isPlaying && (savedFingerprint.isBlank() || currentFingerprint == savedFingerprint)) {
            mediaDockBridge.dispatchMediaAction(MediaAction.PLAY) { keyCode ->
                runCatching {
                    shizukuController.currentService()?.injectGlobalKeyEvent(keyCode) == true
                }.getOrDefault(false)
            }
            Log.i(TAG, "Auto-resumed media after voice session")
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

    companion object {
        private const val TAG = "GlassVoiceCoord"
        private const val SHELL_STATE_IDLE = 0
        private const val SHELL_STATE_LISTENING = 1
        private const val SHELL_STATE_SPEAKING = 3
        private const val MIC_INJECT_MAX_CHUNKS = 40
        private const val WAKE_CHIME_LEAD_MS = 140L
        private const val POLL_INTERVAL_MS = 120L
        private const val INITIAL_LISTEN_WAIT_MS = 7_500L
        private const val MAX_LISTENING_MS = 14_000L
        private const val THINKING_SILENT_TIMEOUT_MS = 4_800L
        private const val SPEAK_TAIL_GRACE_MS = 650L
        private const val MAX_TOTAL_ASSISTANT_MS = 45_000L
        private const val RESUME_MEDIA_DELAY_MS = 350L
    }
}
