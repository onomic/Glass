package app.glass.receiver.audio

import android.util.Log
import app.glass.protocol.AudioFraming
import app.glass.protocol.AudioPacket
import app.glass.protocol.GlassConstants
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
 * Unidirectional TCP Audio Client (port 52703, tcpNoDelay = true).
 * Continuously receives framed 48 kHz stereo PCM audio + DTX silence packets and feeds [CarAudioPlayer].
 */
class AudioClient(
    private val scope: CoroutineScope,
    private val player: CarAudioPlayer,
) {
    @Volatile
    private var activeSocket: Socket? = null

    private var streamJob: Job? = null
    private var currentHost: String? = null
    private var currentPort: Int = -1

    fun start(hostIp: String, audioPort: Int = GlassConstants.DEFAULT_AUDIO_PORT) {
        if (streamJob?.isActive == true && currentHost == hostIp && currentPort == audioPort) {
            return
        }
        stop()
        currentHost = hostIp
        currentPort = audioPort

        streamJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(hostIp, audioPort), CONNECT_TIMEOUT_MS)
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    socket.receiveBufferSize = RECEIVE_BUFFER_BYTES
                    socket.soTimeout = READ_TIMEOUT_MS
                    activeSocket = socket
                    player.onConnected(true)
                    Log.i(TAG, "Audio TCP connected to $hostIp:$audioPort")

                    val input = DataInputStream(
                        BufferedInputStream(socket.getInputStream(), INPUT_STREAM_BUF_BYTES),
                    )
                    while (isActive && !socket.isClosed) {
                        val packet = AudioFraming.read(input) ?: break
                        when (packet) {
                            is AudioPacket.Config -> player.onAudioConfig(packet.config)
                            is AudioPacket.Frame -> player.onAudioFrame(packet.data)
                            is AudioPacket.Silence -> player.onSilence()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isActive) {
                        Log.d(TAG, "Audio stream cycle ended ($hostIp:$audioPort): ${e.message}")
                    }
                } finally {
                    if (activeSocket === socket) {
                        activeSocket = null
                    }
                    runCatching { socket.close() }
                    player.onConnected(false)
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
        player.stopAndRelease()
    }

    companion object {
        private const val TAG = "GlassAudioClient"
        private const val CONNECT_TIMEOUT_MS = 2_500
        private const val READ_TIMEOUT_MS = 0
        private const val RECEIVE_BUFFER_BYTES = 128 * 1024
        private const val INPUT_STREAM_BUF_BYTES = 16 * 1024
        private const val RECONNECT_DELAY_MS = 1_000L
    }
}
