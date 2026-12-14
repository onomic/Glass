package app.glass.sender.audio

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import app.glass.protocol.AudioCodec
import app.glass.protocol.AudioConfig
import app.glass.protocol.AudioFraming
import app.glass.protocol.AudioPacket
import app.glass.protocol.GlassConstants
import app.glass.sender.shizuku.IGlassShellService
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
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

enum class AudioCaptureHealth(val label: String) {
    OFF("Off"),
    STARTING("Starting…"),
    LIVE_ACTIVE("48 kHz Live"),
    LIVE_SILENT("48 kHz Standby"),
    ERROR("Unavailable"),
}

data class AudioServerStats(
    val health: AudioCaptureHealth = AudioCaptureHealth.OFF,
    val capturing: Boolean = false,
    val clientConnected: Boolean = false,
    val bitrateKbps: Int = 0,
    val hasHeardNonZeroAudio: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * Unidirectional TCP Audio Server (port 52703, tcpNoDelay = true) powered by promptless Shizuku
 * `REMOTE_SUBMIX` capture over an OS kernel `ParcelFileDescriptor` pipe.
 *
 * Features:
 * - Zero-copy kernel pipe from UID 2000 (`GlassShellDisplayService`) into Sender process
 * - Lossless 48 kHz stereo 16-bit PCM (`20 ms` frames = `3840` bytes) with Discontinuous Transmission
 *   (DTX) silence suppression (<1 kbps idle, instant 0 ms wakeup on audio onset)
 * - Bounded drop-oldest queue (`160 ms` max) so Wi-Fi blips never accumulate lip-sync drift
 */
class AudioServer(
    private val scope: CoroutineScope,
    private val onCapturingStateChanged: (Boolean) -> Unit = {},
    private val port: Int = GlassConstants.DEFAULT_AUDIO_PORT,
) {
    private val _stats = MutableStateFlow(AudioServerStats())
    val stats: StateFlow<AudioServerStats> = _stats.asStateFlow()

    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val queue = ArrayDeque<AudioPacket>(MAX_QUEUED_FRAMES + 4)

    @Volatile
    private var activeConfig: AudioConfig = AudioConfig(
        sampleRate = GlassConstants.DEFAULT_AUDIO_SAMPLE_RATE,
        channels = GlassConstants.DEFAULT_AUDIO_CHANNELS,
        bitsPerSample = GlassConstants.DEFAULT_AUDIO_BITS_PER_SAMPLE,
        codec = AudioCodec.PCM_16LE,
    )

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeClientSocket: Socket? = null

    @Volatile
    private var activeShellService: IGlassShellService? = null

    @Volatile
    private var readPipe: ParcelFileDescriptor? = null

    private var acceptJob: Job? = null
    private var writerJob: Job? = null
    private var captureJob: Job? = null

    private var statsWindowStartMs = SystemClock.elapsedRealtime()
    private var bytesInWindow = 0L

    fun startServer() {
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
                    Log.i(TAG, "Audio TCP server listening on port $port")

                    while (isActive && !srv.isClosed) {
                        val incoming = srv.accept()
                        attachClient(incoming)
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "Audio server socket error: ${e.message}")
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

    fun startCapture(shellService: IGlassShellService): Boolean {
        stopCapture()

        val cfg = AudioConfig(
            sampleRate = GlassConstants.DEFAULT_AUDIO_SAMPLE_RATE,
            channels = GlassConstants.DEFAULT_AUDIO_CHANNELS,
            bitsPerSample = GlassConstants.DEFAULT_AUDIO_BITS_PER_SAMPLE,
            codec = AudioCodec.PCM_16LE,
        )
        activeConfig = cfg
        _stats.value = _stats.value.copy(
            health = AudioCaptureHealth.STARTING,
            capturing = false,
            hasHeardNonZeroAudio = false,
            errorMessage = null,
        )

        val pipePair = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse { e ->
            Log.e(TAG, "Failed creating audio pipe: ${e.message}")
            _stats.value = _stats.value.copy(
                health = AudioCaptureHealth.ERROR,
                capturing = false,
                errorMessage = "Audio pipe error: ${e.message}",
            )
            return false
        }
        val localRead = pipePair[0]
        val remoteWrite = pipePair[1]

        val started = runCatching {
            shellService.startAudioCapture(remoteWrite, cfg.sampleRate, cfg.channels)
        }.onFailure {
            Log.e(TAG, "Shizuku startAudioCapture IPC failed: ${it.message}")
        }.getOrDefault(false)

        // Close our local duplicate of the write FD so EOF propagates immediately when Shizuku stops.
        runCatching { remoteWrite.close() }

        if (!started) {
            runCatching { localRead.close() }
            _stats.value = _stats.value.copy(
                health = AudioCaptureHealth.ERROR,
                capturing = false,
                errorMessage = "Audio capture unavailable on this device",
            )
            onCapturingStateChanged(false)
            return false
        }

        activeShellService = shellService
        readPipe = localRead
        _stats.value = _stats.value.copy(
            health = AudioCaptureHealth.LIVE_SILENT,
            capturing = true,
            errorMessage = null,
        )
        onCapturingStateChanged(true)

        enqueuePacket(AudioPacket.Config(cfg, ptsUs = 0L))

        val chunkBytes = (cfg.sampleRate / 50) * cfg.bytesPerFrame // 20 ms = 3840 bytes
        captureJob = scope.launch(Dispatchers.IO) {
            val frameBuf = ByteArray(chunkBytes)
            var consecutiveSilentChunks = 0
            var lastSilencePacketMs = 0L
            var heardAudio = false
            var lastHealthUpdateMs = 0L
            val streamStartNs = System.nanoTime()

            try {
                FileInputStream(localRead.fileDescriptor).use { input ->
                    while (isActive) {
                        val ok = readFully(input, frameBuf)
                        if (!ok) break

                        val ptsUs = (System.nanoTime() - streamStartNs) / 1_000L
                        val peak = computePeakPcm16(frameBuf)
                        val isActiveAudio = peak > SILENCE_PEAK_THRESHOLD

                        if (isActiveAudio) {
                            consecutiveSilentChunks = 0
                            if (!heardAudio) {
                                heardAudio = true
                            }
                            enqueuePacket(AudioPacket.Frame(ptsUs = ptsUs, data = frameBuf.copyOf()))
                            val now = SystemClock.elapsedRealtime()
                            if (_stats.value.health != AudioCaptureHealth.LIVE_ACTIVE ||
                                (now - lastHealthUpdateMs) >= HEALTH_UPDATE_MS
                            ) {
                                lastHealthUpdateMs = now
                                _stats.value = _stats.value.copy(
                                    health = AudioCaptureHealth.LIVE_ACTIVE,
                                    capturing = true,
                                    hasHeardNonZeroAudio = true,
                                )
                            }
                        } else {
                            consecutiveSilentChunks++
                            if (consecutiveSilentChunks <= SILENCE_HANGOVER_CHUNKS) {
                                // Preserve smooth musical fade-out tails before entering DTX silence.
                                enqueuePacket(AudioPacket.Frame(ptsUs = ptsUs, data = frameBuf.copyOf()))
                            } else {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastSilencePacketMs >= SILENCE_KEEPALIVE_MS) {
                                    lastSilencePacketMs = now
                                    enqueuePacket(AudioPacket.Silence(ptsUs = ptsUs, durationMs = SILENCE_KEEPALIVE_MS.toInt()))
                                    if (_stats.value.health != AudioCaptureHealth.LIVE_SILENT) {
                                        _stats.value = _stats.value.copy(
                                            health = AudioCaptureHealth.LIVE_SILENT,
                                            capturing = true,
                                            bitrateKbps = 0,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (isActive) {
                    Log.d(TAG, "Audio pipe reader ended: ${e.message}")
                }
            } finally {
                runCatching { localRead.close() }
                if (readPipe === localRead) {
                    readPipe = null
                }
                if (_stats.value.capturing) {
                    _stats.value = _stats.value.copy(
                        health = AudioCaptureHealth.OFF,
                        capturing = false,
                        bitrateKbps = 0,
                    )
                    onCapturingStateChanged(false)
                }
            }
        }
        return true
    }

    fun stopCapture() {
        val svc = activeShellService
        activeShellService = null
        runCatching { svc?.stopAudioCapture() }

        captureJob?.cancel()
        captureJob = null

        val pipe = readPipe
        readPipe = null
        runCatching { pipe?.close() }

        queueLock.withLock {
            queue.clear()
            queueNotEmpty.signalAll()
        }

        val wasCapturing = _stats.value.capturing
        _stats.value = AudioServerStats(
            health = AudioCaptureHealth.OFF,
            capturing = false,
            clientConnected = activeClientSocket != null,
        )
        if (wasCapturing) {
            onCapturingStateChanged(false)
        }
    }

    fun stopServer() {
        stopCapture()
        acceptJob?.cancel()
        acceptJob = null
        closeActiveClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun enqueuePacket(packet: AudioPacket) {
        queueLock.withLock {
            if (activeClientSocket == null) return
            if (packet is AudioPacket.Frame && queue.size >= MAX_QUEUED_FRAMES) {
                // Drop oldest audio frames to prevent lip-sync lag buildup on Wi-Fi jitter.
                while (queue.size >= MAX_QUEUED_FRAMES) {
                    val first = queue.peekFirst()
                    if (first is AudioPacket.Config) {
                        // Never evict the initial Config header
                        queue.removeFirst()
                        if (queue.isNotEmpty()) queue.removeFirst()
                        queue.addFirst(first)
                        break
                    } else {
                        queue.removeFirst()
                    }
                }
            }
            queue.addLast(packet)
            queueNotEmpty.signal()
        }
    }

    private fun attachClient(socket: Socket) {
        closeActiveClient()
        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.trafficClass = 0xB8 // DSCP EF: prioritize car audio over bulk video
            socket.sendBufferSize = SEND_BUFFER_BYTES
        }
        activeClientSocket = socket

        queueLock.withLock {
            queue.clear()
            queue.addLast(AudioPacket.Config(activeConfig, ptsUs = 0L))
            queueNotEmpty.signalAll()
        }

        statsWindowStartMs = SystemClock.elapsedRealtime()
        bytesInWindow = 0L
        _stats.value = _stats.value.copy(clientConnected = true)
        Log.i(TAG, "Audio client attached from ${socket.inetAddress?.hostAddress}")

        writerJob = scope.launch(Dispatchers.IO) {
            try {
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), OUTPUT_STREAM_BUF_BYTES))
                while (isActive && !socket.isClosed) {
                    val next = takeNextPacket(socket) ?: break
                    AudioFraming.write(out, next, flush = true)
                    recordSentPacket(next)
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.d(TAG, "Audio client disconnected: ${e.message}")
                }
            } finally {
                if (activeClientSocket === socket) {
                    activeClientSocket = null
                    _stats.value = _stats.value.copy(
                        clientConnected = false,
                        bitrateKbps = 0,
                    )
                }
                runCatching { socket.close() }
            }
        }
    }

    private fun takeNextPacket(socket: Socket): AudioPacket? {
        queueLock.withLock {
            while (queue.isEmpty()) {
                if (socket.isClosed || activeClientSocket !== socket) return null
                try {
                    queueNotEmpty.awaitNanos(WAIT_SLICE_NANOS)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            return queue.removeFirst()
        }
    }

    private fun recordSentPacket(packet: AudioPacket) {
        val payloadBytes = when (packet) {
            is AudioPacket.Config -> GlassConstants.AUDIO_CONFIG_PAYLOAD_SIZE
            is AudioPacket.Frame -> packet.data.size
            is AudioPacket.Silence -> 4
        }
        bytesInWindow += payloadBytes + GlassConstants.AUDIO_HEADER_SIZE

        val now = SystemClock.elapsedRealtime()
        val elapsedMs = now - statsWindowStartMs
        if (elapsedMs >= STATS_WINDOW_MS) {
            val kbps = ((bytesInWindow * 8L) / elapsedMs).toInt()
            _stats.value = _stats.value.copy(bitrateKbps = kbps)
            statsWindowStartMs = now
            bytesInWindow = 0L
        }
    }

    private fun closeActiveClient() {
        val sock = activeClientSocket
        activeClientSocket = null
        queueLock.withLock {
            queue.clear()
            queueNotEmpty.signalAll()
        }
        runCatching { sock?.close() }
        writerJob?.cancel()
        writerJob = null
    }

    private fun readFully(input: FileInputStream, dest: ByteArray): Boolean {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    private fun computePeakPcm16(pcmLe: ByteArray): Int {
        var peak = 0
        var i = 0
        val limit = pcmLe.size - 1
        // Stride by 4 bytes (sample left/right cleanly at ~24k samples/sec check) for minimal CPU
        while (i < limit) {
            val lo = pcmLe[i].toInt() and 0xFF
            val hi = pcmLe[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val magnitude = abs(sample)
            if (magnitude > peak) peak = magnitude
            i += 2
        }
        return peak
    }

    companion object {
        private const val TAG = "GlassAudioServer"
        private const val MAX_QUEUED_FRAMES = 8 // 8 × 20ms = 160ms cap for tight lip-sync
        private const val SILENCE_PEAK_THRESHOLD = 14
        private const val SILENCE_HANGOVER_CHUNKS = 15 // 300ms tail before entering DTX silence
        private const val SILENCE_KEEPALIVE_MS = 200L
        private const val HEALTH_UPDATE_MS = 500L
        private const val SEND_BUFFER_BYTES = 128 * 1024
        private const val OUTPUT_STREAM_BUF_BYTES = 16 * 1024
        private const val WAIT_SLICE_NANOS = 250_000_000L
        private const val STATS_WINDOW_MS = 1_000L
        private const val RESTART_DELAY_MS = 1_500L
    }
}
