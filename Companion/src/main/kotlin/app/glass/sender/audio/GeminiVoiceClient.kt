package app.glass.sender.audio

import android.util.Base64
import android.util.Log
import app.glass.protocol.GlassConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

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
 * Lightweight zero-dependency REST client for **Gemini 3.x Flash** native audio understanding
 * AND **Gemini 3.8 Flash TTS** natural human speech synthesis.
 *
 * Uses smart free-tier model waterfalls:
 * - Understanding / Transcription: `gemini-3.6-flash` → `gemini-3.5-flash-lite` → `gemini-flash-latest`
 * - Human Speech Synthesis (TTS): `gemini-3.8-flash-tts` → `gemini-3.8-flash-lite-tts` → `gemini-2.5-flash-preview-tts`
 *
 * Automatically falls back cleanly on `429 RESOURCE_EXHAUSTED` or model deprecation/unavailability.
 */
object GeminiVoiceClient {

    private const val TAG = "GlassGeminiVoice"
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    private val MODEL_WATERFALL = listOf(
        "gemini-3.6-flash",
        "gemini-3.5-flash-lite",
        "gemini-flash-latest",
        "gemini-flash-lite-latest",
    )
    private val TTS_MODEL_WATERFALL = listOf(
        "gemini-3.8-flash-tts",
        "gemini-3.8-flash-lite-tts",
        "gemini-2.5-flash-preview-tts",
    )
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 14_000
    private val RATE_REGEX = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE)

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
                    put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                },
            )
        }
        return postWithModelWaterfall(cleanKey, body).map { (model, _) ->
            "Connected · $model"
        }
    }

    /**
     * Synthesizes natural human speech PCM using Gemini Native TTS (`gemini-3.8-flash-tts` →
     * `gemini-3.8-flash-lite-tts` → `gemini-2.5-flash-preview-tts`), decoding both RIFF WAV
     * and raw 24 kHz Linear PCM (`audio/L16;codec=pcm;rate=24000`) transparently.
     */
    fun synthesizeSpeechPcm(
        apiKey: String,
        text: String,
        voiceName: String = GlassGeminiVoice.KORE.voiceName,
    ): Result<SynthesizedAudio> {
        val cleanKey = apiKey.trim()
        val cleanText = text.trim()
        if (cleanKey.isEmpty()) return Result.failure(IllegalStateException("Gemini API key missing"))
        if (cleanText.isEmpty()) return Result.failure(IllegalArgumentException("Text is empty"))

        val safeVoice = GlassGeminiVoice.fromName(voiceName).voiceName
        val styledPrompt = "Say the following in a warm, natural, calm voice: $cleanText"
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", styledPrompt)))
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
        for (model in TTS_MODEL_WATERFALL) {
            val attempt = postGenerateAudio(model, cleanKey, body)
            if (attempt.isSuccess) {
                return attempt
            }
            val err = attempt.exceptionOrNull()
            lastError = err
            val msg = err?.message.orEmpty()
            if (msg.contains("API_KEY_INVALID", ignoreCase = true) ||
                msg.contains("API key not valid", ignoreCase = true)
            ) {
                return Result.failure(err ?: IllegalStateException("Invalid API key"))
            }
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

        val wavB64 = Base64.encodeToString(buildWavBytes(pcm16Le, sampleRate, channels), Base64.NO_WRAP)
        val prompt = """
            Listen carefully to this short dictated text message recorded inside a car.
            Return ONLY JSON: {"transcript": "..."}.
            Use natural capitalization and punctuation. Do not add quotes or commentary.
            If only silence, road noise, or unintelligible audio is present, return {"transcript": ""}.
        """.trimIndent()

        val body = buildAudioRequestJson(prompt = prompt, wavBase64 = wavB64, maxTokens = 160)
        return postWithModelWaterfall(cleanKey, body).map { (_, rawText) ->
            val json = parseJsonLenient(rawText)
            json?.optString("transcript", "")?.trim().orEmpty()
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

        val wavB64 = Base64.encodeToString(buildWavBytes(pcm16Le, sampleRate, channels), Base64.NO_WRAP)
        val appHint = installedAppNames.take(45).joinToString(", ")
        val prompt = """
            You are Glass, a calm, concise automotive voice assistant inside a car display.
            Listen to the driver's spoken request and return ONLY valid JSON matching:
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
            - SPEAK_ONLY: general questions, facts, advice, math, jokes, conversation. Keep spokenReply brief (<= 35 words), friendly, and plain text (no markdown, no asterisks, no bullet lists).
            If only silence/noise is heard, set transcript="" and spokenReply="".

            Installed apps on phone: $appHint
        """.trimIndent()

        val body = buildAudioRequestJson(prompt = prompt, wavBase64 = wavB64, maxTokens = 260)
        return postWithModelWaterfall(cleanKey, body).map { (_, rawText) ->
            val json = parseJsonLenient(rawText)
            if (json == null) {
                GlassVoiceCommandResult(
                    transcript = "",
                    action = GlassVoiceAction.SPEAK_ONLY,
                    target = "",
                    spokenReply = rawText.trim().take(200),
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
        wavBase64: String,
        maxTokens: Int,
    ): JSONObject {
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().apply {
                        put("mime_type", "audio/wav")
                        put("data", wavBase64)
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
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.2)
                    put("maxOutputTokens", maxTokens)
                    put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                },
            )
        }
    }

    private fun postWithModelWaterfall(
        apiKey: String,
        requestBody: JSONObject,
    ): Result<Pair<String, String>> {
        var lastError: Throwable? = null
        for (model in MODEL_WATERFALL) {
            val attempt = postGenerateContent(model, apiKey, requestBody)
            if (attempt.isSuccess) {
                return Result.success(model to attempt.getOrThrow())
            }
            val err = attempt.exceptionOrNull()
            lastError = err
            val msg = err?.message.orEmpty()
            // Auth failure (bad key) won't succeed on another model — stop immediately
            if (msg.contains("API_KEY_INVALID", ignoreCase = true) ||
                msg.contains("API key not valid", ignoreCase = true)
            ) {
                return Result.failure(err ?: IllegalStateException("Invalid API key"))
            }
            // If a model rejects thinkingConfig specifically, retry same model once without thinkingConfig
            if (msg.contains("thinking", ignoreCase = true) && requestBody.optJSONObject("generationConfig")?.has("thinkingConfig") == true) {
                val stripped = JSONObject(requestBody.toString()).apply {
                    optJSONObject("generationConfig")?.remove("thinkingConfig")
                }
                val retry = postGenerateContent(model, apiKey, stripped)
                if (retry.isSuccess) {
                    return Result.success(model to retry.getOrThrow())
                }
                lastError = retry.exceptionOrNull()
            }
            Log.i(TAG, "Model $model unavailable/throttled ($msg); trying next free-tier model…")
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
            conn?.disconnect()
        }
    }

    private fun postGenerateAudio(
        model: String,
        apiKey: String,
        requestBody: JSONObject,
    ): Result<SynthesizedAudio> {
        var conn: HttpURLConnection? = null
        val endpoint = "$BASE_URL/$model:generateContent"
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

            if (code !in 200..299) {
                val errMsg = runCatching {
                    JSONObject(responseText).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty().ifBlank { "HTTP $code" }
                Log.w(TAG, "Gemini TTS error ($model, HTTP $code): $errMsg")
                return Result.failure(IllegalStateException(errMsg))
            }

            val root = JSONObject(responseText)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return Result.failure(IllegalStateException("TTS response missing audio parts"))

            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
                val b64 = inline.optString("data", "")
                if (b64.isBlank()) continue
                val mime = inline.optString("mimeType", inline.optString("mime_type", ""))
                val decoded = Base64.decode(b64, Base64.DEFAULT)
                if (decoded.size < 16) continue
                val parsed = decodeAudioPayloadToPcm(decoded, mime, model)
                if (parsed.pcm16Le.isNotEmpty()) {
                    return Result.success(parsed)
                }
            }
            Result.failure(IllegalStateException("No inline audio returned by $model"))
        } catch (e: Exception) {
            Log.w(TAG, "Gemini TTS request failed ($model): ${e.message}")
            Result.failure(e)
        } finally {
            conn?.disconnect()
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
