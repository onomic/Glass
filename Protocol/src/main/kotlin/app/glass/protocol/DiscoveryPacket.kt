package app.glass.protocol

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

sealed class DiscoveryPacket {
    abstract val protocolVersion: Byte

    data class Probe(
        override val protocolVersion: Byte = GlassConstants.PROTOCOL_VERSION,
    ) : DiscoveryPacket()

    data class Announce(
        override val protocolVersion: Byte = GlassConstants.PROTOCOL_VERSION,
        val videoPort: Int = GlassConstants.DEFAULT_VIDEO_PORT,
        val controlPort: Int = GlassConstants.DEFAULT_CONTROL_PORT,
        val streamState: StreamState = StreamState.IDLE,
        val deviceName: String,
    ) : DiscoveryPacket() {
        init {
            if (videoPort !in 1..65535 || controlPort !in 1..65535) {
                throw ProtocolException("Invalid discovery ports: video=$videoPort control=$controlPort")
            }
        }
    }
}

/**
 * UDP discovery codec (port 52700):
 * - Probe:    `[4B "GLSS"][1B version][1B kind=1]`
 * - Announce: `[4B "GLSS"][1B version][1B kind=2][2B videoPort][2B controlPort][1B streamState][2B nameLen][UTF-8 name]`
 */
object DiscoveryCodec {
    private const val KIND_PROBE: Byte = 0x01
    private const val KIND_ANNOUNCE: Byte = 0x02
    private const val MIN_PACKET_SIZE = 6
    private const val ANNOUNCE_FIXED_SIZE = 13

    fun encode(packet: DiscoveryPacket): ByteArray = when (packet) {
        is DiscoveryPacket.Probe -> ByteBuffer.allocate(MIN_PACKET_SIZE).apply {
            put(GlassConstants.DISCOVERY_MAGIC)
            put(packet.protocolVersion)
            put(KIND_PROBE)
        }.array()

        is DiscoveryPacket.Announce -> {
            val nameBytes = ControlFraming.truncateUtf8(packet.deviceName, GlassConstants.MAX_DEVICE_NAME_BYTES)
            ByteBuffer.allocate(ANNOUNCE_FIXED_SIZE + nameBytes.size).apply {
                put(GlassConstants.DISCOVERY_MAGIC)
                put(packet.protocolVersion)
                put(KIND_ANNOUNCE)
                putShort(packet.videoPort.toShort())
                putShort(packet.controlPort.toShort())
                put(packet.streamState.wireId)
                putShort(nameBytes.size.toShort())
                put(nameBytes)
            }.array()
        }
    }

    fun decode(bytes: ByteArray, length: Int = bytes.size): DiscoveryPacket {
        if (length < MIN_PACKET_SIZE || length > bytes.size || length > GlassConstants.MAX_DISCOVERY_PACKET_BYTES) {
            throw ProtocolException("Invalid discovery datagram length: $length")
        }
        val magic = GlassConstants.DISCOVERY_MAGIC
        for (i in magic.indices) {
            if (bytes[i] != magic[i]) {
                throw ProtocolException("Invalid discovery magic header")
            }
        }
        val buf = ByteBuffer.wrap(bytes, 4, length - 4)
        val version = buf.get()
        val kind = buf.get()
        return when (kind) {
            KIND_PROBE -> {
                if (length != MIN_PACKET_SIZE) {
                    throw ProtocolException("Unexpected Probe length: $length")
                }
                DiscoveryPacket.Probe(protocolVersion = version)
            }

            KIND_ANNOUNCE -> {
                if (length < ANNOUNCE_FIXED_SIZE) {
                    throw ProtocolException("Announce packet too short: $length")
                }
                val videoPort = buf.short.toInt() and 0xFFFF
                val controlPort = buf.short.toInt() and 0xFFFF
                val streamState = StreamState.fromWireId(buf.get())
                val nameLen = buf.short.toInt() and 0xFFFF
                if (nameLen > GlassConstants.MAX_DEVICE_NAME_BYTES || length != ANNOUNCE_FIXED_SIZE + nameLen) {
                    throw ProtocolException("Invalid Announce deviceName length: $nameLen (packet=$length)")
                }
                val nameBytes = ByteArray(nameLen)
                buf.get(nameBytes)
                DiscoveryPacket.Announce(
                    protocolVersion = version,
                    videoPort = videoPort,
                    controlPort = controlPort,
                    streamState = streamState,
                    deviceName = String(nameBytes, StandardCharsets.UTF_8),
                )
            }

            else -> throw ProtocolException("Unknown discovery packet kind: $kind")
        }
    }
}
