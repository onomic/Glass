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
    REQUEST_KEYFRAME(0x20),
    SESSION_CONFIG(0x21),
    LAYOUT_CONFIG(0x22),
    SWAP_PANES(0x23),
    HEARTBEAT_PING(0x30),
    HEARTBEAT_PONG(0x31),
    SENDER_STATUS(0x40);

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

enum class CarLayoutMode(
    val wireId: Byte,
    val displayName: String,
    val shortLabel: String,
) {
    FULL(0x00, "Full Screen", "Full"),
    SPLIT_50_50(0x01, "50 / 50 Split", "50/50"),
    SPLIT_60_40(0x02, "60 / 40 Split", "60/40");

    val isSplit: Boolean get() = this != FULL

    fun next(): CarLayoutMode = when (this) {
        FULL -> SPLIT_50_50
        SPLIT_50_50 -> SPLIT_60_40
        SPLIT_60_40 -> FULL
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
    ) : ControlPacket() {
        override val packetType: ControlPacketType = ControlPacketType.SENDER_STATUS
    }
}

/**
 * Binary framing for the bidirectional Control TCP channel:
 * `[4B payloadLength][1B packetType][payload bytes]` (big-endian).
 */
object ControlFraming {
    private const val TOUCH_PAYLOAD_SIZE = 18
    private const val NAV_PAYLOAD_SIZE = 1
    private const val SESSION_CONFIG_PAYLOAD_SIZE = 16
    private const val LAYOUT_CONFIG_PAYLOAD_SIZE = 9
    private const val HEARTBEAT_PAYLOAD_SIZE = 8
    private const val SENDER_STATUS_PAYLOAD_SIZE = 2
    private const val FLAG_ACCESSIBILITY_ENABLED = 0x01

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

        is ControlPacket.HeartbeatPing -> ByteBuffer.allocate(HEARTBEAT_PAYLOAD_SIZE).apply {
            putLong(packet.timestampMs)
        }.array()

        is ControlPacket.HeartbeatPong -> ByteBuffer.allocate(HEARTBEAT_PAYLOAD_SIZE).apply {
            putLong(packet.echoedTimestampMs)
        }.array()

        is ControlPacket.SenderStatus -> byteArrayOf(
            packet.streamState.wireId,
            if (packet.accessibilityEnabled) FLAG_ACCESSIBILITY_ENABLED.toByte() else 0,
        )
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
            )
        }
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
