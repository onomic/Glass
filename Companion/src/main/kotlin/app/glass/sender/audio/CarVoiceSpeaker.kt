package app.glass.sender.audio

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

/**
 * Phone-side neural Text-to-Speech routed explicitly over **`USAGE_MEDIA`** (`STREAM_MUSIC`) so
 * Shizuku `REMOTE_SUBMIX` captures and streams Glass Voice answers crystal-clear through the car
 * speakers (avoiding Android's silent `USAGE_ASSISTANT` routing during Wi-Fi Audio!).
 */
class CarVoiceSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private val readySignal = CompletableDeferred<Boolean>()
    private val lock = Any()

    @Volatile
    private var activeCompletion: CompletableDeferred<Boolean>? = null

    @Volatile
    private var activeUtteranceId: String? = null

    private var tts: TextToSpeech? = null

    init {
        tts = runCatching {
            TextToSpeech(appContext) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (ok) {
                    tts?.let { engine ->
                        runCatching { engine.language = Locale.getDefault() }
                        runCatching {
                            engine.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                        }
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit

                            override fun onDone(utteranceId: String?) {
                                finishUtterance(utteranceId, success = true)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                finishUtterance(utteranceId, success = false)
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                finishUtterance(utteranceId, success = false)
                            }
                        })
                    }
                } else {
                    Log.w(TAG, "Phone TextToSpeech init failed (status=$status)")
                }
                readySignal.complete(ok)
            }
        }.onFailure {
            Log.w(TAG, "Unable to create phone TextToSpeech: ${it.message}")
            readySignal.complete(false)
        }.getOrNull()
    }

    suspend fun speakAndWait(text: String, timeoutMs: Long = 22_000L): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val isReady = withTimeoutOrNull(2_500L) { readySignal.await() } ?: false
        val engine = tts ?: return false
        if (!isReady) return false

        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Boolean>()
        synchronized(lock) {
            activeCompletion?.complete(false)
            activeUtteranceId = id
            activeCompletion = deferred
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val queued = runCatching {
            engine.speak(clean, TextToSpeech.QUEUE_FLUSH, params, id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)

        if (!queued) {
            finishUtterance(id, success = false)
            return false
        }

        val completed = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (!completed) {
            stop()
        }
        return completed
    }

    fun stop() {
        synchronized(lock) {
            activeUtteranceId = null
            activeCompletion?.complete(false)
            activeCompletion = null
        }
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
    }

    private fun finishUtterance(utteranceId: String?, success: Boolean) {
        synchronized(lock) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
                activeUtteranceId = null
                activeCompletion?.complete(success)
                activeCompletion = null
            }
        }
    }

    companion object {
        private const val TAG = "GlassCarVoiceSpeaker"
    }
}
