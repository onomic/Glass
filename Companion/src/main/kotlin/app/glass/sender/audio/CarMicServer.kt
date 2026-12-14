package app.glass.sender.audio

import android.util.Log
import app.glass.protocol.AudioConfig
import app.glass.protocol.AudioFraming
import app.glass.protocol.AudioPacket
import app.glass.protocol.GlassConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * On-demand Car Microphone Uplink TCP Server (port 52704, tcpNoDelay = true).
 *
 * Receives framed 16 kHz mono 16-bit PCM packets streamed from the car head unit ONLY while
 * a voice session (Gemini Assistant or Notification Voice Reply) is active, and dispatches
 * raw PCM frames to whichever consumer is attached (`AudioPolicy` mic injector or phone-side
 * `PhoneSpeechTranscriber`). Keeps downlink 48 kHz car audio completely independent.
 */
class CarMicServer(
    private val scope: CoroutineScope,
    private val port: Int = GlassConstants.DEFAULT_MIC_PORT,
) {
    private val _clientConnected = MutableStateFlow(false)
    val clientConnected: StateFlow<Boolean> = _clientConnected.asStateFlow()

    @Volatile
    var activeConfig: AudioConfig = AudioConfig(
        sampleRate = GlassConstants.DEFAULT_MIC_SAMPLE_RATE,
        channels = GlassConstants.DEFAULT_MIC_CHANNELS,
        bitsPerSample = GlassConstants.DEFAULT_MIC_BITS_PER_SAMPLE,
    )
        private set

    @Volatile
    private var pcmSink: ((ByteArray) -> Unit)? = null

    @Volatile
    private var onStreamEnded: (() -> Unit)? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeClientSocket: Socket? = null

    private var acceptJob: Job? = null
    private var readerJob: Job? = null

    fun setPcmSink(
        sink: ((ByteArray) -> Unit)?,
        onEnded: (() -> Unit)? = null,
    ) {
        pcmSink = sink
        onStreamEnded = onEnded
    }

    fun start() {
        if (acceptJob?.isActive == true) return
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                var srv: ServerSocket? = null
                try {
                    srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                    serverSocket = srv
                    Log.i(TAG, "Car Mic TCP server listening on port $port")

                    while (isActive && !srv.isClosed) {
                        val incoming = srv.accept()
                        attachClient(incoming)
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "Car Mic server socket error: ${e.message}")
                    }
                } finally {
                    closeActiveClient()
                    runCatching { srv?.close() }
                    if (serverSocket === srv) {
                        serverSocket = null
                    }
                }
                if (isActive) {
                    delay(RESTART_DELAY_MS)
                }
            }
        }
    }

    fun stop() {
        pcmSink = null
        onStreamEnded = null
        acceptJob?.cancel()
        acceptJob = null
        closeActiveClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun attachClient(socket: Socket) {
        closeActiveClient()
        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.receiveBufferSize = RECEIVE_BUFFER_BYTES
        }
        activeClientSocket = socket
        _clientConnected.value = true
        Log.i(TAG, "Car Mic client attached from ${socket.inetAddress?.hostAddress}")

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val input = DataInputStream(
                    BufferedInputStream(socket.getInputStream(), INPUT_BUF_BYTES),
                )
                while (isActive && !socket.isClosed) {
                    val packet = AudioFraming.read(input) ?: break
                    when (packet) {
                        is AudioPacket.Config -> {
                            activeConfig = packet.config
                        }

                        is AudioPacket.Frame -> {
                            val sink = pcmSink
                            if (sink != null && packet.data.isNotEmpty()) {
                                sink(packet.data)
                            }
                        }

                        is AudioPacket.Silence -> Unit
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (isActive) {
                    Log.d(TAG, "Car Mic client ended: ${e.message}")
                }
            } finally {
                if (activeClientSocket === socket) {
                    activeClientSocket = null
                    _clientConnected.value = false
                }
                runCatching { socket.close() }
                runCatching { onStreamEnded?.invoke() }
            }
        }
    }

    private fun closeActiveClient() {
        val sock = activeClientSocket
        activeClientSocket = null
        _clientConnected.value = false
        runCatching { sock?.close() }
        readerJob?.cancel()
        readerJob = null
    }

    companion object {
        private const val TAG = "GlassCarMicServer"
        private const val RECEIVE_BUFFER_BYTES = 64 * 1024
        private const val INPUT_BUF_BYTES = 8 * 1024
        private const val RESTART_DELAY_MS = 1_500L
    }
}
