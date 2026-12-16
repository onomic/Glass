package app.glass.protocol

object GlassConstants {
    const val PROTOCOL_VERSION: Byte = 1

    val DISCOVERY_MAGIC: ByteArray = byteArrayOf(
        'G'.code.toByte(),
        'L'.code.toByte(),
        'S'.code.toByte(),
        'S'.code.toByte(),
    )

    const val DEFAULT_DISCOVERY_PORT: Int = 52700
    const val DEFAULT_VIDEO_PORT: Int = 52701
    const val DEFAULT_CONTROL_PORT: Int = 52702
    const val DEFAULT_AUDIO_PORT: Int = 52703
    const val DEFAULT_MIC_PORT: Int = 52704

    const val VIDEO_HEADER_SIZE: Int = 13
    const val VIDEO_META_PAYLOAD_SIZE: Int = 14
    const val CONTROL_HEADER_SIZE: Int = 5
    const val AUDIO_HEADER_SIZE: Int = 13
    const val AUDIO_CONFIG_PAYLOAD_SIZE: Int = 10

    const val MAX_VIDEO_PAYLOAD_BYTES: Int = 8 * 1024 * 1024 // 8 MB safety cap
    const val MAX_CONTROL_PAYLOAD_BYTES: Int = 128 * 1024    // 128 KB cap (album art + dock icons + alerts)
    const val MAX_AUDIO_PAYLOAD_BYTES: Int = 128 * 1024      // 128 KB cap per PCM/encoded audio frame
    const val DEFAULT_AUDIO_SAMPLE_RATE: Int = 48_000
    const val DEFAULT_AUDIO_CHANNELS: Int = 2
    const val DEFAULT_AUDIO_BITS_PER_SAMPLE: Int = 16
    const val DEFAULT_MIC_SAMPLE_RATE: Int = 16_000
    const val DEFAULT_MIC_CHANNELS: Int = 1
    const val DEFAULT_MIC_BITS_PER_SAMPLE: Int = 16
    const val MAX_DISCOVERY_PACKET_BYTES: Int = 512
    const val MAX_DEVICE_NAME_BYTES: Int = 128
    const val MAX_MEDIA_TEXT_BYTES: Int = 256
    const val MAX_MEDIA_ARTWORK_BYTES: Int = 48 * 1024
    const val MAX_DOCK_APPS: Int = 4
    const val MAX_DOCK_ICON_BYTES: Int = 16 * 1024
    const val MAX_NOTIFICATION_TEXT_BYTES: Int = 2048
    const val MAX_NOTIFICATION_ICON_BYTES: Int = 24 * 1024
    const val MAX_NAV_ICON_BYTES: Int = 16 * 1024
    const val MAX_VOICE_TRANSCRIPT_BYTES: Int = 512
    const val MAX_SMART_REPLIES: Int = 4

    const val HEARTBEAT_INTERVAL_MS: Long = 2_000L
    const val HEARTBEAT_TIMEOUT_MS: Long = 9_000L
    const val TOUCH_MOVE_THROTTLE_MS: Long = 8L // ~120 Hz for fluid fling & scroll tracking

    const val DEFAULT_CAR_VIEWPORT_WIDTH: Int = 768
    const val DEFAULT_CAR_VIEWPORT_HEIGHT: Int = 820
    const val DEFAULT_CAR_DISPLAY_DPI: Int = 220
    const val DEFAULT_CAR_CARD_INSET_PX: Int = 8
    const val DEFAULT_SPLIT_GUTTER_PX: Int = 12
    const val DEFAULT_CARD_CORNER_RADIUS_PX: Int = 22
    const val PIP_DISPLAY_WIDTH: Int = 640
    const val PIP_DISPLAY_HEIGHT: Int = 360
    const val PIP_DISPLAY_DPI: Int = 160
    const val PIP_CORNER_RADIUS_PX: Int = 18
}

/**
 * Shared automotive video presets tuned for local phone hotspot bandwidth and the
 * FYT UIS7862 hardware H.264 decoder (max 768px width, even-aligned macroblock dimensions).
 */
enum class QualityPreset(
    val displayName: String,
    val subtitle: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val targetFps: Int,
    val bitrateBps: Int,
) {
    SMOOTH(
        displayName = "Smooth",
        subtitle = "540p · 30 fps · 4 Mbps · 2.4 GHz safe",
        maxWidth = 540,
        maxHeight = 960,
        targetFps = 30,
        bitrateBps = 4_000_000,
    ),
    BALANCED(
        displayName = "Balanced",
        subtitle = "768p · 30 fps · 9 Mbps · Recommended",
        maxWidth = 768,
        maxHeight = 1280,
        targetFps = 30,
        bitrateBps = 9_000_000,
    ),
    ULTRA_CRISP(
        displayName = "Ultra Crisp",
        subtitle = "768p · 30 fps · 14 Mbps · 5/6 GHz max detail",
        maxWidth = 768,
        maxHeight = 1440,
        targetFps = 30,
        bitrateBps = 14_000_000,
    ),
    SHARP(
        displayName = "Silky 60",
        subtitle = "768p · 60 fps · 16 Mbps · 5/6 GHz ultra fluid",
        maxWidth = 768,
        maxHeight = 1440,
        targetFps = 60,
        bitrateBps = 16_000_000,
    );

    fun toSessionConfig(): ControlPacket.SessionConfig = ControlPacket.SessionConfig(
        maxWidth = maxWidth,
        maxHeight = maxHeight,
        targetFps = targetFps,
        bitrateBps = bitrateBps,
    )
}
