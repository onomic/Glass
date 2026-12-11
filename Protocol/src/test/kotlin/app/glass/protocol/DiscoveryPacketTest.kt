package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DiscoveryPacketTest {

    @Test
    fun roundTripProbeAndAnnounce() {
        val probe = DiscoveryPacket.Probe()
        val encodedProbe = DiscoveryCodec.encode(probe)
        assertEquals(6, encodedProbe.size)
        assertEquals(probe, DiscoveryCodec.decode(encodedProbe))

        val announce = DiscoveryPacket.Announce(
            videoPort = 52701,
            controlPort = 52702,
            streamState = StreamState.STREAMING,
            deviceName = "OnePlus Open",
        )
        val encodedAnnounce = DiscoveryCodec.encode(announce)
        assertEquals(announce, DiscoveryCodec.decode(encodedAnnounce))
    }

    @Test
    fun rejectsInvalidMagicOrShortDatagram() {
        val badMagic = "NOPE\u0001\u0001".toByteArray(Charsets.US_ASCII)
        assertThrows(ProtocolException::class.java) {
            DiscoveryCodec.decode(badMagic)
        }

        assertThrows(ProtocolException::class.java) {
            DiscoveryCodec.decode(byteArrayOf(0x47, 0x4C, 0x53))
        }
    }
}
