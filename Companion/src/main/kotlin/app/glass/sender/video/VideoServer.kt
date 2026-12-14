package app.glass.sender.video

import android.os.SystemClock
import android.util.Log
import app.glass.protocol.GlassConstants
import app.glass.protocol.VideoFraming
import app.glass.protocol.VideoPacket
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
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class VideoServerStats(
    val clientConnected: Boolean = false,
    val encodedWidth: Int = 0,
    val encodedHeight: Int = 0,
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val droppedFrames: Long = 0L,
)

/**
 * Unidirectional TCP Video Server (port 52701, tcpNoDelay = true).
 *
 * Caches `VIDEO_META`, `CODEC_CONFIG` (SPS/PPS), and the latest `KEY_FRAME` (IDR) so a
 * newly attached or reconnected Receiver gets an immediate picture even on a static screen.
 */
class VideoServer(
    private val scope: CoroutineScope,
    private val onClientAttached: () -> Unit,
    private val onQueueOverflow: () -> Unit,
    private val port: Int = GlassConstants.DEFAULT_VIDEO_PORT,
) {
    private val _stats = MutableStateFlow(VideoServerStats())
    val stats: StateFlow<VideoServerStats> = _stats.asStateFlow()

    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val queue = ArrayDeque<VideoPacket>(MAX_QUEUED_FRAMES + 4)

    @Volatile
    private var latestMeta: VideoPacket.Meta? = null

    @Volatile
    private var latestCodecConfig: VideoPacket.CodecConfig? = null

    @Volatile
    private var latestKeyFrame: VideoPacket.KeyFrame? = null

    @Volatile
    private var lastOverflowSyncMs: Long = 0L

    @Volatile
    private var awaitingRecoveryKeyFrame: Boolean = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeClientSocket: Socket? = null

    private var acceptJob: Job? = null
    private var writerJob: Job? = null

    private var statsWindowStartMs = SystemClock.elapsedRealtime()
    private var framesInWindow = 0
    private var bytesInWindow = 0L
    private var totalDroppedFrames = 0L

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
                    Log.i(TAG, "Video TCP server listening on port $port")

                    while (isActive && !srv.isClosed) {
                        val incoming = srv.accept()
                        attachClient(incoming)
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "Video server socket error: ${e.message}")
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
        acceptJob?.cancel()
        acceptJob = null
        closeActiveClient()
        runCatching { serverSocket?.close() }
        serverSocket = null
        clearCachedStreamState()
    }

    fun clearCachedStreamState() {
        latestMeta = null
        latestCodecConfig = null
        latestKeyFrame = null
        queueLock.withLock {
            queue.clear()
        }
        _stats.value = VideoServerStats(clientConnected = activeClientSocket != null)
    }

    fun publish(packet: VideoPacket) {
        var overflowed = false
        queueLock.withLock {
            when (packet) {
                is VideoPacket.Meta -> {
                    latestMeta = packet
                    latestCodecConfig = null
                    latestKeyFrame = null
                    queue.clear()
                    _stats.value = _stats.value.copy(
                        encodedWidth = packet.meta.width,
                        encodedHeight = packet.meta.height,
                    )
                }

                is VideoPacket.CodecConfig -> {
                    latestCodecConfig = packet
                }

                is VideoPacket.KeyFrame -> {
                    latestKeyFrame = packet
                    awaitingRecoveryKeyFrame = false
                    if (activeClientSocket == null) return
                    val iter = queue.iterator()
                    while (iter.hasNext()) {
                        val queued = iter.next()
                        if (queued is VideoPacket.DeltaFrame || queued is VideoPacket.KeyFrame) {
                            iter.remove()
                            totalDroppedFrames++
                        }
                    }
                }

                is VideoPacket.DeltaFrame -> {
                    if (activeClientSocket == null) return
                    // Never break the H.264 P-frame reference chain by evicting a middle delta frame:
                    // if we overflowed, drop incoming deltas cleanly until the requested IDR arrives.
                    if (awaitingRecoveryKeyFrame) {
                        totalDroppedFrames++
                        return
                    }
                    if (queue.size >= MAX_QUEUED_FRAMES) {
                        awaitingRecoveryKeyFrame = true
                        totalDroppedFrames++
                        overflowed = true
                        return
                    }
                }
            }

            if (activeClientSocket != null) {
                queue.addLast(packet)
                queueNotEmpty.signal()
            }
        }

        if (overflowed) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastOverflowSyncMs >= OVERFLOW_SYNC_COOLDOWN_MS) {
                lastOverflowSyncMs = now
                onQueueOverflow()
            }
        }
    }

    private fun attachClient(socket: Socket) {
        closeActiveClient()

        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.sendBufferSize = SEND_BUFFER_BYTES
        }
        activeClientSocket = socket

        queueLock.withLock {
            awaitingRecoveryKeyFrame = false
            queue.clear()
            latestMeta?.let { queue.addLast(it) }
            latestCodecConfig?.let { queue.addLast(it) }
            latestKeyFrame?.let { queue.addLast(it) }
            queueNotEmpty.signalAll()
        }

        statsWindowStartMs = SystemClock.elapsedRealtime()
        framesInWindow = 0
        bytesInWindow = 0L
        _stats.value = _stats.value.copy(
            clientConnected = true,
            encodedWidth = latestMeta?.meta?.width ?: _stats.value.encodedWidth,
            encodedHeight = latestMeta?.meta?.height ?: _stats.value.encodedHeight,
        )

        onClientAttached()

        writerJob = scope.launch(Dispatchers.IO) {
            try {
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), OUTPUT_STREAM_BUF_BYTES))
                while (isActive && !socket.isClosed) {
                    val next = takeNextPacket(socket) ?: break
                    VideoFraming.write(out, next, flush = true)
                    recordSentPacket(next)
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.d(TAG, "Video client disconnected: ${e.message}")
                }
            } finally {
                if (activeClientSocket === socket) {
                    activeClientSocket = null
                    _stats.value = _stats.value.copy(
                        clientConnected = false,
                        fps = 0,
                        bitrateKbps = 0,
                    )
                }
                runCatching { socket.close() }
            }
        }
    }

    private fun takeNextPacket(socket: Socket): VideoPacket? {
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

    private fun recordSentPacket(packet: VideoPacket) {
        val payloadBytes = when (packet) {
            is VideoPacket.CodecConfig -> packet.data.size
            is VideoPacket.KeyFrame -> packet.data.size
            is VideoPacket.DeltaFrame -> packet.data.size
            is VideoPacket.Meta -> GlassConstants.VIDEO_META_PAYLOAD_SIZE
        }
        bytesInWindow += payloadBytes + GlassConstants.VIDEO_HEADER_SIZE
        if (packet is VideoPacket.KeyFrame || packet is VideoPacket.DeltaFrame) {
            framesInWindow++
        }

        val now = SystemClock.elapsedRealtime()
        val elapsedMs = now - statsWindowStartMs
        if (elapsedMs >= STATS_WINDOW_MS) {
            val fps = ((framesInWindow * 1000L) / elapsedMs).toInt()
            val kbps = ((bytesInWindow * 8L) / elapsedMs).toInt()
            _stats.value = _stats.value.copy(
                fps = fps,
                bitrateKbps = kbps,
                droppedFrames = totalDroppedFrames,
            )
            statsWindowStartMs = now
            framesInWindow = 0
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

    companion object {
        private const val TAG = "GlassVideoServer"
        private const val MAX_QUEUED_FRAMES = 18
        private const val OVERFLOW_SYNC_COOLDOWN_MS = 1_500L
        private const val SEND_BUFFER_BYTES = 768 * 1024
        private const val OUTPUT_STREAM_BUF_BYTES = 64 * 1024
        private const val WAIT_SLICE_NANOS = 250_000_000L
        private const val STATS_WINDOW_MS = 1_000L
        private const val RESTART_DELAY_MS = 1_500L
    }
}
