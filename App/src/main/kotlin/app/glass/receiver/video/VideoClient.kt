package app.glass.receiver.video

import android.util.Log
import app.glass.protocol.VideoFraming
import app.glass.protocol.VideoPacket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Unidirectional TCP Video Client (port 52701, tcpNoDelay = true).
 * Continuously receives framed H.264 packets and feeds them directly to [H264SurfaceDecoder].
 */
class VideoClient(
    private val scope: CoroutineScope,
    private val decoder: H264SurfaceDecoder,
) {
    @Volatile
    private var activeSocket: Socket? = null

    private var streamJob: Job? = null
    private var currentHost: String? = null
    private var currentPort: Int = -1

    fun start(hostIp: String, videoPort: Int) {
        if (streamJob?.isActive == true && currentHost == hostIp && currentPort == videoPort) {
            return
        }
        stop()
        currentHost = hostIp
        currentPort = videoPort

        streamJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(hostIp, videoPort), CONNECT_TIMEOUT_MS)
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    socket.receiveBufferSize = RECEIVE_BUFFER_BYTES
                    socket.soTimeout = READ_TIMEOUT_MS
                    activeSocket = socket
                    Log.i(TAG, "Video TCP connected to $hostIp:$videoPort")

                    val input = DataInputStream(
                        BufferedInputStream(socket.getInputStream(), INPUT_STREAM_BUF_BYTES),
                    )
                    while (isActive && !socket.isClosed) {
                        val packet = VideoFraming.read(input) ?: break
                        when (packet) {
                            is VideoPacket.Meta -> decoder.onVideoMeta(packet.meta)
                            is VideoPacket.CodecConfig -> decoder.onCodecConfig(packet.data)
                            is VideoPacket.KeyFrame -> decoder.onEncodedFrame(
                                isKeyFrame = true,
                                ptsUs = packet.ptsUs,
                                data = packet.data,
                            )
                            is VideoPacket.DeltaFrame -> decoder.onEncodedFrame(
                                isKeyFrame = false,
                                ptsUs = packet.ptsUs,
                                data = packet.data,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isActive) {
                        Log.d(TAG, "Video stream cycle ended ($hostIp:$videoPort): ${e.message}")
                    }
                } finally {
                    if (activeSocket === socket) {
                        activeSocket = null
                    }
                    runCatching { socket.close() }
                }

                if (isActive) {
                    delay(RECONNECT_DELAY_MS)
                }
            }
        }
    }

    fun stop() {
        currentHost = null
        currentPort = -1
        streamJob?.cancel()
        streamJob = null
        val sock = activeSocket
        activeSocket = null
        runCatching { sock?.close() }
    }

    companion object {
        private const val TAG = "GlassVideoClient"
        private const val CONNECT_TIMEOUT_MS = 2_500
        // No aggressive idle read timeout: static screens stay alive indefinitely while Control heartbeat verifies link liveness.
        private const val READ_TIMEOUT_MS = 0
        private const val RECEIVE_BUFFER_BYTES = 512 * 1024
        private const val INPUT_STREAM_BUF_BYTES = 64 * 1024
        private const val RECONNECT_DELAY_MS = 750L
    }
}
