package app.glass.receiver.data

import android.content.Context
import android.view.KeyEvent
import app.glass.protocol.CarLayoutMode
import app.glass.protocol.QualityPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TaskbarPosition(
    val displayName: String,
    val subtitle: String,
) {
    BOTTOM(
        displayName = "Bottom Taskbar",
        subtitle = "Coolwalk-style bottom dock with wide Now Playing widget",
    ),
    LEFT(
        displayName = "Left Dock",
        subtitle = "CarPlay-style driver-side dock (clear of right-edge dead zone)",
    ),
    RIGHT(
        displayName = "Right Dock",
        subtitle = "Vertical dock anchored along the right edge",
    ),
}

data class ReceiverSettings(
    val autoConnect: Boolean = true,
    val showStatsHud: Boolean = false,
    val wifiAudioEnabled: Boolean = true,
    val qualityPreset: QualityPreset = QualityPreset.BALANCED,
    val taskbarPosition: TaskbarPosition = TaskbarPosition.BOTTOM,
    val carLayoutMode: CarLayoutMode = CarLayoutMode.FULL,
    val manualIp: String = "",
    val lastConnectedHost: String = "",
    // Steering Wheel Control (SWC) mappings
    val swcVoiceKeyCode: Int = KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    val swcPlayPauseKeyCode: Int = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    val swcForwardSkipKeys: Boolean = false,
    // Smart Automotive Notifications
    val showNotifications: Boolean = true,
    val notificationPrivacyMode: Boolean = false,
    val notificationDurationSec: Int = DEFAULT_NOTIFICATION_DURATION_SEC,
)

const val DEFAULT_NOTIFICATION_DURATION_SEC: Int = 18
const val NOTIFICATION_DURATION_STAY: Int = 0

fun swcKeyDisplayName(keyCode: Int): String = when (keyCode) {
    SWC_KEY_DISABLED -> "Disabled"
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "Fast Forward (90)"
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "Play / Pause (85)"
    KeyEvent.KEYCODE_MEDIA_PLAY -> "Media Play (126)"
    KeyEvent.KEYCODE_MEDIA_PAUSE -> "Media Pause (127)"
    KeyEvent.KEYCODE_MEDIA_NEXT -> "Next Track (87)"
    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "Previous Track (88)"
    KeyEvent.KEYCODE_MEDIA_REWIND -> "Rewind (89)"
    KeyEvent.KEYCODE_VOICE_ASSIST -> "Voice Assist (231)"
    KeyEvent.KEYCODE_SEARCH -> "Search / Voice (84)"
    KeyEvent.KEYCODE_HEADSETHOOK -> "Headset / Call (79)"
    else -> {
        val raw = KeyEvent.keyCodeToString(keyCode)
            .removePrefix("KEYCODE_")
            .replace('_', ' ')
            .lowercase()
            .replaceFirstChar { it.uppercase() }
        "$raw ($keyCode)"
    }
}

const val SWC_KEY_DISABLED: Int = -1

class ReceiverPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<ReceiverSettings> = _settings.asStateFlow()

    fun setAutoConnect(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
        _settings.value = _settings.value.copy(autoConnect = enabled)
    }

    fun setShowStatsHud(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_STATS_HUD, enabled).apply()
        _settings.value = _settings.value.copy(showStatsHud = enabled)
    }

    fun setWifiAudioEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_AUDIO, enabled).apply()
        _settings.value = _settings.value.copy(wifiAudioEnabled = enabled)
    }

    fun setQualityPreset(preset: QualityPreset) {
        prefs.edit().putString(KEY_QUALITY_PRESET, preset.name).apply()
        _settings.value = _settings.value.copy(qualityPreset = preset)
    }

    fun setTaskbarPosition(position: TaskbarPosition) {
        prefs.edit().putString(KEY_TASKBAR_POSITION, position.name).apply()
        _settings.value = _settings.value.copy(taskbarPosition = position)
    }

    fun setCarLayoutMode(mode: CarLayoutMode) {
        prefs.edit().putString(KEY_CAR_LAYOUT_MODE, mode.name).apply()
        _settings.value = _settings.value.copy(carLayoutMode = mode)
    }

    fun setManualIp(ip: String) {
        val cleaned = ip.trim()
        prefs.edit().putString(KEY_MANUAL_IP, cleaned).apply()
        _settings.value = _settings.value.copy(manualIp = cleaned)
    }

    fun setLastConnectedHost(host: String) {
        val cleaned = host.trim()
        if (cleaned.isEmpty() || cleaned == _settings.value.lastConnectedHost) return
        prefs.edit().putString(KEY_LAST_HOST, cleaned).apply()
        _settings.value = _settings.value.copy(lastConnectedHost = cleaned)
    }

    fun setSwcVoiceKeyCode(keyCode: Int) {
        prefs.edit().putInt(KEY_SWC_VOICE_KEY, keyCode).apply()
        _settings.value = _settings.value.copy(swcVoiceKeyCode = keyCode)
    }

    fun setSwcPlayPauseKeyCode(keyCode: Int) {
        prefs.edit().putInt(KEY_SWC_PLAY_PAUSE_KEY, keyCode).apply()
        _settings.value = _settings.value.copy(swcPlayPauseKeyCode = keyCode)
    }

    fun setSwcForwardSkipKeys(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SWC_FORWARD_SKIPS, enabled).apply()
        _settings.value = _settings.value.copy(swcForwardSkipKeys = enabled)
    }

    fun setShowNotifications(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_NOTIFICATIONS, enabled).apply()
        _settings.value = _settings.value.copy(showNotifications = enabled)
    }

    fun setNotificationPrivacyMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFICATION_PRIVACY, enabled).apply()
        _settings.value = _settings.value.copy(notificationPrivacyMode = enabled)
    }

    fun setNotificationDurationSec(seconds: Int) {
        val sanitized = if (seconds in ALLOWED_NOTIFICATION_DURATIONS) seconds else DEFAULT_NOTIFICATION_DURATION_SEC
        prefs.edit().putInt(KEY_NOTIFICATION_DURATION_SEC, sanitized).apply()
        _settings.value = _settings.value.copy(notificationDurationSec = sanitized)
    }

    private fun load(): ReceiverSettings {
        val presetName = prefs.getString(KEY_QUALITY_PRESET, QualityPreset.BALANCED.name)
        val preset = QualityPreset.entries.firstOrNull { it.name == presetName }
            ?: QualityPreset.BALANCED

        val posName = prefs.getString(KEY_TASKBAR_POSITION, TaskbarPosition.BOTTOM.name)
        val taskbarPosition = TaskbarPosition.entries.firstOrNull { it.name == posName }
            ?: TaskbarPosition.BOTTOM

        val layoutName = prefs.getString(KEY_CAR_LAYOUT_MODE, CarLayoutMode.FULL.name)
        val layoutMode = CarLayoutMode.entries.firstOrNull { it.name == layoutName }
            ?: CarLayoutMode.FULL

        return ReceiverSettings(
            autoConnect = prefs.getBoolean(KEY_AUTO_CONNECT, true),
            showStatsHud = prefs.getBoolean(KEY_SHOW_STATS_HUD, false),
            wifiAudioEnabled = prefs.getBoolean(KEY_WIFI_AUDIO, true),
            qualityPreset = preset,
            taskbarPosition = taskbarPosition,
            carLayoutMode = layoutMode,
            manualIp = prefs.getString(KEY_MANUAL_IP, "").orEmpty(),
            lastConnectedHost = prefs.getString(KEY_LAST_HOST, "").orEmpty(),
            swcVoiceKeyCode = prefs.getInt(KEY_SWC_VOICE_KEY, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD),
            swcPlayPauseKeyCode = prefs.getInt(KEY_SWC_PLAY_PAUSE_KEY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
            swcForwardSkipKeys = prefs.getBoolean(KEY_SWC_FORWARD_SKIPS, false),
            showNotifications = prefs.getBoolean(KEY_SHOW_NOTIFICATIONS, true),
            notificationPrivacyMode = prefs.getBoolean(KEY_NOTIFICATION_PRIVACY, false),
            notificationDurationSec = prefs.getInt(KEY_NOTIFICATION_DURATION_SEC, DEFAULT_NOTIFICATION_DURATION_SEC)
                .takeIf { it in ALLOWED_NOTIFICATION_DURATIONS }
                ?: DEFAULT_NOTIFICATION_DURATION_SEC,
        )
    }

    companion object {
        private val ALLOWED_NOTIFICATION_DURATIONS = setOf(12, 18, 25, NOTIFICATION_DURATION_STAY)
        private const val PREFS_NAME = "glass_receiver_prefs"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_SHOW_STATS_HUD = "show_stats_hud"
        private const val KEY_WIFI_AUDIO = "wifi_audio_enabled"
        private const val KEY_QUALITY_PRESET = "quality_preset"
        private const val KEY_TASKBAR_POSITION = "taskbar_position"
        private const val KEY_CAR_LAYOUT_MODE = "car_layout_mode"
        private const val KEY_MANUAL_IP = "manual_ip"
        private const val KEY_LAST_HOST = "last_connected_host"
        private const val KEY_SWC_VOICE_KEY = "swc_voice_key_code"
        private const val KEY_SWC_PLAY_PAUSE_KEY = "swc_play_pause_key_code"
        private const val KEY_SWC_FORWARD_SKIPS = "swc_forward_skip_keys"
        private const val KEY_SHOW_NOTIFICATIONS = "show_notifications"
        private const val KEY_NOTIFICATION_PRIVACY = "notification_privacy_mode"
        private const val KEY_NOTIFICATION_DURATION_SEC = "notification_duration_sec"
    }
}
