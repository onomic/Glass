package app.glass.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer

enum class VideoFrameType(val wireId: Byte) {
    CODEC_CONFIG(0x01),
    KEY_FRAME(0x02),
    DELTA_FRAME(0x03),
    VIDEO_META(0x04);

    companion object {
        fun fromWireId(id: Byte): VideoFrameType =
            entries.firstOrNull { it.wireId == id }
                ?: throw ProtocolException("Unknown video frame type: 0x${(id.toInt() and 0xFF).toString(16)}")
    }
}

data class VideoMeta(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int = 0,
    val flags: Int = 0,
) {
    init {
        if (width <= 0 || height <= 0) {
            throw ProtocolException("VideoMeta dimensions must be positive: ${width}x$height")
        }
        if (rotationDegrees != 0 && rotationDegrees != 90 && rotationDegrees != 180 && rotationDegrees != 270) {
            throw ProtocolException("Invalid VideoMeta rotationDegrees: $rotationDegrees")
        }
    }
}

sealed class VideoPacket {
    abstract val frameType: VideoFrameType
    abstract val ptsUs: Long

    data class CodecConfig(
        override val ptsUs: Long,
        val data: ByteArray,
    ) : VideoPacket() {
        override val frameType: VideoFrameType = VideoFrameType.CODEC_CONFIG

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CodecConfig) return false
            return ptsUs == other.ptsUs && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = 31 * ptsUs.hashCode() + data.contentHashCode()
    }

    data class KeyFrame(
        override val ptsUs: Long,
        val data: ByteArray,
    ) : VideoPacket() {
        override val frameType: VideoFrameType = VideoFrameType.KEY_FRAME

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is KeyFrame) return false
            return ptsUs == other.ptsUs && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = 31 * ptsUs.hashCode() + data.contentHashCode()
    }

    data class DeltaFrame(
        override val ptsUs: Long,
        val data: ByteArray,
    ) : VideoPacket() {
        override val frameType: VideoFrameType = VideoFrameType.DELTA_FRAME

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DeltaFrame) return false
            return ptsUs == other.ptsUs && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = 31 * ptsUs.hashCode() + data.contentHashCode()
    }

    data class Meta(
        val meta: VideoMeta,
        override val ptsUs: Long = 0L,
    ) : VideoPacket() {
        override val frameType: VideoFrameType = VideoFrameType.VIDEO_META
    }
}

/**
 * Binary framing for the unidirectional Video TCP channel:
 * `[4B payloadLength][1B frameType][8B ptsUs][payload bytes]` (big-endian).
 */
object VideoFraming {

    fun write(output: DataOutputStream, packet: VideoPacket, flush: Boolean = true) {
        val payload = when (packet) {
            is VideoPacket.CodecConfig -> packet.data
            is VideoPacket.KeyFrame -> packet.data
            is VideoPacket.DeltaFrame -> packet.data
            is VideoPacket.Meta -> encodeMeta(packet.meta)
        }
        if (payload.size > GlassConstants.MAX_VIDEO_PAYLOAD_BYTES) {
            throw ProtocolException(
                "Video payload length ${payload.size} exceeds max ${GlassConstants.MAX_VIDEO_PAYLOAD_BYTES}"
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

    /**
     * Reads the next framed [VideoPacket], or returns `null` if the peer cleanly closed
     * the stream on a packet boundary.
     */
    fun read(input: DataInputStream): VideoPacket? {
        val firstByte = input.read()
        if (firstByte == -1) return null

        val remainingHeader = ByteArray(GlassConstants.VIDEO_HEADER_SIZE - 1)
        try {
            input.readFully(remainingHeader)
        } catch (e: EOFException) {
            throw ProtocolException("Truncated video packet header", e)
        }

        val headerBuf = ByteBuffer.allocate(GlassConstants.VIDEO_HEADER_SIZE).apply {
            put(firstByte.toByte())
            put(remainingHeader)
            flip()
        }

        val payloadLength = headerBuf.int
        if (payloadLength < 0 || payloadLength > GlassConstants.MAX_VIDEO_PAYLOAD_BYTES) {
            throw ProtocolException("Invalid video payload length: $payloadLength")
        }

        val frameType = VideoFrameType.fromWireId(headerBuf.get())
        val ptsUs = headerBuf.long

        val payload = ByteArray(payloadLength)
        if (payloadLength > 0) {
            try {
                input.readFully(payload)
            } catch (e: EOFException) {
                throw ProtocolException("Truncated video packet payload (expected $payloadLength bytes)", e)
            }
        }

        return when (frameType) {
            VideoFrameType.CODEC_CONFIG -> VideoPacket.CodecConfig(ptsUs, payload)
            VideoFrameType.KEY_FRAME -> VideoPacket.KeyFrame(ptsUs, payload)
            VideoFrameType.DELTA_FRAME -> VideoPacket.DeltaFrame(ptsUs, payload)
            VideoFrameType.VIDEO_META -> VideoPacket.Meta(decodeMeta(payload), ptsUs)
        }
    }

    fun encodeToBytes(packet: VideoPacket): ByteArray {
        val baos = ByteArrayOutputStream()
        write(DataOutputStream(baos), packet, flush = true)
        return baos.toByteArray()
    }

    fun decodeFromBytes(bytes: ByteArray): VideoPacket =
        read(DataInputStream(ByteArrayInputStream(bytes)))
            ?: throw ProtocolException("Empty byte array cannot be decoded as VideoPacket")

    private fun encodeMeta(meta: VideoMeta): ByteArray =
        ByteBuffer.allocate(GlassConstants.VIDEO_META_PAYLOAD_SIZE).apply {
            putInt(meta.width)
            putInt(meta.height)
            putShort(meta.rotationDegrees.toShort())
            putInt(meta.flags)
        }.array()

    private fun decodeMeta(payload: ByteArray): VideoMeta {
        if (payload.size != GlassConstants.VIDEO_META_PAYLOAD_SIZE) {
            throw ProtocolException(
                "Invalid VIDEO_META payload length: ${payload.size} (expected ${GlassConstants.VIDEO_META_PAYLOAD_SIZE})"
            )
        }
        val buf = ByteBuffer.wrap(payload)
        val width = buf.int
        val height = buf.int
        val rotation = buf.short.toInt()
        val flags = buf.int
        return VideoMeta(width = width, height = height, rotationDegrees = rotation, flags = flags)
    }
}
