package app.glass.sender.audio

import android.util.Base64
import android.util.Log
import app.glass.protocol.GlassConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class GlassVoiceAction {
    NAVIGATE,
    PLAY_MEDIA,
    MEDIA_CONTROL,
    CALL,
    LAYOUT,
    OPEN_APP,
    SPEAK_ONLY,
}

data class GlassVoiceCommandResult(
    val transcript: String,
    val action: GlassVoiceAction,
    val target: String,
    val spokenReply: String,
)

enum class GlassGeminiVoice(
    val voiceName: String,
    val label: String,
    val styleHint: String,
) {
    KORE("Kore", "Kore", "Warm & clear"),
    AOEDE("Aoede", "Aoede", "Natural & friendly"),
    PUCK("Puck", "Puck", "Upbeat & lively"),
    CHARON("Charon", "Charon", "Deep & calm"),
    FENRIR("Fenrir", "Fenrir", "Crisp & confident"),
    LEDA("Leda", "Leda", "Soft & smooth");

    companion object {
        fun fromName(name: String?): GlassGeminiVoice =
            entries.firstOrNull { it.voiceName.equals(name?.trim(), ignoreCase = true) } ?: KORE
    }
}

data class SynthesizedAudio(
    val pcm16Le: ByteArray,
    val sampleRate: Int,
    val channels: Int,
    val modelUsed: String,
)

/**
 * Lightweight zero-dependency REST client for **Gemini 3.x Flash / Flash-Lite** native audio
 * understanding, **Google Search grounding**, **AI contextual quick replies**, and **Gemini 3.8
 * Flash TTS** real-time streaming human speech synthesis.
 *
 * Engineered for minimal automotive latency & high availability:
 * - Targets live, high-capacity 2026 Gemini 3.x models first (avoiding busy/throttled 2.5 tiers)
 * - Uses per-model minimal/zero thinking (`thinkingLevel: minimal` on 3.x/4.x, `thinkingBudget: 0` on 2.5)
 * - Compresses longer voice clips to hardware ADTS AAC (`~9×` smaller cellular upload than raw WAV)
 * - Assistant Commands & Q&A: `gemini-3.8-flash` → `gemini-3.6-flash` → `gemini-3.5-flash-lite` → `gemini-flash-latest`
 * - Fast Dictation & Quick Replies: `gemini-3.5-flash-lite` → `gemini-3.6-flash` → `gemini-3.8-flash` → `gemini-flash-lite-latest`
 * - Real-Time Streaming TTS: `gemini-3.8-flash-lite-tts` → `gemini-3.8-flash-tts` → `gemini-2.5-flash-preview-tts`
 */
object GeminiVoiceClient {

    private const val TAG = "GlassGeminiVoice"
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    private val ASSISTANT_MODEL_WATERFALL = listOf(
        "gemini-3.6-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-flash-latest",
        "gemini-flash-lite-latest",
    )
    private val TRANSCRIBE_MODEL_WATERFALL = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-3.8-flash",
        "gemini-flash-lite-latest",
        "gemini-flash-latest",
    )
    private val SMART_REPLY_MODEL_WATERFALL = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-flash-lite-latest",
    )
    private val TTS_MODEL_WATERFALL = listOf(
        "gemini-3.8-flash-lite-tts",
        "gemini-3.8-flash-tts",
        "gemini-2.5-flash-preview-tts",
    )
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 18_000
    private const val TTS_READ_TIMEOUT_MS = 6_500 // Fail fast into instant neural TTS if cloud TTS stalls
    private const val MODEL_COOLDOWN_MS = 5 * 60 * 1_000L // Skip 404/429/503 models for 5 min
    private const val SEARCH_COOLDOWN_MS = 15 * 60 * 1_000L // Remember if a model/key rejects search+audio
    private val RATE_REGEX = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE)
    private val modelCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val searchToolCooldownUntilMs = ConcurrentHashMap<String, Long>()

    private fun orderedCandidates(waterfall: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val healthy = waterfall.filter { (modelCooldownUntilMs[it] ?: 0L) <= now }
        return if (healthy.isNotEmpty()) healthy else waterfall
    }

    private fun markModelUnhealthy(model: String) {
        modelCooldownUntilMs[model] = System.currentTimeMillis() + MODEL_COOLDOWN_MS
    }

    private fun markModelHealthy(model: String) {
        modelCooldownUntilMs.remove(model)
    }

    fun testApiKey(apiKey: String): Result<String> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return Result.failure(IllegalArgumentException("API key is empty"))
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "Reply with just OK.")))
                    }
                ),
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("maxOutputTokens", 12)
                },
            )
        }
        return postWithModelWaterfall(cleanKey, body, TRANSCRIBE_MODEL_WATERFALL).map { (model, _) ->
            "Connected · $model"
        }
    }

    /**
     * Streams natural human speech PCM chunks in real time using Gemini Native TTS
     * (`:streamGenerateContent?alt=sse` on `gemini-3.8-flash-lite-tts` → `gemini-3.8-flash-tts`
     * → `gemini-2.5-flash-preview-tts`).
     *
     * Sends ONLY the verbatim spoken [text] (no instruction prefix, which Gemini 3.8 TTS would
     * speak aloud) and delivers decoded PCM chunks as soon as the first SSE event arrives (~300–600 ms).
     *
     * Returns `Result.success(modelUsed)` if at least one PCM chunk was streamed (or stopped cleanly
     * after playback began), or `Result.failure` if no audio could be obtained so the caller can
     * fall back to on-device neural TTS.
     */
    fun streamSynthesizeSpeechPcm(
        apiKey: String,
        text: String,
        voiceName: String = GlassGeminiVoice.KORE.voiceName,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false),
        onConnectionOpen: (HttpURLConnection?) -> Unit = {},
        onPcmChunk: (pcm16Le: ByteArray, sampleRate: Int, channels: Int, modelUsed: String) -> Unit,
    ): Result<String> {
        val cleanKey = apiKey.trim()
        val cleanText = text.trim()
        if (cleanKey.isEmpty()) return Result.failure(IllegalStateException("Gemini API key missing"))
        if (cleanText.isEmpty()) return Result.failure(IllegalArgumentException("Text is empty"))

        val safeVoice = GlassGeminiVoice.fromName(voiceName).voiceName
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        // Gemini 3.8 TTS reads parts[].text strictly verbatim — NEVER prefix style instructions here!
                        put("parts", JSONArray().put(JSONObject().put("text", cleanText)))
                    }
                ),
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", safeVoice),
                            ),
                        ),
                    )
                },
            )
        }

        var lastError: Throwable? = null
        for (model in orderedCandidates(TTS_MODEL_WATERFALL)) {
            if (cancelledFlag.get()) return Result.failure(IllegalStateException("Cancelled"))
            val attempt = postStreamGenerateAudio(
                model = model,
                apiKey = cleanKey,
                requestBody = body,
                cancelledFlag = cancelledFlag,
                onConnectionOpen = onConnectionOpen,
                onPcmChunk = onPcmChunk,
            )
            if (attempt.isSuccess) {
                markModelHealthy(model)
                return Result.success(model)
            }
            val err = attempt.exceptionOrNull()
            lastError = err
            if (cancelledFlag.get()) {
                return Result.failure(err ?: IllegalStateException("Cancelled"))
            }
            val msg = err?.message.orEmpty()
            if (msg.contains("API_KEY_INVALID", ignoreCase = true) ||
                msg.contains("API key not valid", ignoreCase = true)
            ) {
                return Result.failure(err ?: IllegalStateException("Invalid API key"))
            }
            markModelUnhealthy(model)
            Log.i(TAG, "TTS model $model unavailable/throttled ($msg); trying next TTS model…")
        }
        return Result.failure(lastError ?: IllegalStateException("Gemini TTS unavailable"))
    }

    fun transcribeNotificationReply(
        apiKey: String,
        pcm16Le: ByteArray,
        sampleRate: Int = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
        channels: Int = GlassConstants.DEFAULT_MIC_CHANNELS,
    ): Result<String> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return Result.failure(IllegalStateException("Gemini API key missing"))
        if (pcm16Le.size < 1_600) return Result.success("")

        val encoded = AudioCompressor.encodeForGeminiUpload(pcm16Le, sampleRate, channels)
        val audioB64 = Base64.encodeToString(encoded.bytes, Base64.NO_WRAP)
        val prompt = """
            Transcribe this dictated text message recorded inside a car verbatim.
            Output ONLY the clean message text with natural capitalization and punctuation.
            No quotes, no labels, no explanation. If only silence or road noise, output EMPTY.
        """.trimIndent()

        val body = buildAudioRequestJson(
            prompt = prompt,
            audioMimeType = encoded.mimeType,
            audioBase64 = audioB64,
            maxTokens = 384,
            expectJsonMime = false,
            enableGoogleSearch = false,
        )
        return postWithModelWaterfall(cleanKey, body, TRANSCRIBE_MODEL_WATERFALL).map { (_, rawText) ->
            val cleaned = rawText
                .trim()
                .removePrefix("\"")
                .removeSuffix("\"")
                .trim()
            if (cleaned.equals("EMPTY", ignoreCase = true) ||
                cleaned.equals("[silence]", ignoreCase = true) ||
                cleaned.equals("(silence)", ignoreCase = true)
            ) {
                ""
            } else {
                cleaned
            }
        }
    }

    /**
     * Generates 3–4 short, natural, driving-safe contextual quick replies tailored to the incoming
     * message or grouped conversation thread (~250–450 ms via `gemini-2.5-flash-lite`, thinking off).
     */
    fun generateSmartReplies(
        apiKey: String,
        senderName: String,
        messages: List<String>,
    ): Result<List<String>> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return Result.failure(IllegalStateException("Gemini API key missing"))
        val cleanMsgs = messages.map { it.trim() }.filter { it.isNotEmpty() }.takeLast(6)
        if (cleanMsgs.isEmpty()) return Result.success(emptyList())

        val threadText = cleanMsgs.joinToString("\n- ", prefix = "- ")
        val prompt = """
            The driver just received incoming text message(s) from "$senderName":
            $threadText

            Suggest 4 very short, natural, helpful quick-reply buttons (2 to 5 words each, max 26 characters) the driver can tap with one finger while driving.
            Make them specifically answer the message(s) above — vary the options (e.g. yes/affirmative, no/can't, quick follow-up, or ETA/driving reply).
            Return ONLY a JSON array of 4 short strings, e.g. ["Sure, grabbing it", "Almost home now", "Which brand?", "Call you soon"].
        """.trimIndent()

        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }
                ),
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.35)
                    put("maxOutputTokens", 96)
                },
            )
        }
        return postWithModelWaterfall(cleanKey, body, SMART_REPLY_MODEL_WATERFALL).map { (_, rawText) ->
            parseStringListLenient(rawText)
                .map { it.replace("\n", " ").trim().take(32) }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(GlassConstants.MAX_SMART_REPLIES)
        }
    }

    fun processCarVoiceCommand(
        apiKey: String,
        pcm16Le: ByteArray,
        installedAppNames: List<String>,
        sampleRate: Int = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
        channels: Int = GlassConstants.DEFAULT_MIC_CHANNELS,
    ): Result<GlassVoiceCommandResult> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return Result.failure(IllegalStateException("Gemini API key missing"))
        if (pcm16Le.size < 1_600) {
            return Result.success(
                GlassVoiceCommandResult(
                    transcript = "",
                    action = GlassVoiceAction.SPEAK_ONLY,
                    target = "",
                    spokenReply = "",
                )
            )
        }

        val encoded = AudioCompressor.encodeForGeminiUpload(pcm16Le, sampleRate, channels)
        val audioB64 = Base64.encodeToString(encoded.bytes, Base64.NO_WRAP)
        val appHint = installedAppNames.take(45).joinToString(", ")
        val prompt = """
            You are Glass, a calm, concise automotive voice assistant inside a car display with live Google Search access.
            Listen to the driver's spoken request and return ONLY a single raw JSON object (no markdown fences, no extra prose) matching:
            {
              "transcript": "what the driver said",
              "action": "NAVIGATE | PLAY_MEDIA | MEDIA_CONTROL | CALL | LAYOUT | OPEN_APP | SPEAK_ONLY",
              "target": "string argument for action",
              "spokenReply": "concise 1-2 sentence response safe to hear while driving"
            }

            Action rules:
            - NAVIGATE: target = destination or place name (e.g. "Costco", "nearest gas station", "123 Main St")
            - PLAY_MEDIA: target = song, artist, playlist, or podcast query to play
            - MEDIA_CONTROL: target = one of "play", "pause", "next", "previous"
            - CALL: target = contact name or phone number
            - LAYOUT: target = one of "full", "split", "stacked", "swap", "float_pip", "close_pip"
            - OPEN_APP: target = exact app name from installed apps when user asks to open an app
            - SPEAK_ONLY: general questions, live weather, store hours, sports scores, news, facts, math, jokes, conversation. Use Google Search when current/live info is needed. Keep spokenReply brief (<= 45 words), natural, and plain text (no markdown, no asterisks, no citations, no URLs).
            If only silence/noise is heard, set transcript="" and spokenReply="".

            Installed apps on phone: $appHint
        """.trimIndent()

        val body = buildAudioRequestJson(
            prompt = prompt,
            audioMimeType = encoded.mimeType,
            audioBase64 = audioB64,
            maxTokens = 448,
            expectJsonMime = false,
            enableGoogleSearch = true,
        )
        var rawResult = postWithModelWaterfall(cleanKey, body, ASSISTANT_MODEL_WATERFALL)
        // Bulletproof fallback: if AAC upload failed across models, retry once with standard WAV
        if (rawResult.isFailure && encoded.mimeType != "audio/wav") {
            val wavB64 = Base64.encodeToString(buildWavBytes(pcm16Le, sampleRate, channels), Base64.NO_WRAP)
            val wavBody = buildAudioRequestJson(
                prompt = prompt,
                audioMimeType = "audio/wav",
                audioBase64 = wavB64,
                maxTokens = 448,
                expectJsonMime = false,
                enableGoogleSearch = false,
            )
            rawResult = postWithModelWaterfall(cleanKey, wavBody, ASSISTANT_MODEL_WATERFALL)
        }
        return rawResult.map { (_, rawText) ->
            val json = parseJsonLenient(rawText)
            if (json == null) {
                GlassVoiceCommandResult(
                    transcript = "",
                    action = GlassVoiceAction.SPEAK_ONLY,
                    target = "",
                    spokenReply = rawText.trim().take(240),
                )
            } else {
                val actionName = json.optString("action", "SPEAK_ONLY").trim().uppercase(Locale.US)
                val action = GlassVoiceAction.entries.firstOrNull { it.name == actionName }
                    ?: GlassVoiceAction.SPEAK_ONLY
                GlassVoiceCommandResult(
                    transcript = json.optString("transcript", "").trim(),
                    action = action,
                    target = json.optString("target", "").trim(),
                    spokenReply = json.optString("spokenReply", "").trim(),
                )
            }
        }
    }

    /**
     * Zero-API-key offline Car OS intent parser for basic hands-free driving commands.
     */
    fun parseLocalCommand(transcript: String): GlassVoiceCommandResult {
        val raw = transcript.trim()
        val lower = raw.lowercase(Locale.US)

        return when {
            lower.startsWith("navigate to ") || lower.startsWith("directions to ") || lower.startsWith("take me to ") -> {
                val dest = raw.substringAfter(" to ", "").trim()
                GlassVoiceCommandResult(raw, GlassVoiceAction.NAVIGATE, dest, "Navigating to $dest")
            }
            lower == "pause" || lower == "pause music" || lower == "stop music" -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.MEDIA_CONTROL, "pause", "Paused")
            }
            lower == "play" || lower == "resume" || lower == "resume music" -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.MEDIA_CONTROL, "play", "Resuming")
            }
            lower.contains("next song") || lower.contains("next track") || lower == "skip" -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.MEDIA_CONTROL, "next", "Skipping track")
            }
            lower.contains("previous song") || lower.contains("previous track") || lower == "go back a song" -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.MEDIA_CONTROL, "previous", "Previous track")
            }
            lower.startsWith("play ") -> {
                val query = raw.removePrefix("play ").removePrefix("Play ").trim()
                GlassVoiceCommandResult(raw, GlassVoiceAction.PLAY_MEDIA, query, "Playing $query")
            }
            lower.startsWith("call ") -> {
                val who = raw.substringAfter(" ").trim()
                GlassVoiceCommandResult(raw, GlassVoiceAction.CALL, who, "Calling $who")
            }
            lower.contains("split screen") || lower.contains("side by side") -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.LAYOUT, "split", "Switching to split screen")
            }
            lower.contains("top bottom") || lower.contains("stacked") -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.LAYOUT, "stacked", "Switching to stacked view")
            }
            lower.contains("full screen") || lower.contains("fullscreen") -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.LAYOUT, "full", "Expanding to full screen")
            }
            lower.contains("swap") -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.LAYOUT, "swap", "Swapping windows")
            }
            lower.contains("close pip") || lower.contains("close video") -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.LAYOUT, "close_pip", "Closing floating video")
            }
            lower.contains("float") || lower.contains("picture in picture") -> {
                GlassVoiceCommandResult(raw, GlassVoiceAction.LAYOUT, "float_pip", "Floating video")
            }
            lower.startsWith("open ") || lower.startsWith("launch ") -> {
                val app = raw.substringAfter(" ").trim()
                GlassVoiceCommandResult(raw, GlassVoiceAction.OPEN_APP, app, "Opening $app")
            }
            else -> {
                GlassVoiceCommandResult(
                    transcript = raw,
                    action = GlassVoiceAction.SPEAK_ONLY,
                    target = "",
                    spokenReply = "Add a Gemini API key in Glass Companion for full AI answers.",
                )
            }
        }
    }

    private fun buildAudioRequestJson(
        prompt: String,
        audioMimeType: String,
        audioBase64: String,
        maxTokens: Int,
        expectJsonMime: Boolean,
        enableGoogleSearch: Boolean,
    ): JSONObject {
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().apply {
                        put("mime_type", audioMimeType)
                        put("data", audioBase64)
                    },
                )
            )
        }
        return JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", parts)
                    }
                ),
            )
            if (enableGoogleSearch) {
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            }
            put(
                "generationConfig",
                JSONObject().apply {
                    if (expectJsonMime) {
                        put("responseMimeType", "application/json")
                    }
                    put("temperature", 0.2)
                    put("maxOutputTokens", maxTokens)
                },
            )
        }
    }

    /**
     * Stamps the model-appropriate zero/minimal thinking config so Gemini NEVER wastes 2–6s
     * generating hidden reasoning tokens on voice transcription, commands, or smart replies.
     */
    private fun prepareRequestForModel(baseBody: JSONObject, model: String): JSONObject {
        val body = JSONObject(baseBody.toString())
        val genCfg = body.optJSONObject("generationConfig") ?: JSONObject().also {
            body.put("generationConfig", it)
        }
        val useThinkingLevel = model.startsWith("gemini-3") || model.startsWith("gemini-4")
        genCfg.put(
            "thinkingConfig",
            if (useThinkingLevel) {
                JSONObject().put("thinkingLevel", "minimal")
            } else {
                JSONObject().put("thinkingBudget", 0)
            },
        )
        return body
    }

    private fun postWithModelWaterfall(
        apiKey: String,
        requestBody: JSONObject,
        waterfall: List<String>,
    ): Result<Pair<String, String>> {
        var lastError: Throwable? = null
        val now = System.currentTimeMillis()
        for (model in orderedCandidates(waterfall)) {
            var activeBody = prepareRequestForModel(requestBody, model)
            if (activeBody.has("tools") && (searchToolCooldownUntilMs[model] ?: 0L) > now) {
                activeBody = JSONObject(activeBody.toString()).apply { remove("tools") }
            }

            var attempt = postGenerateContent(model, apiKey, activeBody)
            if (attempt.isSuccess) {
                markModelHealthy(model)
                return Result.success(model to attempt.getOrThrow())
            }
            var err = attempt.exceptionOrNull()
            lastError = err
            val msg = err?.message.orEmpty()
            // Auth failure (bad key) won't succeed on another model — stop immediately
            if (msg.contains("API_KEY_INVALID", ignoreCase = true) ||
                msg.contains("API key not valid", ignoreCase = true)
            ) {
                return Result.failure(err ?: IllegalStateException("Invalid API key"))
            }

            // If google_search grounding fails with inline audio or free-tier quota (HTTP 400/429/etc.),
            // ALWAYS retry the same model cleanly without tools so voice commands never break!
            if (activeBody.has("tools")) {
                val noTools = JSONObject(activeBody.toString()).apply { remove("tools") }
                attempt = postGenerateContent(model, apiKey, noTools)
                if (attempt.isSuccess) {
                    searchToolCooldownUntilMs[model] = System.currentTimeMillis() + SEARCH_COOLDOWN_MS
                    markModelHealthy(model)
                    Log.i(TAG, "Model $model succeeded without google_search tool (cooling down search tool)")
                    return Result.success(model to attempt.getOrThrow())
                }
                activeBody = noTools
                err = attempt.exceptionOrNull()
                lastError = err
            }

            // If a model rejects the chosen thinking field, switch to the alternate zero-thinking syntax first!
            val errMsg2 = err?.message.orEmpty()
            if (errMsg2.contains("thinking", ignoreCase = true)) {
                val alt = JSONObject(activeBody.toString())
                val genCfg = alt.optJSONObject("generationConfig")
                val hadLevel = genCfg?.optJSONObject("thinkingConfig")?.has("thinkingLevel") == true
                genCfg?.put(
                    "thinkingConfig",
                    if (hadLevel) JSONObject().put("thinkingBudget", 0) else JSONObject().put("thinkingLevel", "minimal"),
                )
                val altAttempt = postGenerateContent(model, apiKey, alt)
                if (altAttempt.isSuccess) {
                    markModelHealthy(model)
                    return Result.success(model to altAttempt.getOrThrow())
                }
                // Final fallback only if neither thinkingConfig syntax is accepted by this model
                val stripped = JSONObject(activeBody.toString()).apply {
                    optJSONObject("generationConfig")?.remove("thinkingConfig")
                }
                val strippedAttempt = postGenerateContent(model, apiKey, stripped)
                if (strippedAttempt.isSuccess) {
                    markModelHealthy(model)
                    return Result.success(model to strippedAttempt.getOrThrow())
                }
                lastError = strippedAttempt.exceptionOrNull()
            }

            markModelUnhealthy(model)
            Log.i(TAG, "Model $model unavailable/throttled (${lastError?.message}); trying next model…")
        }
        return Result.failure(lastError ?: IllegalStateException("All Gemini models unavailable"))
    }

    private fun postGenerateContent(
        model: String,
        apiKey: String,
        requestBody: JSONObject,
    ): Result<String> {
        var conn: HttpURLConnection? = null
        val endpoint = "$BASE_URL/$model:generateContent"
        var keepAliveHealthy = false
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            val bytes = requestBody.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            // Draining & closing inputStream without conn.disconnect() preserves TLS Keep-Alive pooling!
            keepAliveHealthy = true

            if (code !in 200..299) {
                val errMsg = runCatching {
                    JSONObject(responseText).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty().ifBlank { "HTTP $code" }
                Log.w(TAG, "Gemini API error ($model, HTTP $code): $errMsg")
                return Result.failure(IllegalStateException(errMsg))
            }

            val root = JSONObject(responseText)
            val candidates = root.optJSONArray("candidates")
            val content = candidates?.optJSONObject(0)?.optJSONObject("content")
            val parts = content?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val partObj = parts.optJSONObject(i) ?: continue
                    // Skip thought parts if any model emits them
                    if (partObj.optBoolean("thought", false)) continue
                    val textPart = partObj.optString("text").orEmpty()
                    if (textPart.isNotEmpty()) sb.append(textPart)
                }
            }
            Result.success(sb.toString().trim())
        } catch (e: Exception) {
            Log.w(TAG, "Gemini request failed ($model): ${e.message}")
            Result.failure(e)
        } finally {
            if (!keepAliveHealthy) {
                conn?.disconnect()
            }
        }
    }

    private fun postStreamGenerateAudio(
        model: String,
        apiKey: String,
        requestBody: JSONObject,
        cancelledFlag: AtomicBoolean,
        onConnectionOpen: (HttpURLConnection?) -> Unit,
        onPcmChunk: (pcm16Le: ByteArray, sampleRate: Int, channels: Int, modelUsed: String) -> Unit,
    ): Result<Unit> {
        var conn: HttpURLConnection? = null
        val endpoint = "$BASE_URL/$model:streamGenerateContent?alt=sse"
        var emittedAnyAudio = false
        var keepAliveHealthy = false
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = TTS_READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            onConnectionOpen(conn)

            val bytes = requestBody.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errText = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                keepAliveHealthy = true
                val errMsg = runCatching {
                    JSONObject(errText).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty().ifBlank { "HTTP $code" }
                Log.w(TAG, "Gemini TTS stream error ($model, HTTP $code): $errMsg")
                return Result.failure(IllegalStateException(errMsg))
            }

            fun processSsePayload(jsonStr: String) {
                val trimmed = jsonStr.trim()
                if (trimmed.isEmpty() || trimmed == "[DONE]") return
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return
                val parts = root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: return
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
                    val b64 = inline.optString("data", "")
                    if (b64.isBlank()) continue
                    val mime = inline.optString("mimeType", inline.optString("mime_type", ""))
                    val decoded = Base64.decode(b64, Base64.DEFAULT)
                    if (decoded.size < 4) continue
                    val parsed = decodeAudioPayloadToPcm(decoded, mime, model)
                    if (parsed.pcm16Le.isNotEmpty()) {
                        emittedAnyAudio = true
                        onPcmChunk(parsed.pcm16Le, parsed.sampleRate, parsed.channels, model)
                    }
                }
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val dataBuf = StringBuilder()
                while (!cancelledFlag.get()) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:")) {
                        val payload = line.substring(5).trimStart()
                        if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                        dataBuf.append(payload)
                        // Fast path: single-line complete JSON object emits immediately with zero extra wait!
                        if (payload.startsWith("{") && payload.endsWith("}")) {
                            processSsePayload(dataBuf.toString())
                            dataBuf.setLength(0)
                        }
                    } else if (line.isBlank() && dataBuf.isNotEmpty()) {
                        processSsePayload(dataBuf.toString())
                        dataBuf.setLength(0)
                    }
                }
                if (!cancelledFlag.get() && dataBuf.isNotEmpty()) {
                    processSsePayload(dataBuf.toString())
                }
            }
            keepAliveHealthy = !cancelledFlag.get()

            if (emittedAnyAudio) {
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("No inline audio streamed by $model"))
            }
        } catch (e: Exception) {
            if (emittedAnyAudio && cancelledFlag.get()) {
                Result.success(Unit)
            } else {
                Log.w(TAG, "Gemini TTS stream failed ($model): ${e.message}")
                Result.failure(e)
            }
        } finally {
            onConnectionOpen(null)
            if (!keepAliveHealthy) {
                conn?.disconnect()
            }
        }
    }

    /**
     * Handles both RIFF WAV containers (`audio/wav`) and raw Linear PCM (`audio/L16;codec=pcm;rate=24000`)
     * so playback speed & channel count are always exact.
     */
    private fun decodeAudioPayloadToPcm(
        rawBytes: ByteArray,
        mimeType: String,
        modelUsed: String,
    ): SynthesizedAudio {
        // Check for RIFF/WAVE container header
        if (rawBytes.size >= 44 &&
            rawBytes[0] == 'R'.code.toByte() &&
            rawBytes[1] == 'I'.code.toByte() &&
            rawBytes[2] == 'F'.code.toByte() &&
            rawBytes[3] == 'F'.code.toByte() &&
            rawBytes[8] == 'W'.code.toByte() &&
            rawBytes[9] == 'A'.code.toByte() &&
            rawBytes[10] == 'V'.code.toByte() &&
            rawBytes[11] == 'E'.code.toByte()
        ) {
            var channels = 1
            var sampleRate = 24_000
            var offset = 12
            while (offset + 8 <= rawBytes.size) {
                val chunkId = String(rawBytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = readIntLe(rawBytes, offset + 4).coerceAtLeast(0)
                val dataStart = offset + 8
                if (chunkId == "fmt " && dataStart + 16 <= rawBytes.size) {
                    channels = readShortLe(rawBytes, dataStart + 2).coerceIn(1, 2)
                    sampleRate = readIntLe(rawBytes, dataStart + 4).coerceIn(8_000, 96_000)
                } else if (chunkId == "data" && dataStart <= rawBytes.size) {
                    val dataEnd = (dataStart + chunkSize).coerceAtMost(rawBytes.size)
                    val evenLen = (dataEnd - dataStart) and 1.inv()
                    return SynthesizedAudio(
                        pcm16Le = rawBytes.copyOfRange(dataStart, dataStart + evenLen),
                        sampleRate = sampleRate,
                        channels = channels,
                        modelUsed = modelUsed,
                    )
                }
                offset = dataStart + chunkSize + (chunkSize and 1)
            }
        }

        // Raw Linear PCM (e.g. audio/L16;codec=pcm;rate=24000)
        val parsedRate = RATE_REGEX.find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.coerceIn(8_000, 96_000) ?: 24_000
        val evenLen = rawBytes.size and 1.inv()
        val pcm = if (evenLen == rawBytes.size) rawBytes else rawBytes.copyOf(evenLen)
        return SynthesizedAudio(
            pcm16Le = pcm,
            sampleRate = parsedRate,
            channels = 1,
            modelUsed = modelUsed,
        )
    }

    private fun readShortLe(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readIntLe(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun parseStringListLenient(raw: String): List<String> {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val array = runCatching { JSONArray(trimmed) }.getOrElse {
            val start = trimmed.indexOf('[')
            val end = trimmed.lastIndexOf(']')
            if (start >= 0 && end > start) {
                runCatching { JSONArray(trimmed.substring(start, end + 1)) }.getOrNull()
            } else {
                null
            }
        } ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optString(i, "").trim()
                if (item.isNotEmpty()) add(item)
            }
        }
    }

    private fun parseJsonLenient(raw: String): JSONObject? {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return runCatching { JSONObject(trimmed) }.getOrElse {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) {
                runCatching { JSONObject(trimmed.substring(start, end + 1)) }.getOrNull()
            } else {
                null
            }
        }
    }

    /**
     * Wraps headerless 16-bit signed little-endian PCM in a standard 44-byte RIFF WAV container.
     */
    fun buildWavBytes(
        pcm16Le: ByteArray,
        sampleRate: Int = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
        channels: Int = GlassConstants.DEFAULT_MIC_CHANNELS,
    ): ByteArray {
        val dataSize = pcm16Le.size
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val riffChunkSize = 36 + dataSize

        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLe(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeShortLe(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        writeAscii("RIFF")
        writeIntLe(riffChunkSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLe(16) // PCM fmt subchunk size
        writeShortLe(1) // PCM format tag
        writeShortLe(channels)
        writeIntLe(sampleRate)
        writeIntLe(byteRate)
        writeShortLe(blockAlign)
        writeShortLe(16) // bits per sample
        writeAscii("data")
        writeIntLe(dataSize)
        out.write(pcm16Le)
        return out.toByteArray()
    }
}
