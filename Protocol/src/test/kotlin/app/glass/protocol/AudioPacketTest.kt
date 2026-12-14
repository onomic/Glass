package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class AudioPacketTest {

    @Test
    fun roundTripAllAudioPacketTypesOverStream() {
        val pcmChunk = ByteArray(1920) { i -> ((i * 37) and 0xFF).toByte() }
        val packets = listOf(
            AudioPacket.Config(AudioConfig(sampleRate = 48_000, channels = 2, bitsPerSample = 16)),
            AudioPacket.Frame(ptsUs = 10_000L, data = pcmChunk),
            AudioPacket.Silence(ptsUs = 20_000L, durationMs = 200),
            AudioPacket.Frame(ptsUs = 220_000L, data = pcmChunk.reversedArray()),
        )

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        packets.forEach { AudioFraming.write(dos, it, flush = false) }
        dos.flush()

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        packets.forEach { expected ->
            assertEquals(expected, AudioFraming.read(dis))
        }
        assertNull(AudioFraming.read(dis))
    }

    @Test
    fun rejectsInvalidAudioConfigAndMalformedHeader() {
        assertThrows(ProtocolException::class.java) {
            AudioConfig(sampleRate = 100, channels = 2, bitsPerSample = 16)
        }
        assertThrows(ProtocolException::class.java) {
            AudioConfig(sampleRate = 48_000, channels = 6, bitsPerSample = 16)
        }
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).apply {
            writeInt(4)
            writeByte(0x55) // unknown frame type
            writeLong(0L)
            writeInt(0)
        }
        assertThrows(ProtocolException::class.java) {
            AudioFraming.read(DataInputStream(ByteArrayInputStream(baos.toByteArray())))
        }
    }
}
