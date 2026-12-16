package app.glass.sender.data

import android.content.Context
import app.glass.protocol.GlassConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DisplayMode(val title: String, val subtitle: String) {
    CAR_DISPLAY(
        title = "Car Display",
        subtitle = "Native 768×820 screen via Shizuku",
    ),
    PHONE_MIRROR(
        title = "Phone Mirror",
        subtitle = "Mirrors your phone's active screen",
    ),
}

enum class AssistantEngineMode(val title: String, val subtitle: String) {
    NATIVE_GEMINI(
        title = "Native Gemini (Recommended)",
        subtitle = "Maps Gemini while navigating · Phone Gemini everywhere else",
    ),
    GLASS_AI(
        title = "Glass AI (Car Mic Fallback)",
        subtitle = "Uses head unit Wi-Fi mic + Gemini API (for no Bluetooth / buried phone)",
    ),
}

data class SenderSettings(
    val displayMode: DisplayMode = DisplayMode.CAR_DISPLAY,
    val autoStartOnConnect: Boolean = false,
    val autoDashBlackout: Boolean = true,
    val physicalScreenOff: Boolean = false,
    val wifiAudioEnabled: Boolean = true,
    val carDisplayDpi: Int = GlassConstants.DEFAULT_CAR_DISPLAY_DPI,
    val pinnedPackages: List<String> = emptyList(),
    val hasCustomizedPins: Boolean = false,
    val geminiApiKey: String = "",
    val geminiVoiceName: String = "Kore",
    val useGeminiTts: Boolean = true,
    val autoOpenMapsOnStart: Boolean = true,
    val mapsFreeDriveDefault: Boolean = true,
    val ytmTabletStackedLayout: Boolean = true,
    val assistantEngineMode: AssistantEngineMode = AssistantEngineMode.NATIVE_GEMINI,
    val aiSmartRepliesEnabled: Boolean = true,
)

class SenderPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<SenderSettings> = _settings.asStateFlow()

    fun setDisplayMode(mode: DisplayMode) {
        prefs.edit().putString(KEY_DISPLAY_MODE, mode.name).apply()
        _settings.value = _settings.value.copy(displayMode = mode)
    }

    fun setAutoStartOnConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply()
        _settings.value = _settings.value.copy(autoStartOnConnect = enabled)
    }

    fun setAutoDashBlackout(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_BLACKOUT, enabled).apply()
        _settings.value = _settings.value.copy(autoDashBlackout = enabled)
    }

    fun setPhysicalScreenOff(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PHYSICAL_SCREEN_OFF, enabled).apply()
        _settings.value = _settings.value.copy(physicalScreenOff = enabled)
    }

    fun setWifiAudioEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_AUDIO, enabled).apply()
        _settings.value = _settings.value.copy(wifiAudioEnabled = enabled)
    }

    fun setCarDisplayDpi(dpi: Int) {
        val clamped = dpi.coerceIn(140, 320)
        prefs.edit().putInt(KEY_CAR_DPI, clamped).apply()
        _settings.value = _settings.value.copy(carDisplayDpi = clamped)
    }

    fun setPinnedPackages(packages: List<String>) {
        val unique = packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        prefs.edit()
            .putString(KEY_PINNED_PACKAGES, unique.joinToString(","))
            .putBoolean(KEY_HAS_CUSTOM_PINS, true)
            .apply()
        _settings.value = _settings.value.copy(
            pinnedPackages = unique,
            hasCustomizedPins = true,
        )
    }

    fun togglePinnedPackage(packageName: String, currentEffectivePins: List<String>) {
        val updated = if (packageName in currentEffectivePins) {
            currentEffectivePins.filterNot { it == packageName }
        } else {
            currentEffectivePins + packageName
        }
        setPinnedPackages(updated)
    }

    fun setGeminiApiKey(apiKey: String) {
        val cleaned = apiKey.trim()
        prefs.edit().putString(KEY_GEMINI_API_KEY, cleaned).apply()
        _settings.value = _settings.value.copy(geminiApiKey = cleaned)
    }

    fun setGeminiVoiceName(voiceName: String) {
        val cleaned = voiceName.trim().ifEmpty { "Kore" }
        prefs.edit().putString(KEY_GEMINI_VOICE_NAME, cleaned).apply()
        _settings.value = _settings.value.copy(geminiVoiceName = cleaned)
    }

    fun setUseGeminiTts(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_GEMINI_TTS, enabled).apply()
        _settings.value = _settings.value.copy(useGeminiTts = enabled)
    }

    fun setAutoOpenMapsOnStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_OPEN_MAPS, enabled).apply()
        _settings.value = _settings.value.copy(autoOpenMapsOnStart = enabled)
    }

    fun setMapsFreeDriveDefault(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MAPS_FREE_DRIVE, enabled).apply()
        _settings.value = _settings.value.copy(mapsFreeDriveDefault = enabled)
    }

    fun setYtmTabletStackedLayout(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_YTM_TABLET_STACKED, enabled).apply()
        _settings.value = _settings.value.copy(ytmTabletStackedLayout = enabled)
    }

    fun setAssistantEngineMode(mode: AssistantEngineMode) {
        prefs.edit().putString(KEY_ASSISTANT_ENGINE_MODE, mode.name).apply()
        _settings.value = _settings.value.copy(assistantEngineMode = mode)
    }

    fun setAiSmartRepliesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AI_SMART_REPLIES, enabled).apply()
        _settings.value = _settings.value.copy(aiSmartRepliesEnabled = enabled)
    }

    private fun load(): SenderSettings {
        val modeName = prefs.getString(KEY_DISPLAY_MODE, DisplayMode.CAR_DISPLAY.name)
        val mode = DisplayMode.entries.firstOrNull { it.name == modeName } ?: DisplayMode.CAR_DISPLAY
        val assistModeName = prefs.getString(KEY_ASSISTANT_ENGINE_MODE, AssistantEngineMode.NATIVE_GEMINI.name)
        val assistMode = AssistantEngineMode.entries.firstOrNull { it.name == assistModeName }
            ?: AssistantEngineMode.NATIVE_GEMINI
        val rawPins = prefs.getString(KEY_PINNED_PACKAGES, "").orEmpty()
        val pins = rawPins.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return SenderSettings(
            displayMode = mode,
            autoStartOnConnect = prefs.getBoolean(KEY_AUTO_START, false),
            autoDashBlackout = prefs.getBoolean(KEY_AUTO_BLACKOUT, true),
            physicalScreenOff = prefs.getBoolean(KEY_PHYSICAL_SCREEN_OFF, false),
            wifiAudioEnabled = prefs.getBoolean(KEY_WIFI_AUDIO, true),
            carDisplayDpi = prefs.getInt(KEY_CAR_DPI, GlassConstants.DEFAULT_CAR_DISPLAY_DPI),
            pinnedPackages = pins,
            hasCustomizedPins = prefs.getBoolean(KEY_HAS_CUSTOM_PINS, false),
            geminiApiKey = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty().trim(),
            geminiVoiceName = prefs.getString(KEY_GEMINI_VOICE_NAME, "Kore").orEmpty().trim().ifEmpty { "Kore" },
            useGeminiTts = prefs.getBoolean(KEY_USE_GEMINI_TTS, true),
            autoOpenMapsOnStart = prefs.getBoolean(KEY_AUTO_OPEN_MAPS, true),
            mapsFreeDriveDefault = prefs.getBoolean(KEY_MAPS_FREE_DRIVE, true),
            ytmTabletStackedLayout = prefs.getBoolean(KEY_YTM_TABLET_STACKED, true),
            assistantEngineMode = assistMode,
            aiSmartRepliesEnabled = prefs.getBoolean(KEY_AI_SMART_REPLIES, true),
        )
    }

    companion object {
        private const val PREFS_NAME = "glass_sender_prefs"
        private const val KEY_DISPLAY_MODE = "display_mode"
        private const val KEY_AUTO_START = "auto_start_on_connect"
        private const val KEY_AUTO_BLACKOUT = "auto_dash_blackout"
        private const val KEY_PHYSICAL_SCREEN_OFF = "physical_screen_off"
        private const val KEY_WIFI_AUDIO = "wifi_audio_enabled"
        private const val KEY_CAR_DPI = "car_display_dpi"
        private const val KEY_PINNED_PACKAGES = "pinned_packages"
        private const val KEY_HAS_CUSTOM_PINS = "has_customized_pins"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_VOICE_NAME = "gemini_voice_name"
        private const val KEY_USE_GEMINI_TTS = "use_gemini_tts"
        private const val KEY_AUTO_OPEN_MAPS = "auto_open_maps_on_start"
        private const val KEY_MAPS_FREE_DRIVE = "maps_free_drive_default"
        private const val KEY_YTM_TABLET_STACKED = "ytm_tablet_stacked_layout"
        private const val KEY_ASSISTANT_ENGINE_MODE = "assistant_engine_mode"
        private const val KEY_AI_SMART_REPLIES = "ai_smart_replies_enabled"
    }
}
