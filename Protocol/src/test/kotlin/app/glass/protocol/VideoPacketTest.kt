package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class VideoPacketTest {

    @Test
    fun roundTripAllVideoPacketTypesOverStream() {
        val packets = listOf(
            VideoPacket.Meta(VideoMeta(width = 574, height = 1280, rotationDegrees = 0, flags = 1), ptsUs = 0L),
            VideoPacket.CodecConfig(ptsUs = 0L, data = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)),
            VideoPacket.KeyFrame(ptsUs = 33_333L, data = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())),
            VideoPacket.DeltaFrame(ptsUs = 66_666L, data = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte())),
        )

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        packets.forEach { VideoFraming.write(dos, it, flush = false) }
        dos.flush()

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        packets.forEach { expected ->
            assertEquals(expected, VideoFraming.read(dis))
        }
        // Clean EOF at packet boundary returns null.
        assertNull(VideoFraming.read(dis))
    }

    @Test
    fun rejectsTruncatedHeaderAndPayload() {
        val valid = VideoFraming.encodeToBytes(
            VideoPacket.KeyFrame(ptsUs = 1_000L, data = byteArrayOf(1, 2, 3, 4, 5))
        )

        val truncatedHeader = valid.copyOf(6)
        assertThrows(ProtocolException::class.java) {
            VideoFraming.read(DataInputStream(ByteArrayInputStream(truncatedHeader)))
        }

        val truncatedPayload = valid.copyOf(valid.size - 2)
        assertThrows(ProtocolException::class.java) {
            VideoFraming.read(DataInputStream(ByteArrayInputStream(truncatedPayload)))
        }
    }

    @Test
    fun rejectsOversizedPayloadLength() {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).apply {
            writeInt(GlassConstants.MAX_VIDEO_PAYLOAD_BYTES + 1)
            writeByte(VideoFrameType.KEY_FRAME.wireId.toInt())
            writeLong(0L)
        }
        assertThrows(ProtocolException::class.java) {
            VideoFraming.read(DataInputStream(ByteArrayInputStream(baos.toByteArray())))
        }
    }

    @Test
    fun rejectsInvalidVideoMetaDimensionsAndRotation() {
        assertThrows(ProtocolException::class.java) {
            VideoMeta(width = 0, height = 720)
        }
        assertThrows(ProtocolException::class.java) {
            VideoMeta(width = 720, height = 1280, rotationDegrees = 45)
        }
    }
}
