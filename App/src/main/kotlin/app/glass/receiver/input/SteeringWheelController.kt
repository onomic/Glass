package app.glass.receiver.input

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.glass.protocol.MediaAction
import app.glass.receiver.data.ReceiverSettings
import app.glass.receiver.data.SWC_KEY_DISABLED
import app.glass.receiver.data.swcKeyDisplayName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SwcLearnTarget {
    VOICE_ASSISTANT,
    PLAY_PAUSE,
}

/**
 * Multi-path Steering Wheel Control (SWC) & Hardware Media Button handler for FYT UIS7862 head units.
 *
 * Captures steering wheel button presses arriving via:
 * 1. Active [MediaSession] media button & transport callbacks (how `com.syu.ms` routes SWC keys)
 * 2. Dynamic `ACTION_MEDIA_BUTTON` broadcast receiver
 * 3. Foreground [android.app.Activity.dispatchKeyEvent] direct hardware key delivery
 *
 * Includes a Relay-style live "Press Steering Wheel Button to Learn…" capture mode and 200 ms
 * cross-path deduplication so every press triggers cleanly once.
 */
class SteeringWheelController(
    context: Context,
    private val settingsProvider: () -> ReceiverSettings,
    private val onMediaAction: (MediaAction) -> Unit,
    private val onTriggerAssistant: () -> Unit,
    private val onLearnedKey: (SwcLearnTarget, Int) -> Unit,
) {
    private val appContext = context.applicationContext

    private val _learningTarget = MutableStateFlow<SwcLearnTarget?>(null)
    val learningTarget: StateFlow<SwcLearnTarget?> = _learningTarget.asStateFlow()

    private val _lastLearnedSummary = MutableStateFlow<String?>(null)
    val lastLearnedSummary: StateFlow<String?> = _lastLearnedSummary.asStateFlow()

    private var mediaSession: MediaSession? = null
    private var receiverRegistered = false

    @Volatile
    private var lastHandledKeyCode: Int = -1

    @Volatile
    private var lastHandledTimeMs: Long = 0L

    private val mediaButtonReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return
            val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return
            if (handleKeyEvent(event, fromMediaSession = false)) {
                runCatching { abortBroadcast() }
            }
        }
    }

    fun start() {
        if (mediaSession == null) {
            runCatching {
                val session = MediaSession(appContext, "GlassCarOsSwc").apply {
                    @Suppress("DEPRECATION")
                    setFlags(
                        MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                            MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
                    )
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(
                                PlaybackState.ACTION_PLAY or
                                    PlaybackState.ACTION_PAUSE or
                                    PlaybackState.ACTION_PLAY_PAUSE or
                                    PlaybackState.ACTION_FAST_FORWARD or
                                    PlaybackState.ACTION_REWIND or
                                    PlaybackState.ACTION_SKIP_TO_NEXT or
                                    PlaybackState.ACTION_SKIP_TO_PREVIOUS,
                            )
                            .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                            .build()
                    )
                    setCallback(object : MediaSession.Callback() {
                        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                            val event = IntentCompat.getParcelableExtra(
                                mediaButtonIntent,
                                Intent.EXTRA_KEY_EVENT,
                                KeyEvent::class.java,
                            ) ?: return super.onMediaButtonEvent(mediaButtonIntent)
                            return handleKeyEvent(event, fromMediaSession = true) ||
                                super.onMediaButtonEvent(mediaButtonIntent)
                        }

                        override fun onPlay() {
                            handleSyntheticKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                        }

                        override fun onPause() {
                            handleSyntheticKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                        }

                        override fun onFastForward() {
                            handleSyntheticKeyCode(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                        }

                        override fun onSkipToNext() {
                            handleSyntheticKeyCode(KeyEvent.KEYCODE_MEDIA_NEXT)
                        }

                        override fun onSkipToPrevious() {
                            handleSyntheticKeyCode(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                        }
                    })
                    isActive = true
                }
                mediaSession = session
            }.onFailure {
                Log.w(TAG, "Failed creating MediaSession for SWC: ${it.message}")
            }
        }

        if (!receiverRegistered) {
            val filter = IntentFilter(Intent.ACTION_MEDIA_BUTTON).apply {
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
            }
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    mediaButtonReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED,
                )
                receiverRegistered = true
            }.onFailure {
                Log.w(TAG, "Failed registering ACTION_MEDIA_BUTTON receiver: ${it.message}")
            }
        }
    }

    fun stop() {
        cancelLearning()
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(mediaButtonReceiver) }
            receiverRegistered = false
        }
        mediaSession?.let { session ->
            runCatching {
                session.isActive = false
                session.release()
            }
        }
        mediaSession = null
    }

    fun startLearning(target: SwcLearnTarget) {
        _lastLearnedSummary.value = null
        _learningTarget.value = target
    }

    fun cancelLearning() {
        _learningTarget.value = null
    }

    fun handleKeyEvent(event: KeyEvent, fromMediaSession: Boolean = false): Boolean {
        val code = event.keyCode
        if (isReservedSystemKey(code)) return false

        // Consume both DOWN and UP for keys we handle so Android/FYT doesn't trigger a fallback action on UP.
        val learning = _learningTarget.value
        if (learning != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (isDuplicatePress(code)) return true
                _learningTarget.value = null
                _lastLearnedSummary.value = "Captured ${swcKeyDisplayName(code)}"
                onLearnedKey(learning, code)
            }
            return true
        }

        val action = resolveMappedAction(code, settingsProvider()) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (!isDuplicatePress(code)) {
                dispatchResolvedAction(action, code, fromMediaSession)
            }
        }
        return true
    }

    private fun handleSyntheticKeyCode(code: Int) {
        val learning = _learningTarget.value
        if (learning != null) {
            if (!isDuplicatePress(code)) {
                _learningTarget.value = null
                _lastLearnedSummary.value = "Captured ${swcKeyDisplayName(code)}"
                onLearnedKey(learning, code)
            }
            return
        }
        val action = resolveMappedAction(code, settingsProvider()) ?: return
        if (!isDuplicatePress(code)) {
            dispatchResolvedAction(action, code, fromMediaSession = true)
        }
    }

    private fun dispatchResolvedAction(
        action: SwcResolvedAction,
        keyCode: Int,
        fromMediaSession: Boolean,
    ) {
        Log.i(TAG, "SWC action=$action (keyCode=$keyCode, mediaSession=$fromMediaSession)")
        when (action) {
            SwcResolvedAction.VOICE_ASSISTANT -> onTriggerAssistant()
            SwcResolvedAction.PLAY_PAUSE -> onMediaAction(MediaAction.PLAY_PAUSE)
            SwcResolvedAction.PLAY -> onMediaAction(MediaAction.PLAY)
            SwcResolvedAction.PAUSE -> onMediaAction(MediaAction.PAUSE)
            SwcResolvedAction.NEXT -> onMediaAction(MediaAction.NEXT)
            SwcResolvedAction.PREVIOUS -> onMediaAction(MediaAction.PREVIOUS)
        }
    }

    private fun resolveMappedAction(
        keyCode: Int,
        settings: ReceiverSettings,
    ): SwcResolvedAction? {
        if (settings.swcVoiceKeyCode != SWC_KEY_DISABLED && keyCode == settings.swcVoiceKeyCode) {
            return SwcResolvedAction.VOICE_ASSISTANT
        }
        if (settings.swcVoiceKeyCode != SWC_KEY_DISABLED &&
            (keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == KeyEvent.KEYCODE_ASSIST)
        ) {
            return SwcResolvedAction.VOICE_ASSISTANT
        }
        if (settings.swcPlayPauseKeyCode != SWC_KEY_DISABLED) {
            when (keyCode) {
                settings.swcPlayPauseKeyCode,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> return SwcResolvedAction.PLAY_PAUSE
                KeyEvent.KEYCODE_MEDIA_PLAY -> return SwcResolvedAction.PLAY
                KeyEvent.KEYCODE_MEDIA_PAUSE -> return SwcResolvedAction.PAUSE
            }
        }
        if (settings.swcForwardSkipKeys) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> return SwcResolvedAction.NEXT
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> return SwcResolvedAction.PREVIOUS
            }
        }
        return null
    }

    private fun isReservedSystemKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH,
        KeyEvent.KEYCODE_POWER -> true
        else -> false
    }

    private fun isDuplicatePress(keyCode: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        val duplicate = keyCode == lastHandledKeyCode && (now - lastHandledTimeMs) < DEDUPE_WINDOW_MS
        if (!duplicate) {
            lastHandledKeyCode = keyCode
            lastHandledTimeMs = now
        }
        return duplicate
    }

    private enum class SwcResolvedAction {
        VOICE_ASSISTANT,
        PLAY_PAUSE,
        PLAY,
        PAUSE,
        NEXT,
        PREVIOUS,
    }

    companion object {
        private const val TAG = "GlassSwcController"
        private const val DEDUPE_WINDOW_MS = 220L
    }
}
