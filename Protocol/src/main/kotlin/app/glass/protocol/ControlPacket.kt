package app.glass.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

enum class ControlPacketType(val wireId: Byte) {
    HELLO(0x01),
    TOUCH_EVENT(0x10),
    NAV_ACTION(0x11),
    MEDIA_COMMAND(0x12),
    TRIGGER_ASSISTANT(0x13),
    LAUNCH_APP(0x14),
    NOTIFICATION_ACTION(0x15),
    CANCEL_ASSISTANT(0x16),
    VOICE_SESSION_CONTROL(0x17),
    PIP_COMMAND(0x18),
    SPEAK_TEXT(0x19),
    REQUEST_KEYFRAME(0x20),
    SESSION_CONFIG(0x21),
    LAYOUT_CONFIG(0x22),
    SWAP_PANES(0x23),
    VOICE_CONFIG(0x24),
    HEARTBEAT_PING(0x30),
    HEARTBEAT_PONG(0x31),
    SENDER_STATUS(0x40),
    MEDIA_STATE(0x41),
    DOCK_APPS(0x42),
    CAR_NOTIFICATION(0x43),
    CAR_NOTIFICATION_DISMISS(0x44),
    ASSISTANT_STATE(0x45),
    VOICE_TRANSCRIPT(0x46),
    PIP_STATE(0x47),
    SPEAK_STATE(0x48),
    NAVIGATION_STATE(0x49),
    PHONE_STATUS(0x4A),
    OPEN_RECEIVER_SETTINGS(0x4B);

    companion object {
        fun fromWireId(id: Byte): ControlPacketType =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown control packet type: 0x${(id.toInt() and 0xFF).toString(16)}")
    }
}

enum class PeerRole(val wireId: Byte) {
    SENDER(0x01),
    RECEIVER(0x02);

    companion object {
        fun fromWireId(id: Byte): PeerRole =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown peer role: $id")
    }
}

enum class TouchAction(val wireId: Byte) {
    DOWN(0x00),
    MOVE(0x01),
    UP(0x02),
    CANCEL(0x03);

    companion object {
        fun fromWireId(id: Byte): TouchAction =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown touch action: $id")
    }
}

enum class NavAction(val wireId: Byte) {
    BACK(0x00),
    HOME(0x01),
    RECENTS(0x02);

    companion object {
        fun fromWireId(id: Byte): NavAction =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown nav action: $id")
    }
}

enum class MediaAction(val wireId: Byte) {
    PLAY_PAUSE(0x00),
    NEXT(0x01),
    PREVIOUS(0x02),
    PLAY(0x03),
    PAUSE(0x04);

    companion object {
        fun fromWireId(id: Byte): MediaAction =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown media action: $id")
    }
}

enum class TargetPane(val wireId: Byte) {
    ACTIVE(0x00),
    PRIMARY(0x01),
    SECONDARY(0x02),
    HOME_PRIMARY(0x03),
    HOME_SECONDARY(0x04);

    companion object {
        fun fromWireId(id: Byte): TargetPane =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown target pane: $id")
    }
}

enum class NotificationActionType(val wireId: Byte) {
    DISMISS(0x00),
    REPLY(0x01),
    OPEN_IN_SPLIT(0x02);

    companion object {
        fun fromWireId(id: Byte): NotificationActionType =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown notification action type: $id")
    }
}

enum class AssistantPhase(val wireId: Byte) {
    IDLE(0x00),
    LISTENING(0x01),
    THINKING(0x02),
    SPEAKING(0x03);

    val isActive: Boolean get() = this != IDLE

    companion object {
        fun fromWireId(id: Byte): AssistantPhase =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown assistant phase: $id")
    }
}

enum class VoiceSessionMode(val wireId: Byte) {
    ASSISTANT(0x01),
    NOTIFICATION_REPLY(0x02);

    companion object {
        fun fromWireId(id: Byte): VoiceSessionMode =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown voice session mode: $id")
    }
}

enum class VoiceTranscriptError(val wireId: Byte) {
    NONE(0x00),
    NO_MATCH(0x01),
    UNAVAILABLE(0x02);

    companion object {
        fun fromWireId(id: Byte): VoiceTranscriptError =
            entries.firstOrNull { it.wireId == id } ?: UNAVAILABLE
    }
}

enum class VoicePauseMode(
    val wireId: Byte,
    val label: String,
    val subtitle: String,
) {
    FAST(0x00, "Fast", "1.2s pause · quick commands"),
    NATURAL(0x01, "Natural", "2.2s pause · full sentences"),
    MANUAL(0x02, "Manual", "Tap Mic / Done when finished");

    companion object {
        fun fromWireId(id: Byte): VoicePauseMode =
            entries.firstOrNull { it.wireId == id } ?: NATURAL
    }
}

enum class PipCorner(val wireId: Byte, val label: String) {
    TOP_LEFT(0x00, "Top Left"),
    TOP_RIGHT(0x01, "Top Right"),
    BOTTOM_LEFT(0x02, "Bottom Left"),
    BOTTOM_RIGHT(0x03, "Bottom Right");

    val isTop: Boolean get() = this == TOP_LEFT || this == TOP_RIGHT
    val isRight: Boolean get() = this == TOP_RIGHT || this == BOTTOM_RIGHT

    companion object {
        fun fromWireId(id: Byte): PipCorner =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown PiP corner: $id")
    }
}

enum class PipAction(val wireId: Byte) {
    FLOAT_ACTIVE_PANE(0x00),
    FLOAT_PRIMARY(0x01),
    FLOAT_SECONDARY(0x02),
    SET_CORNER(0x03),
    DOCK_FULL(0x04),
    DOCK_PRIMARY(0x05),
    DOCK_SECONDARY(0x06),
    CLOSE(0x07);

    companion object {
        fun fromWireId(id: Byte): PipAction =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown PiP action: $id")
    }
}

enum class CarLayoutMode(
    val wireId: Byte,
    val displayName: String,
    val shortLabel: String,
    val isVerticalSplit: Boolean,
    val primaryFraction: Float,
) {
    FULL(0x00, "Full Screen", "Full", false, 1.0f),
    SPLIT_50_50(0x01, "Side-by-Side 50 / 50", "50/50", false, 0.50f),
    SPLIT_60_40(0x02, "Side-by-Side 60 / 40", "60/40", false, 0.60f),
    SPLIT_40_60(0x03, "Side-by-Side 40 / 60", "40/60", false, 0.40f),
    STACK_50_50(0x04, "Stacked 50 / 50", "Top 50/50", true, 0.50f),
    STACK_60_40(0x05, "Stacked 60 / 40", "Top 60/40", true, 0.60f),
    STACK_40_60(0x06, "Stacked 40 / 60", "Top 40/60", true, 0.40f);

    val isSplit: Boolean get() = this != FULL

    fun next(): CarLayoutMode = when (this) {
        FULL -> SPLIT_50_50
        SPLIT_50_50, SPLIT_60_40, SPLIT_40_60 -> STACK_50_50
        STACK_50_50, STACK_60_40, STACK_40_60 -> FULL
    }

    fun flipOrientation(): CarLayoutMode = when (this) {
        FULL -> SPLIT_50_50
        SPLIT_50_50 -> STACK_50_50
        SPLIT_60_40 -> STACK_60_40
        SPLIT_40_60 -> STACK_40_60
        STACK_50_50 -> SPLIT_50_50
        STACK_60_40 -> SPLIT_60_40
        STACK_40_60 -> SPLIT_40_60
    }

    fun withPrimaryRatio(ratioPercent: Int): CarLayoutMode = when {
        isVerticalSplit && ratioPercent >= 55 -> STACK_60_40
        isVerticalSplit && ratioPercent <= 45 -> STACK_40_60
        isVerticalSplit -> STACK_50_50
        ratioPercent >= 55 -> SPLIT_60_40
        ratioPercent <= 45 -> SPLIT_40_60
        else -> SPLIT_50_50
    }

    companion object {
        fun fromWireId(id: Byte): CarLayoutMode =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown car layout mode: $id")
    }
}

enum class StreamState(val wireId: Byte) {
    IDLE(0x00),
    STREAMING(0x01),
    PAUSED_NO_PROJECTION(0x02);

    companion object {
        fun fromWireId(id: Byte): StreamState =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown stream state: $id")
    }
}

data class DockAppEntry(
    val packageName: String,
    val label: String,
    val iconBytes: ByteArray = ByteArray(0),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DockAppEntry) return false
        return packageName == other.packageName &&
            label == other.label &&
            iconBytes.contentEquals(other.iconBytes)
    }

    override fun hashCode(): Int {
        var result = packageName.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + iconBytes.contentHashCode()
        return result
    }
}

sealed class ControlPacket {
    abstract val packetType: ControlPacketType

    data class Hello(
        val protocolVersion: Byte = GlassConstants.PROTOCOL_VERSION,
        val role: PeerRole,
        val deviceName: String,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.HELLO
    }

    data class TouchEvent(
        val action: TouchAction,
        val pointerId: Int = 0,
        val xNorm: Float,
        val yNorm: Float,
        val eventOffsetMs: Int = 0,
        val flags: Byte = 0,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.TOUCH_EVENT

        init {
            if (!xNorm.isFinite() || !yNorm.isFinite()) {
                throw ProtocolException("Touch coordinates must be finite: ($xNorm, $yNorm)")
            }
            if (xNorm < 0f || xNorm > 1f || yNorm < 0f || yNorm > 1f) {
                throw ProtocolException("Touch coordinates must be normalized in [0, 1]: ($xNorm, $yNorm)")
            }
            if (eventOffsetMs < 0) {
                throw ProtocolException("Touch eventOffsetMs must be non-negative: $eventOffsetMs")
            }
        }
    }

    data class NavCommand(
        val action: NavAction,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.NAV_ACTION
    }

    data class MediaCommand(
        val action: MediaAction,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.MEDIA_COMMAND
    }

    data object TriggerAssistant : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.TRIGGER_ASSISTANT
    }

    data class LaunchApp(
        val targetPane: TargetPane,
        val packageName: String = "",
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.LAUNCH_APP
    }

    data class NotificationAction(
        val notificationKey: String,
        val action: NotificationActionType,
        val replyText: String = "",
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.NOTIFICATION_ACTION
    }

    data object CancelAssistant : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.CANCEL_ASSISTANT
    }

    data class VoiceSessionControl(
        val mode: VoiceSessionMode,
        val active: Boolean,
        val targetKey: String = "",
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.VOICE_SESSION_CONTROL
    }

    data class PipCommand(
        val action: PipAction,
        val corner: PipCorner = PipCorner.BOTTOM_LEFT,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.PIP_COMMAND
    }

    data object RequestKeyframe : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.REQUEST_KEYFRAME
    }

    data class SessionConfig(
        val maxWidth: Int,
        val maxHeight: Int,
        val targetFps: Int,
        val bitrateBps: Int,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.SESSION_CONFIG

        init {
            if (maxWidth < 2 || maxHeight < 2) {
                throw ProtocolException("Invalid SessionConfig dimensions: ${maxWidth}x$maxHeight")
            }
            if (targetFps !in 1..120) {
                throw ProtocolException("Invalid SessionConfig targetFps: $targetFps")
            }
            if (bitrateBps <= 0) {
                throw ProtocolException("Invalid SessionConfig bitrateBps: $bitrateBps")
            }
        }
    }

    data class LayoutConfig(
        val layoutMode: CarLayoutMode,
        val viewportWidth: Int,
        val viewportHeight: Int,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.LAYOUT_CONFIG

        init {
            if (viewportWidth < 100 || viewportHeight < 100) {
                throw ProtocolException("Invalid LayoutConfig viewport: ${viewportWidth}x$viewportHeight")
            }
        }
    }

    data object SwapPanes : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.SWAP_PANES
    }

    /** Receiver -> Sender voice pause tolerance preference (Fast / Natural / Manual). */
    data class VoiceConfig(
        val pauseMode: VoicePauseMode = VoicePauseMode.NATURAL,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.VOICE_CONFIG
    }

    data class HeartbeatPing(
        val timestampMs: Long,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.HEARTBEAT_PING
    }

    data class HeartbeatPong(
        val echoedTimestampMs: Long,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.HEARTBEAT_PONG
    }

    data class SenderStatus(
        val streamState: StreamState,
        val accessibilityEnabled: Boolean,
        val lastTouchInjectOk: Boolean = true,
        val audioStreaming: Boolean = false,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.SENDER_STATUS
    }

    data class MediaState(
        val isPlaying: Boolean = false,
        val title: String = "",
        val artist: String = "",
        val packageName: String = "",
        val appLabel: String = "",
        val artworkBytes: ByteArray = ByteArray(0),
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.MEDIA_STATE

        val hasMedia: Boolean get() = title.isNotBlank() || packageName.isNotBlank()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MediaState) return false
            return isPlaying == other.isPlaying &&
                title == other.title &&
                artist == other.artist &&
                packageName == other.packageName &&
                appLabel == other.appLabel &&
                artworkBytes.contentEquals(other.artworkBytes)
        }

        override fun hashCode(): Int {
            var result = isPlaying.hashCode()
            result = 31 * result + title.hashCode()
            result = 31 * result + artist.hashCode()
            result = 31 * result + packageName.hashCode()
            result = 31 * result + appLabel.hashCode()
            result = 31 * result + artworkBytes.contentHashCode()
            return result
        }
    }

    data class DockApps(
        val apps: List<DockAppEntry>,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.DOCK_APPS
    }

    data class CarNotification(
        val key: String,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val timestampMs: Long,
        val canReply: Boolean = false,
        val isMessaging: Boolean = false,
        val smartReplies: List<String> = emptyList(),
        val iconBytes: ByteArray = ByteArray(0),
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.CAR_NOTIFICATION

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CarNotification) return false
            return key == other.key &&
                packageName == other.packageName &&
                appLabel == other.appLabel &&
                title == other.title &&
                text == other.text &&
                timestampMs == other.timestampMs &&
                canReply == other.canReply &&
                isMessaging == other.isMessaging &&
                smartReplies == other.smartReplies &&
                iconBytes.contentEquals(other.iconBytes)
        }

        override fun hashCode(): Int {
            var result = key.hashCode()
            result = 31 * result + packageName.hashCode()
            result = 31 * result + appLabel.hashCode()
            result = 31 * result + title.hashCode()
            result = 31 * result + text.hashCode()
            result = 31 * result + timestampMs.hashCode()
            result = 31 * result + canReply.hashCode()
            result = 31 * result + isMessaging.hashCode()
            result = 31 * result + smartReplies.hashCode()
            result = 31 * result + iconBytes.contentHashCode()
            return result
        }
    }

    data class CarNotificationDismiss(
        val key: String,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.CAR_NOTIFICATION_DISMISS
    }

    data class AssistantState(
        val phase: AssistantPhase = AssistantPhase.IDLE,
        val subtitle: String = "",
        val carMicInjected: Boolean = false,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.ASSISTANT_STATE
    }

    data class VoiceTranscript(
        val targetKey: String,
        val text: String,
        val isFinal: Boolean,
        val error: VoiceTranscriptError = VoiceTranscriptError.NONE,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.VOICE_TRANSCRIPT
    }

    data class PipState(
        val active: Boolean = false,
        val corner: PipCorner = PipCorner.BOTTOM_LEFT,
        val packageName: String = "",
        val appLabel: String = "",
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.PIP_STATE
    }

    /**
     * Receiver -> Sender request to speak text using the phone's unified human voice
     * (Gemini 3.8 Flash TTS with neural TTS fallback) over Wi-Fi Audio (`USAGE_MEDIA`).
     * Passing empty `text` immediately stops any active speech.
     */
    data class SpeakText(
        val requestId: String,
        val text: String,
        val duckMedia: Boolean = true,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.SPEAK_TEXT
    }

    /**
     * Sender -> Receiver lifecycle callback for [SpeakText] so the head unit knows
     * exactly when natural read-aloud / reply readback starts and finishes.
     */
    data class SpeakState(
        val requestId: String = "",
        val speaking: Boolean = false,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.SPEAK_STATE
    }

    /**
     * Sender -> Receiver live turn-by-turn navigation guidance extracted from Google Maps / Waze
     * ongoing navigation notifications so the Car Taskbar center pill shows live next-turn
     * directions whenever Maps is navigating in the background.
     */
    data class NavigationState(
        val active: Boolean = false,
        val inBackground: Boolean = false,
        val packageName: String = "",
        val distance: String = "",
        val instruction: String = "",
        val etaSummary: String = "",
        val iconBytes: ByteArray = ByteArray(0),
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.NAVIGATION_STATE

        val shouldShowInPill: Boolean
            get() = active && inBackground &&
                (distance.isNotBlank() || instruction.isNotBlank() || etaSummary.isNotBlank())

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NavigationState) return false
            return active == other.active &&
                inBackground == other.inBackground &&
                packageName == other.packageName &&
                distance == other.distance &&
                instruction == other.instruction &&
                etaSummary == other.etaSummary &&
                iconBytes.contentEquals(other.iconBytes)
        }

        override fun hashCode(): Int {
            var result = active.hashCode()
            result = 31 * result + inBackground.hashCode()
            result = 31 * result + packageName.hashCode()
            result = 31 * result + distance.hashCode()
            result = 31 * result + instruction.hashCode()
            result = 31 * result + etaSummary.hashCode()
            result = 31 * result + iconBytes.contentHashCode()
            return result
        }
    }

    /**
     * Sender -> Receiver live phone battery state for the Car Top Status Bar.
     * [batteryPercent] is `-1` when unknown, or `0..100`.
     */
    data class PhoneStatus(
        val batteryPercent: Int = -1,
        val isCharging: Boolean = false,
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.PHONE_STATUS

        val hasBattery: Boolean get() = batteryPercent in 0..100
    }

    /**
     * Sender -> Receiver command requesting the Car Receiver to open its local Settings sheet
     * (triggered from the Settings button inside the Home Apps launcher).
     */
    data object OpenReceiverSettings : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.OPEN_RECEIVER_SETTINGS
    }
}

/**
 * Binary framing for the bidirectional Control TCP channel:
 * `[4B payloadLength][1B packetType][payload bytes]` (big-endian).
 */
object ControlFraming {
    private const val TOUCH_PAYLOAD_SIZE = 18
    private const val NAV_PAYLOAD_SIZE = 1
    private const val MEDIA_CMD_PAYLOAD_SIZE = 1
    private const val SESSION_CONFIG_PAYLOAD_SIZE = 16
    private const val LAYOUT_CONFIG_PAYLOAD_SIZE = 9
    private const val HEARTBEAT_PAYLOAD_SIZE = 8
    private const val SENDER_STATUS_PAYLOAD_SIZE = 2
    private const val FLAG_ACCESSIBILITY_ENABLED = 0x01
    private const val FLAG_LAST_TOUCH_INJECT_OK = 0x02
    private const val FLAG_AUDIO_STREAMING = 0x04
    private const val FLAG_MEDIA_PLAYING = 0x01
    private const val FLAG_NOTIF_CAN_REPLY = 0x01
    private const val FLAG_NOTIF_IS_MESSAGING = 0x02
    private const val FLAG_VOICE_SESSION_ACTIVE = 0x01
    private const val FLAG_ASSISTANT_CAR_MIC = 0x01
    private const val FLAG_TRANSCRIPT_FINAL = 0x01
    private const val FLAG_PIP_ACTIVE = 0x01
    private const val FLAG_SPEAK_DUCK_MEDIA = 0x01
    private const val FLAG_SPEAK_ACTIVE = 0x01
    private const val FLAG_NAV_ACTIVE = 0x01
    private const val FLAG_NAV_IN_BACKGROUND = 0x02
    private const val FLAG_PHONE_CHARGING = 0x01
    private const val PHONE_STATUS_PAYLOAD_SIZE = 2
    private const val PIP_COMMAND_PAYLOAD_SIZE = 2
    private const val VOICE_CONFIG_PAYLOAD_SIZE = 1

    fun write(output: DataOutputStream, packet: ControlPacket, flush: Boolean = true) {
        val payload = encodePayload(packet)
        if (payload.size > GlassConstants.MAX_CONTROL_PAYLOAD_BYTES) {
            throw ProtocolException(
                "Control payload length ${payload.size} exceeds max ${GlassConstants.MAX_CONTROL_PAYLOAD_BYTES}"
            )
        }
        output.writeInt(payload.size)
        output.writeByte(packet.packetType.wireId.toInt())
        if (payload.isNotEmpty()) {
            output.write(payload)
        }
        if (flush) {
            output.flush()
        }
    }

    fun read(input: DataInputStream): ControlPacket? {
        val firstByte = input.read()
        if (firstByte == -1) return null

        val remainingHeader = ByteArray(GlassConstants.CONTROL_HEADER_SIZE - 1)
        try {
            input.readFully(remainingHeader)
        } catch (e: EOFException) {
            throw ProtocolException("Truncated control packet header", e)
        }

        val headerBuf = ByteBuffer.allocate(GlassConstants.CONTROL_HEADER_SIZE).apply {
            put(firstByte.toByte())
            put(remainingHeader)
            flip()
        }

        val payloadLength = headerBuf.int
        if (payloadLength < 0 || payloadLength > GlassConstants.MAX_CONTROL_PAYLOAD_BYTES) {
            throw ProtocolException("Invalid control payload length: $payloadLength")
        }

        val packetType = ControlPacketType.fromWireId(headerBuf.get())
        val payload = ByteArray(payloadLength)
        if (payloadLength > 0) {
            try {
                input.readFully(payload)
            } catch (e: EOFException) {
                throw ProtocolException("Truncated control payload (expected $payloadLength bytes)", e)
            }
        }
        return decodePayload(packetType, payload)
    }

    fun encodeToBytes(packet: ControlPacket): ByteArray {
        val baos = ByteArrayOutputStream()
        write(DataOutputStream(baos), packet, flush = true)
        return baos.toByteArray()
    }

    fun decodeFromBytes(bytes: ByteArray): ControlPacket =
        read(DataInputStream(ByteArrayInputStream(bytes)))
            ?: throw ProtocolException("Empty byte array cannot be decoded as ControlPacket")

    private fun encodePayload(packet: ControlPacket): ByteArray = when (packet) {
        is ControlPacket.Hello -> {
            val nameBytes = truncateUtf8(packet.deviceName, GlassConstants.MAX_DEVICE_NAME_BYTES)
            ByteBuffer.allocate(4 + nameBytes.size).apply {
                put(packet.protocolVersion)
                put(packet.role.wireId)
                putShort(nameBytes.size.toShort())
                put(nameBytes)
            }.array()
        }

        is ControlPacket.TouchEvent -> ByteBuffer.allocate(TOUCH_PAYLOAD_SIZE).apply {
            put(packet.action.wireId)
            putInt(packet.pointerId)
            putFloat(packet.xNorm)
            putFloat(packet.yNorm)
            putInt(packet.eventOffsetMs)
            put(packet.flags)
        }.array()

        is ControlPacket.NavCommand -> byteArrayOf(packet.action.wireId)

        is ControlPacket.MediaCommand -> byteArrayOf(packet.action.wireId)

        ControlPacket.TriggerAssistant -> ByteArray(0)

        is ControlPacket.LaunchApp -> {
            val pkgBytes = truncateUtf8(packet.packageName, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            ByteBuffer.allocate(3 + pkgBytes.size).apply {
                put(packet.targetPane.wireId)
                putShort(pkgBytes.size.toShort())
                put(pkgBytes)
            }.array()
        }

        is ControlPacket.NotificationAction -> {
            val keyBytes = truncateUtf8(packet.notificationKey, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val replyBytes = truncateUtf8(packet.replyText, GlassConstants.MAX_NOTIFICATION_TEXT_BYTES)
            ByteBuffer.allocate(1 + 2 + keyBytes.size + 2 + replyBytes.size).apply {
                put(packet.action.wireId)
                putShort(keyBytes.size.toShort())
                put(keyBytes)
                putShort(replyBytes.size.toShort())
                put(replyBytes)
            }.array()
        }

        ControlPacket.CancelAssistant -> ByteArray(0)

        is ControlPacket.VoiceSessionControl -> {
            val keyBytes = truncateUtf8(packet.targetKey, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            ByteBuffer.allocate(4 + keyBytes.size).apply {
                put(packet.mode.wireId)
                put(if (packet.active) FLAG_VOICE_SESSION_ACTIVE.toByte() else 0)
                putShort(keyBytes.size.toShort())
                put(keyBytes)
            }.array()
        }

        is ControlPacket.PipCommand -> byteArrayOf(
            packet.action.wireId,
            packet.corner.wireId,
        )

        ControlPacket.RequestKeyframe -> ByteArray(0)

        is ControlPacket.SessionConfig -> ByteBuffer.allocate(SESSION_CONFIG_PAYLOAD_SIZE).apply {
            putInt(packet.maxWidth)
            putInt(packet.maxHeight)
            putInt(packet.targetFps)
            putInt(packet.bitrateBps)
        }.array()

        is ControlPacket.LayoutConfig -> ByteBuffer.allocate(LAYOUT_CONFIG_PAYLOAD_SIZE).apply {
            put(packet.layoutMode.wireId)
            putInt(packet.viewportWidth)
            putInt(packet.viewportHeight)
        }.array()

        ControlPacket.SwapPanes -> ByteArray(0)

        is ControlPacket.VoiceConfig -> byteArrayOf(packet.pauseMode.wireId)

        is ControlPacket.HeartbeatPing -> ByteBuffer.allocate(HEARTBEAT_PAYLOAD_SIZE).apply {
            putLong(packet.timestampMs)
        }.array()

        is ControlPacket.HeartbeatPong -> ByteBuffer.allocate(HEARTBEAT_PAYLOAD_SIZE).apply {
            putLong(packet.echoedTimestampMs)
        }.array()

        is ControlPacket.SenderStatus -> {
            var flags = 0
            if (packet.accessibilityEnabled) flags = flags or FLAG_ACCESSIBILITY_ENABLED
            if (packet.lastTouchInjectOk) flags = flags or FLAG_LAST_TOUCH_INJECT_OK
            if (packet.audioStreaming) flags = flags or FLAG_AUDIO_STREAMING
            byteArrayOf(
                packet.streamState.wireId,
                flags.toByte(),
            )
        }

        is ControlPacket.MediaState -> {
            val titleBytes = truncateUtf8(packet.title, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val artistBytes = truncateUtf8(packet.artist, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val pkgBytes = truncateUtf8(packet.packageName, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val labelBytes = truncateUtf8(packet.appLabel, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val artBytes = if (packet.artworkBytes.size <= GlassConstants.MAX_MEDIA_ARTWORK_BYTES) {
                packet.artworkBytes
            } else {
                ByteArray(0)
            }
            val totalSize = 1 + 2 + titleBytes.size + 2 + artistBytes.size +
                2 + pkgBytes.size + 2 + labelBytes.size + 4 + artBytes.size
            ByteBuffer.allocate(totalSize).apply {
                put(if (packet.isPlaying) FLAG_MEDIA_PLAYING.toByte() else 0)
                putShort(titleBytes.size.toShort())
                put(titleBytes)
                putShort(artistBytes.size.toShort())
                put(artistBytes)
                putShort(pkgBytes.size.toShort())
                put(pkgBytes)
                putShort(labelBytes.size.toShort())
                put(labelBytes)
                putInt(artBytes.size)
                put(artBytes)
            }.array()
        }

        is ControlPacket.DockApps -> {
            val capped = packet.apps.take(GlassConstants.MAX_DOCK_APPS)
            val baos = ByteArrayOutputStream()
            val out = DataOutputStream(baos)
            out.writeByte(capped.size)
            for (app in capped) {
                val pkgBytes = truncateUtf8(app.packageName, GlassConstants.MAX_MEDIA_TEXT_BYTES)
                val labelBytes = truncateUtf8(app.label, GlassConstants.MAX_DEVICE_NAME_BYTES)
                val iconBytes = if (app.iconBytes.size <= GlassConstants.MAX_DOCK_ICON_BYTES) {
                    app.iconBytes
                } else {
                    ByteArray(0)
                }
                out.writeShort(pkgBytes.size)
                out.write(pkgBytes)
                out.writeShort(labelBytes.size)
                out.write(labelBytes)
                out.writeInt(iconBytes.size)
                out.write(iconBytes)
            }
            out.flush()
            baos.toByteArray()
        }

        is ControlPacket.CarNotification -> {
            val baos = ByteArrayOutputStream()
            val out = DataOutputStream(baos)
            var flags = 0
            if (packet.canReply) flags = flags or FLAG_NOTIF_CAN_REPLY
            if (packet.isMessaging) flags = flags or FLAG_NOTIF_IS_MESSAGING
            out.writeByte(flags)
            out.writeLong(packet.timestampMs)
            val keyBytes = truncateUtf8(packet.key, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val pkgBytes = truncateUtf8(packet.packageName, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val labelBytes = truncateUtf8(packet.appLabel, GlassConstants.MAX_DEVICE_NAME_BYTES)
            val titleBytes = truncateUtf8(packet.title, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val textBytes = truncateUtf8(packet.text, GlassConstants.MAX_NOTIFICATION_TEXT_BYTES)
            out.writeShort(keyBytes.size)
            out.write(keyBytes)
            out.writeShort(pkgBytes.size)
            out.write(pkgBytes)
            out.writeShort(labelBytes.size)
            out.write(labelBytes)
            out.writeShort(titleBytes.size)
            out.write(titleBytes)
            out.writeShort(textBytes.size)
            out.write(textBytes)
            val cappedReplies = packet.smartReplies.take(GlassConstants.MAX_SMART_REPLIES)
            out.writeByte(cappedReplies.size)
            for (reply in cappedReplies) {
                val replyBytes = truncateUtf8(reply, GlassConstants.MAX_DEVICE_NAME_BYTES)
                out.writeShort(replyBytes.size)
                out.write(replyBytes)
            }
            val iconBytes = if (packet.iconBytes.size <= GlassConstants.MAX_NOTIFICATION_ICON_BYTES) {
                packet.iconBytes
            } else {
                ByteArray(0)
            }
            out.writeInt(iconBytes.size)
            out.write(iconBytes)
            out.flush()
            baos.toByteArray()
        }

        is ControlPacket.CarNotificationDismiss -> {
            val keyBytes = truncateUtf8(packet.key, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            ByteBuffer.allocate(2 + keyBytes.size).apply {
                putShort(keyBytes.size.toShort())
                put(keyBytes)
            }.array()
        }

        is ControlPacket.AssistantState -> {
            val subBytes = truncateUtf8(packet.subtitle, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            ByteBuffer.allocate(4 + subBytes.size).apply {
                put(packet.phase.wireId)
                put(if (packet.carMicInjected) FLAG_ASSISTANT_CAR_MIC.toByte() else 0)
                putShort(subBytes.size.toShort())
                put(subBytes)
            }.array()
        }

        is ControlPacket.VoiceTranscript -> {
            val keyBytes = truncateUtf8(packet.targetKey, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val textBytes = truncateUtf8(packet.text, GlassConstants.MAX_VOICE_TRANSCRIPT_BYTES)
            ByteBuffer.allocate(2 + 2 + keyBytes.size + 2 + textBytes.size).apply {
                put(if (packet.isFinal) FLAG_TRANSCRIPT_FINAL.toByte() else 0)
                put(packet.error.wireId)
                putShort(keyBytes.size.toShort())
                put(keyBytes)
                putShort(textBytes.size.toShort())
                put(textBytes)
            }.array()
        }

        is ControlPacket.PipState -> {
            val pkgBytes = truncateUtf8(packet.packageName, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val labelBytes = truncateUtf8(packet.appLabel, GlassConstants.MAX_DEVICE_NAME_BYTES)
            ByteBuffer.allocate(2 + 2 + pkgBytes.size + 2 + labelBytes.size).apply {
                put(if (packet.active) FLAG_PIP_ACTIVE.toByte() else 0)
                put(packet.corner.wireId)
                putShort(pkgBytes.size.toShort())
                put(pkgBytes)
                putShort(labelBytes.size.toShort())
                put(labelBytes)
            }.array()
        }

        is ControlPacket.SpeakText -> {
            val idBytes = truncateUtf8(packet.requestId, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val textBytes = truncateUtf8(packet.text, GlassConstants.MAX_NOTIFICATION_TEXT_BYTES)
            ByteBuffer.allocate(1 + 2 + idBytes.size + 2 + textBytes.size).apply {
                put(if (packet.duckMedia) FLAG_SPEAK_DUCK_MEDIA.toByte() else 0)
                putShort(idBytes.size.toShort())
                put(idBytes)
                putShort(textBytes.size.toShort())
                put(textBytes)
            }.array()
        }

        is ControlPacket.SpeakState -> {
            val idBytes = truncateUtf8(packet.requestId, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            ByteBuffer.allocate(1 + 2 + idBytes.size).apply {
                put(if (packet.speaking) FLAG_SPEAK_ACTIVE.toByte() else 0)
                putShort(idBytes.size.toShort())
                put(idBytes)
            }.array()
        }

        is ControlPacket.NavigationState -> {
            var flags = 0
            if (packet.active) flags = flags or FLAG_NAV_ACTIVE
            if (packet.inBackground) flags = flags or FLAG_NAV_IN_BACKGROUND
            val pkgBytes = truncateUtf8(packet.packageName, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val distBytes = truncateUtf8(packet.distance, GlassConstants.MAX_DEVICE_NAME_BYTES)
            val instrBytes = truncateUtf8(packet.instruction, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val etaBytes = truncateUtf8(packet.etaSummary, GlassConstants.MAX_MEDIA_TEXT_BYTES)
            val iconBytes = if (packet.iconBytes.size <= GlassConstants.MAX_NAV_ICON_BYTES) {
                packet.iconBytes
            } else {
                ByteArray(0)
            }
            val totalSize = 1 + 2 + pkgBytes.size + 2 + distBytes.size +
                2 + instrBytes.size + 2 + etaBytes.size + 4 + iconBytes.size
            ByteBuffer.allocate(totalSize).apply {
                put(flags.toByte())
                putShort(pkgBytes.size.toShort())
                put(pkgBytes)
                putShort(distBytes.size.toShort())
                put(distBytes)
                putShort(instrBytes.size.toShort())
                put(instrBytes)
                putShort(etaBytes.size.toShort())
                put(etaBytes)
                putInt(iconBytes.size)
                put(iconBytes)
            }.array()
        }

        is ControlPacket.PhoneStatus -> byteArrayOf(
            packet.batteryPercent.coerceIn(-1, 100).toByte(),
            if (packet.isCharging) FLAG_PHONE_CHARGING.toByte() else 0,
        )

        ControlPacket.OpenReceiverSettings -> ByteArray(0)
    }

    private fun decodePayload(type: ControlPacketType, payload: ByteArray): ControlPacket = when (type) {
        ControlPacketType.HELLO -> {
            if (payload.size < 4) {
                throw ProtocolException("HELLO payload too short: ${payload.size}")
            }
            val buf = ByteBuffer.wrap(payload)
            val version = buf.get()
            val role = PeerRole.fromWireId(buf.get())
            val nameLen = buf.short.toInt() and 0xFFFF
            if (nameLen > GlassConstants.MAX_DEVICE_NAME_BYTES || payload.size != 4 + nameLen) {
                throw ProtocolException("Invalid HELLO deviceName length: $nameLen (payload=${payload.size})")
            }
            val nameBytes = ByteArray(nameLen)
            buf.get(nameBytes)
            ControlPacket.Hello(
                protocolVersion = version,
                role = role,
                deviceName = String(nameBytes, StandardCharsets.UTF_8),
            )
        }

        ControlPacketType.TOUCH_EVENT -> {
            requireExactSize(type, payload, TOUCH_PAYLOAD_SIZE)
            val buf = ByteBuffer.wrap(payload)
            val action = TouchAction.fromWireId(buf.get())
            val pointerId = buf.int
            val xNorm = buf.float
            val yNorm = buf.float
            val eventOffsetMs = buf.int
            val flags = buf.get()
            ControlPacket.TouchEvent(action, pointerId, xNorm, yNorm, eventOffsetMs, flags)
        }

        ControlPacketType.NAV_ACTION -> {
            requireExactSize(type, payload, NAV_PAYLOAD_SIZE)
            ControlPacket.NavCommand(NavAction.fromWireId(payload[0]))
        }

        ControlPacketType.MEDIA_COMMAND -> {
            requireExactSize(type, payload, MEDIA_CMD_PAYLOAD_SIZE)
            ControlPacket.MediaCommand(MediaAction.fromWireId(payload[0]))
        }

        ControlPacketType.TRIGGER_ASSISTANT -> {
            requireExactSize(type, payload, 0)
            ControlPacket.TriggerAssistant
        }

        ControlPacketType.LAUNCH_APP -> {
            if (payload.size < 3) {
                throw ProtocolException("LAUNCH_APP payload too short: ${payload.size}")
            }
            val buf = ByteBuffer.wrap(payload)
            val targetPane = TargetPane.fromWireId(buf.get())
            val pkgLen = buf.short.toInt() and 0xFFFF
            if (pkgLen > GlassConstants.MAX_MEDIA_TEXT_BYTES || payload.size != 3 + pkgLen) {
                throw ProtocolException("Invalid LAUNCH_APP package length: $pkgLen")
            }
            val pkgBytes = ByteArray(pkgLen)
            buf.get(pkgBytes)
            ControlPacket.LaunchApp(
                targetPane = targetPane,
                packageName = String(pkgBytes, StandardCharsets.UTF_8),
            )
        }

        ControlPacketType.NOTIFICATION_ACTION -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 5) {
                throw ProtocolException("NOTIFICATION_ACTION payload too short: ${payload.size}")
            }
            val action = NotificationActionType.fromWireId(buf.get())
            val key = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "notificationKey")
            val replyText = readUtf8Short(buf, GlassConstants.MAX_NOTIFICATION_TEXT_BYTES, "replyText")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in NOTIFICATION_ACTION payload: ${buf.remaining()}")
            }
            ControlPacket.NotificationAction(
                notificationKey = key,
                action = action,
                replyText = replyText,
            )
        }

        ControlPacketType.CANCEL_ASSISTANT -> {
            requireExactSize(type, payload, 0)
            ControlPacket.CancelAssistant
        }

        ControlPacketType.VOICE_SESSION_CONTROL -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 4) {
                throw ProtocolException("VOICE_SESSION_CONTROL payload too short: ${payload.size}")
            }
            val mode = VoiceSessionMode.fromWireId(buf.get())
            val flags = buf.get().toInt() and 0xFF
            val targetKey = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "voice.targetKey")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in VOICE_SESSION_CONTROL payload: ${buf.remaining()}")
            }
            ControlPacket.VoiceSessionControl(
                mode = mode,
                active = (flags and FLAG_VOICE_SESSION_ACTIVE) != 0,
                targetKey = targetKey,
            )
        }

        ControlPacketType.PIP_COMMAND -> {
            requireExactSize(type, payload, PIP_COMMAND_PAYLOAD_SIZE)
            ControlPacket.PipCommand(
                action = PipAction.fromWireId(payload[0]),
                corner = PipCorner.fromWireId(payload[1]),
            )
        }

        ControlPacketType.REQUEST_KEYFRAME -> {
            requireExactSize(type, payload, 0)
            ControlPacket.RequestKeyframe
        }

        ControlPacketType.SESSION_CONFIG -> {
            requireExactSize(type, payload, SESSION_CONFIG_PAYLOAD_SIZE)
            val buf = ByteBuffer.wrap(payload)
            ControlPacket.SessionConfig(
                maxWidth = buf.int,
                maxHeight = buf.int,
                targetFps = buf.int,
                bitrateBps = buf.int,
            )
        }

        ControlPacketType.LAYOUT_CONFIG -> {
            requireExactSize(type, payload, LAYOUT_CONFIG_PAYLOAD_SIZE)
            val buf = ByteBuffer.wrap(payload)
            ControlPacket.LayoutConfig(
                layoutMode = CarLayoutMode.fromWireId(buf.get()),
                viewportWidth = buf.int,
                viewportHeight = buf.int,
            )
        }

        ControlPacketType.SWAP_PANES -> {
            requireExactSize(type, payload, 0)
            ControlPacket.SwapPanes
        }

        ControlPacketType.VOICE_CONFIG -> {
            requireExactSize(type, payload, VOICE_CONFIG_PAYLOAD_SIZE)
            ControlPacket.VoiceConfig(
                pauseMode = VoicePauseMode.fromWireId(payload[0]),
            )
        }

        ControlPacketType.HEARTBEAT_PING -> {
            requireExactSize(type, payload, HEARTBEAT_PAYLOAD_SIZE)
            ControlPacket.HeartbeatPing(ByteBuffer.wrap(payload).long)
        }

        ControlPacketType.HEARTBEAT_PONG -> {
            requireExactSize(type, payload, HEARTBEAT_PAYLOAD_SIZE)
            ControlPacket.HeartbeatPong(ByteBuffer.wrap(payload).long)
        }

        ControlPacketType.SENDER_STATUS -> {
            requireExactSize(type, payload, SENDER_STATUS_PAYLOAD_SIZE)
            val state = StreamState.fromWireId(payload[0])
            val flags = payload[1].toInt() and 0xFF
            ControlPacket.SenderStatus(
                streamState = state,
                accessibilityEnabled = (flags and FLAG_ACCESSIBILITY_ENABLED) != 0,
                lastTouchInjectOk = (flags and FLAG_LAST_TOUCH_INJECT_OK) != 0,
                audioStreaming = (flags and FLAG_AUDIO_STREAMING) != 0,
            )
        }

        ControlPacketType.MEDIA_STATE -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 13) {
                throw ProtocolException("MEDIA_STATE payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val title = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "title")
            val artist = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "artist")
            val pkg = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "packageName")
            val label = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "appLabel")
            if (buf.remaining() < 4) {
                throw ProtocolException("MEDIA_STATE missing artwork length")
            }
            val artLen = buf.int
            if (artLen < 0 || artLen > GlassConstants.MAX_MEDIA_ARTWORK_BYTES || buf.remaining() != artLen) {
                throw ProtocolException("Invalid MEDIA_STATE artwork length: $artLen")
            }
            val artBytes = ByteArray(artLen)
            if (artLen > 0) buf.get(artBytes)
            ControlPacket.MediaState(
                isPlaying = (flags and FLAG_MEDIA_PLAYING) != 0,
                title = title,
                artist = artist,
                packageName = pkg,
                appLabel = label,
                artworkBytes = artBytes,
            )
        }

        ControlPacketType.DOCK_APPS -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 1) {
                throw ProtocolException("DOCK_APPS payload empty")
            }
            val count = buf.get().toInt() and 0xFF
            if (count > GlassConstants.MAX_DOCK_APPS) {
                throw ProtocolException("Invalid DOCK_APPS count: $count")
            }
            val entries = ArrayList<DockAppEntry>(count)
            repeat(count) {
                val pkg = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "dock.packageName")
                val label = readUtf8Short(buf, GlassConstants.MAX_DEVICE_NAME_BYTES, "dock.label")
                if (buf.remaining() < 4) {
                    throw ProtocolException("DOCK_APPS missing icon length")
                }
                val iconLen = buf.int
                if (iconLen < 0 || iconLen > GlassConstants.MAX_DOCK_ICON_BYTES || buf.remaining() < iconLen) {
                    throw ProtocolException("Invalid DOCK_APPS icon length: $iconLen")
                }
                val iconBytes = ByteArray(iconLen)
                if (iconLen > 0) buf.get(iconBytes)
                entries.add(DockAppEntry(packageName = pkg, label = label, iconBytes = iconBytes))
            }
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in DOCK_APPS payload: ${buf.remaining()}")
            }
            ControlPacket.DockApps(entries)
        }

        ControlPacketType.CAR_NOTIFICATION -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 1 + 8 + 10 + 1 + 4) {
                throw ProtocolException("CAR_NOTIFICATION payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val timestampMs = buf.long
            val key = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "notif.key")
            val pkg = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "notif.packageName")
            val appLabel = readUtf8Short(buf, GlassConstants.MAX_DEVICE_NAME_BYTES, "notif.appLabel")
            val title = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "notif.title")
            val text = readUtf8Short(buf, GlassConstants.MAX_NOTIFICATION_TEXT_BYTES, "notif.text")
            if (buf.remaining() < 1) {
                throw ProtocolException("CAR_NOTIFICATION missing smart reply count")
            }
            val replyCount = buf.get().toInt() and 0xFF
            if (replyCount > GlassConstants.MAX_SMART_REPLIES) {
                throw ProtocolException("Invalid CAR_NOTIFICATION smart reply count: $replyCount")
            }
            val replies = ArrayList<String>(replyCount)
            repeat(replyCount) {
                replies.add(readUtf8Short(buf, GlassConstants.MAX_DEVICE_NAME_BYTES, "notif.reply"))
            }
            if (buf.remaining() < 4) {
                throw ProtocolException("CAR_NOTIFICATION missing icon length")
            }
            val iconLen = buf.int
            if (iconLen < 0 || iconLen > GlassConstants.MAX_NOTIFICATION_ICON_BYTES || buf.remaining() != iconLen) {
                throw ProtocolException("Invalid CAR_NOTIFICATION icon length: $iconLen")
            }
            val iconBytes = ByteArray(iconLen)
            if (iconLen > 0) buf.get(iconBytes)
            ControlPacket.CarNotification(
                key = key,
                packageName = pkg,
                appLabel = appLabel,
                title = title,
                text = text,
                timestampMs = timestampMs,
                canReply = (flags and FLAG_NOTIF_CAN_REPLY) != 0,
                isMessaging = (flags and FLAG_NOTIF_IS_MESSAGING) != 0,
                smartReplies = replies,
                iconBytes = iconBytes,
            )
        }

        ControlPacketType.CAR_NOTIFICATION_DISMISS -> {
            val buf = ByteBuffer.wrap(payload)
            val key = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "dismiss.key")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in CAR_NOTIFICATION_DISMISS payload: ${buf.remaining()}")
            }
            ControlPacket.CarNotificationDismiss(key = key)
        }

        ControlPacketType.ASSISTANT_STATE -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 4) {
                throw ProtocolException("ASSISTANT_STATE payload too short: ${payload.size}")
            }
            val phase = AssistantPhase.fromWireId(buf.get())
            val flags = buf.get().toInt() and 0xFF
            val subtitle = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "assistant.subtitle")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in ASSISTANT_STATE payload: ${buf.remaining()}")
            }
            ControlPacket.AssistantState(
                phase = phase,
                subtitle = subtitle,
                carMicInjected = (flags and FLAG_ASSISTANT_CAR_MIC) != 0,
            )
        }

        ControlPacketType.VOICE_TRANSCRIPT -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 6) {
                throw ProtocolException("VOICE_TRANSCRIPT payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val error = VoiceTranscriptError.fromWireId(buf.get())
            val targetKey = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "transcript.targetKey")
            val text = readUtf8Short(buf, GlassConstants.MAX_VOICE_TRANSCRIPT_BYTES, "transcript.text")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in VOICE_TRANSCRIPT payload: ${buf.remaining()}")
            }
            ControlPacket.VoiceTranscript(
                targetKey = targetKey,
                text = text,
                isFinal = (flags and FLAG_TRANSCRIPT_FINAL) != 0,
                error = error,
            )
        }

        ControlPacketType.PIP_STATE -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 6) {
                throw ProtocolException("PIP_STATE payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val corner = PipCorner.fromWireId(buf.get())
            val pkg = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "pip.packageName")
            val label = readUtf8Short(buf, GlassConstants.MAX_DEVICE_NAME_BYTES, "pip.appLabel")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in PIP_STATE payload: ${buf.remaining()}")
            }
            ControlPacket.PipState(
                active = (flags and FLAG_PIP_ACTIVE) != 0,
                corner = corner,
                packageName = pkg,
                appLabel = label,
            )
        }

        ControlPacketType.SPEAK_TEXT -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 5) {
                throw ProtocolException("SPEAK_TEXT payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val reqId = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "speak.requestId")
            val text = readUtf8Short(buf, GlassConstants.MAX_NOTIFICATION_TEXT_BYTES, "speak.text")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in SPEAK_TEXT payload: ${buf.remaining()}")
            }
            ControlPacket.SpeakText(
                requestId = reqId,
                text = text,
                duckMedia = (flags and FLAG_SPEAK_DUCK_MEDIA) != 0,
            )
        }

        ControlPacketType.SPEAK_STATE -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 3) {
                throw ProtocolException("SPEAK_STATE payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val reqId = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "speakState.requestId")
            if (buf.remaining() != 0) {
                throw ProtocolException("Trailing bytes in SPEAK_STATE payload: ${buf.remaining()}")
            }
            ControlPacket.SpeakState(
                requestId = reqId,
                speaking = (flags and FLAG_SPEAK_ACTIVE) != 0,
            )
        }

        ControlPacketType.NAVIGATION_STATE -> {
            val buf = ByteBuffer.wrap(payload)
            if (buf.remaining() < 13) {
                throw ProtocolException("NAVIGATION_STATE payload too short: ${payload.size}")
            }
            val flags = buf.get().toInt() and 0xFF
            val pkg = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "nav.packageName")
            val dist = readUtf8Short(buf, GlassConstants.MAX_DEVICE_NAME_BYTES, "nav.distance")
            val instr = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "nav.instruction")
            val eta = readUtf8Short(buf, GlassConstants.MAX_MEDIA_TEXT_BYTES, "nav.etaSummary")
            if (buf.remaining() < 4) {
                throw ProtocolException("NAVIGATION_STATE missing icon length")
            }
            val iconLen = buf.int
            if (iconLen < 0 || iconLen > GlassConstants.MAX_NAV_ICON_BYTES || buf.remaining() != iconLen) {
                throw ProtocolException("Invalid NAVIGATION_STATE icon length: $iconLen")
            }
            val iconBytes = ByteArray(iconLen)
            if (iconLen > 0) buf.get(iconBytes)
            ControlPacket.NavigationState(
                active = (flags and FLAG_NAV_ACTIVE) != 0,
                inBackground = (flags and FLAG_NAV_IN_BACKGROUND) != 0,
                packageName = pkg,
                distance = dist,
                instruction = instr,
                etaSummary = eta,
                iconBytes = iconBytes,
            )
        }

        ControlPacketType.PHONE_STATUS -> {
            requireExactSize(type, payload, PHONE_STATUS_PAYLOAD_SIZE)
            val batteryPercent = payload[0].toInt().coerceIn(-1, 100)
            val flags = payload[1].toInt() and 0xFF
            ControlPacket.PhoneStatus(
                batteryPercent = batteryPercent,
                isCharging = (flags and FLAG_PHONE_CHARGING) != 0,
            )
        }

        ControlPacketType.OPEN_RECEIVER_SETTINGS -> {
            requireExactSize(type, payload, 0)
            ControlPacket.OpenReceiverSettings
        }
    }

    private fun readUtf8Short(buf: ByteBuffer, maxBytes: Int, field: String): String {
        if (buf.remaining() < 2) {
            throw ProtocolException("Truncated length for $field")
        }
        val len = buf.short.toInt() and 0xFFFF
        if (len > maxBytes || buf.remaining() < len) {
            throw ProtocolException("Invalid $field length: $len (remaining=${buf.remaining()})")
        }
        val bytes = ByteArray(len)
        if (len > 0) buf.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun requireExactSize(type: ControlPacketType, payload: ByteArray, expected: Int) {
        if (payload.size != expected) {
            throw ProtocolException("Invalid $type payload length: ${payload.size} (expected $expected)")
        }
    }

    internal fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        val full = text.toByteArray(StandardCharsets.UTF_8)
        if (full.size <= maxBytes) return full
        var end = maxBytes
        while (end > 0 && (full[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return full.copyOf(end)
    }
}
