package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LoopbackTransportTest {

    @Test
    fun controlChannelHandshakeHeartbeatAndCleanDisconnectOverTcp() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val serverFuture = executor.submit<List<ControlPacket>> {
                    val received = mutableListOf<ControlPacket>()
                    server.accept().use { client ->
                        client.tcpNoDelay = true
                        val input = DataInputStream(client.getInputStream())
                        val output = DataOutputStream(client.getOutputStream())

                        // Server announces itself immediately upon connect
                        ControlFraming.write(
                            output,
                            ControlPacket.Hello(role = PeerRole.SENDER, deviceName = "OnePlus Open"),
                        )
                        ControlFraming.write(
                            output,
                            ControlPacket.SenderStatus(StreamState.IDLE, accessibilityEnabled = true),
                        )

                        while (true) {
                            val packet = ControlFraming.read(input) ?: break
                            received.add(packet)
                            if (packet is ControlPacket.HeartbeatPing) {
                                ControlFraming.write(output, ControlPacket.HeartbeatPong(packet.timestampMs))
                            }
                        }
                    }
                    received
                }

                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                    socket.tcpNoDelay = true
                    socket.soTimeout = 3_000
                    val input = DataInputStream(socket.getInputStream())
                    val output = DataOutputStream(socket.getOutputStream())

                    val serverHello = ControlFraming.read(input)
                    assertEquals(
                        ControlPacket.Hello(role = PeerRole.SENDER, deviceName = "OnePlus Open"),
                        serverHello,
                    )
                    val status = ControlFraming.read(input)
                    assertEquals(
                        ControlPacket.SenderStatus(StreamState.IDLE, accessibilityEnabled = true),
                        status,
                    )

                    ControlFraming.write(
                        output,
                        ControlPacket.Hello(role = PeerRole.RECEIVER, deviceName = "Outback UIS7862"),
                    )
                    ControlFraming.write(output, QualityPreset.BALANCED.toSessionConfig())
                    ControlFraming.write(output, ControlPacket.HeartbeatPing(123_456L))
                    ControlFraming.write(output, ControlPacket.NavCommand(NavAction.HOME))

                    val pong = ControlFraming.read(input)
                    assertEquals(ControlPacket.HeartbeatPong(123_456L), pong)
                }

                val serverReceived = serverFuture.get(5, TimeUnit.SECONDS)
                assertEquals(4, serverReceived.size)
                assertEquals(ControlPacket.NavCommand(NavAction.HOME), serverReceived.last())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun udpDiscoveryProbeAndAnnounceLoopback() {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { responder ->
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { client ->
                responder.soTimeout = 3_000
                client.soTimeout = 3_000

                val probeBytes = DiscoveryCodec.encode(DiscoveryPacket.Probe())
                client.send(
                    DatagramPacket(
                        probeBytes,
                        probeBytes.size,
                        InetAddress.getLoopbackAddress(),
                        responder.localPort,
                    )
                )

                val rxBuf = ByteArray(GlassConstants.MAX_DISCOVERY_PACKET_BYTES)
                val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
                responder.receive(rxPacket)
                assertEquals(
                    DiscoveryPacket.Probe(),
                    DiscoveryCodec.decode(rxPacket.data, rxPacket.length),
                )

                val announce = DiscoveryPacket.Announce(
                    videoPort = GlassConstants.DEFAULT_VIDEO_PORT,
                    controlPort = GlassConstants.DEFAULT_CONTROL_PORT,
                    streamState = StreamState.IDLE,
                    deviceName = "OnePlus Open",
                )
                val announceBytes = DiscoveryCodec.encode(announce)
                responder.send(
                    DatagramPacket(announceBytes, announceBytes.size, rxPacket.socketAddress)
                )

                val clientRx = DatagramPacket(ByteArray(GlassConstants.MAX_DISCOVERY_PACKET_BYTES), GlassConstants.MAX_DISCOVERY_PACKET_BYTES)
                client.receive(clientRx)
                assertEquals(
                    announce,
                    DiscoveryCodec.decode(clientRx.data, clientRx.length),
                )
            }
        }
    }

    @Test
    fun videoChannelCleanEofReturnsNull() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val peer = server.accept()
            peer.close()
            client.use {
                assertNull(VideoFraming.read(DataInputStream(it.getInputStream())))
            }
        }
    }
}
