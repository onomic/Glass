package app.glass.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer

enum class AudioCodec(val wireId: Byte) {
    PCM_16LE(0x01);

    companion object {
        fun fromWireId(id: Byte): AudioCodec =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown audio codec: 0x${(id.toInt() and 0xFF).toString(16)}")
    }
}

enum class AudioFrameType(val wireId: Byte) {
    AUDIO_CONFIG(0x01),
    AUDIO_FRAME(0x02),
    AUDIO_SILENCE(0x03);

    companion object {
        fun fromWireId(id: Byte): AudioFrameType =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown audio frame type: 0x${(id.toInt() and 0xFF).toString(16)}")
    }
}

data class AudioConfig(
    val sampleRate: Int = GlassConstants.DEFAULT_AUDIO_SAMPLE_RATE,
    val channels: Int = GlassConstants.DEFAULT_AUDIO_CHANNELS,
    val bitsPerSample: Int = GlassConstants.DEFAULT_AUDIO_BITS_PER_SAMPLE,
    val codec: AudioCodec = AudioCodec.PCM_16LE,
) {
    init {
        if (sampleRate !in 8_000..192_000) {
            throw ProtocolException("Invalid AudioConfig sampleRate: $sampleRate")
        }
        if (channels !in 1..2) {
            throw ProtocolException("Invalid AudioConfig channels: $channels")
        }
        if (bitsPerSample != 16) {
            throw ProtocolException("Unsupported AudioConfig bitsPerSample: $bitsPerSample")
        }
    }

    val bytesPerFrame: Int get() = channels * (bitsPerSample / 8)
    val bytesPerSecond: Int get() = sampleRate * bytesPerFrame
}

sealed class AudioPacket {
    abstract val frameType: AudioFrameType
    abstract val ptsUs: Long

    data class Config(
        val config: AudioConfig,
        override val ptsUs: Long = 0L,
    ) : AudioPacket() {
        override val frameType: AudioFrameType = AudioFrameType.AUDIO_CONFIG
    }

    data class Frame(
        override val ptsUs: Long,
        val data: ByteArray,
    ) : AudioPacket() {
        override val frameType: AudioFrameType = AudioFrameType.AUDIO_FRAME

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return ptsUs == other.ptsUs && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = 31 * ptsUs.hashCode() + data.contentHashCode()
    }

    /**
     * Discontinuous Transmission (DTX) silence marker sent during idle periods so the Wi-Fi link
     * uses <1 kbps when nothing is playing while keeping TCP liveness & instant zero-pop wakeups.
     */
    data class Silence(
        override val ptsUs: Long,
        val durationMs: Int = 200,
    ) : AudioPacket() {
        override val frameType: AudioFrameType = AudioFrameType.AUDIO_SILENCE
    }
}

/**
 * Binary framing for the unidirectional Audio TCP channel (port 52703):
 * `[4B payloadLength][1B frameType][8B ptsUs][payload bytes]` (big-endian).
 */
object AudioFraming {

    private const val SILENCE_PAYLOAD_SIZE = 4

    fun write(output: DataOutputStream, packet: AudioPacket, flush: Boolean = true) {
        val payload = when (packet) {
            is AudioPacket.Config -> encodeConfig(packet.config)
            is AudioPacket.Frame -> packet.data
            is AudioPacket.Silence -> ByteBuffer.allocate(SILENCE_PAYLOAD_SIZE).putInt(packet.durationMs).array()
        }
        if (payload.size > GlassConstants.MAX_AUDIO_PAYLOAD_BYTES) {
            throw ProtocolException(
                "Audio payload length ${payload.size} exceeds max ${GlassConstants.MAX_AUDIO_PAYLOAD_BYTES}"
            )
        }
        output.writeInt(payload.size)
        output.writeByte(packet.frameType.wireId.toInt())
        output.writeLong(packet.ptsUs)
        if (payload.isNotEmpty()) {
            output.write(payload)
        }
        if (flush) {
            output.flush()
        }
    }

    fun read(input: DataInputStream): AudioPacket? {
        val firstByte = input.read()
        if (firstByte == -1) return null

        val remainingHeader = ByteArray(GlassConstants.AUDIO_HEADER_SIZE - 1)
        try {
            input.readFully(remainingHeader)
        } catch (e: EOFException) {
            throw ProtocolException("Truncated audio packet header", e)
        }

        val headerBuf = ByteBuffer.allocate(GlassConstants.AUDIO_HEADER_SIZE).apply {
            put(firstByte.toByte())
            put(remainingHeader)
            flip()
        }

        val payloadLength = headerBuf.int
        if (payloadLength < 0 || payloadLength > GlassConstants.MAX_AUDIO_PAYLOAD_BYTES) {
            throw ProtocolException("Invalid audio payload length: $payloadLength")
        }

        val frameType = AudioFrameType.fromWireId(headerBuf.get())
        val ptsUs = headerBuf.long

        val payload = ByteArray(payloadLength)
        if (payloadLength > 0) {
            try {
                input.readFully(payload)
            } catch (e: EOFException) {
                throw ProtocolException("Truncated audio packet payload (expected $payloadLength bytes)", e)
            }
        }

        return when (frameType) {
            AudioFrameType.AUDIO_CONFIG -> AudioPacket.Config(decodeConfig(payload), ptsUs)
            AudioFrameType.AUDIO_FRAME -> AudioPacket.Frame(ptsUs, payload)
            AudioFrameType.AUDIO_SILENCE -> {
                if (payload.size != SILENCE_PAYLOAD_SIZE) {
                    throw ProtocolException("Invalid AUDIO_SILENCE payload length: ${payload.size}")
                }
                AudioPacket.Silence(ptsUs = ptsUs, durationMs = ByteBuffer.wrap(payload).int)
            }
        }
    }

    fun encodeToBytes(packet: AudioPacket): ByteArray {
        val baos = ByteArrayOutputStream()
        write(DataOutputStream(baos), packet, flush = true)
        return baos.toByteArray()
    }

    fun decodeFromBytes(bytes: ByteArray): AudioPacket =
        read(DataInputStream(ByteArrayInputStream(bytes)))
            ?: throw ProtocolException("Empty byte array cannot be decoded as AudioPacket")

    private fun encodeConfig(config: AudioConfig): ByteArray =
        ByteBuffer.allocate(GlassConstants.AUDIO_CONFIG_PAYLOAD_SIZE).apply {
            putInt(config.sampleRate)
            put(config.channels.toByte())
            put(config.bitsPerSample.toByte())
            put(config.codec.wireId)
            put(0)
            put(0)
            put(0)
        }.array()

    private fun decodeConfig(payload: ByteArray): AudioConfig {
        if (payload.size != GlassConstants.AUDIO_CONFIG_PAYLOAD_SIZE) {
            throw ProtocolException(
                "Invalid AUDIO_CONFIG payload length: ${payload.size} (expected ${GlassConstants.AUDIO_CONFIG_PAYLOAD_SIZE})"
            )
        }
        val buf = ByteBuffer.wrap(payload)
        val sampleRate = buf.int
        val channels = buf.get().toInt() and 0xFF
        val bitsPerSample = buf.get().toInt() and 0xFF
        val codec = AudioCodec.fromWireId(buf.get())
        return AudioConfig(
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            codec = codec,
        )
    }
}
