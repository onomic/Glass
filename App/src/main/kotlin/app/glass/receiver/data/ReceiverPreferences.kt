package app.glass.receiver.data

import android.content.Context
import app.glass.protocol.QualityPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ReceiverSettings(
    val autoConnect: Boolean = true,
    val showStatsHud: Boolean = false,
    val qualityPreset: QualityPreset = QualityPreset.BALANCED,
    val manualIp: String = "",
    val lastConnectedHost: String = "",
)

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

    fun setQualityPreset(preset: QualityPreset) {
        prefs.edit().putString(KEY_QUALITY_PRESET, preset.name).apply()
        _settings.value = _settings.value.copy(qualityPreset = preset)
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

    private fun load(): ReceiverSettings {
        val presetName = prefs.getString(KEY_QUALITY_PRESET, QualityPreset.BALANCED.name)
        val preset = QualityPreset.entries.firstOrNull { it.name == presetName }
            ?: QualityPreset.BALANCED
        return ReceiverSettings(
            autoConnect = prefs.getBoolean(KEY_AUTO_CONNECT, true),
            showStatsHud = prefs.getBoolean(KEY_SHOW_STATS_HUD, false),
            qualityPreset = preset,
            manualIp = prefs.getString(KEY_MANUAL_IP, "").orEmpty(),
            lastConnectedHost = prefs.getString(KEY_LAST_HOST, "").orEmpty(),
        )
    }

    companion object {
        private const val PREFS_NAME = "glass_receiver_prefs"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_SHOW_STATS_HUD = "show_stats_hud"
        private const val KEY_QUALITY_PRESET = "quality_preset"
        private const val KEY_MANUAL_IP = "manual_ip"
        private const val KEY_LAST_HOST = "last_connected_host"
    }
}
