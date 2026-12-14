package app.glass.receiver.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import app.glass.protocol.VideoMeta
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class VideoTelemetry(
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val rotationDegrees: Int = 0,
    val decodedFps: Int = 0,
    val bitrateKbps: Int = 0,
    val hasDecodedFrame: Boolean = false,
    val surfaceAttached: Boolean = false,
)

/**
 * Hardware H.264 (video/avc) MediaCodec decoder rendering directly to a Surface / TextureView,
 * decoupled from the TCP socket reader via a dedicated `URGENT_DISPLAY` worker thread.
 *
 * Designed for Unisoc UIS7862 (Android 10/11) & Pixel Tablet smoothness:
 * - Decoupled decode queue prevents transient MediaCodec stalls from back-pressuring TCP reads
 *   and causing Sender queue overflows / periodic YouTube stutter.
 * - Never feeds delta frames before the first IDR keyframe after configure/flush (no green frames).
 * - Reuses a single `MediaCodec.BufferInfo` (zero per-frame allocations).
 * - Cleanly releases MediaCodec in `detachSurface()` / `onStop()` so SurfaceFlinger BufferQueue never stalls.
 */
class H264SurfaceDecoder(
    private val onRequestKeyframe: () -> Unit,
) {
    private data class EncodedFrame(
        val isKeyFrame: Boolean,
        val ptsUs: Long,
        val data: ByteArray,
    )

    private val codecLock = Any()
    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val frameQueue = ArrayDeque<EncodedFrame>(MAX_QUEUED_FRAMES + 2)

    @Volatile
    private var workerRunning = false
    private var workerThread: Thread? = null

    private var activeSurface: Surface? = null
    private var codec: MediaCodec? = null
    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0

    private var currentMeta: VideoMeta? = null
    private var cachedCsd: ByteArray? = null
    private var awaitingKeyFrame: Boolean = true
    private var lastKeyframeRequestElapsedMs: Long = 0L

    private var statsWindowStartMs: Long = SystemClock.elapsedRealtime()
    private var decodedFramesInWindow: Int = 0
    private var receivedBytesInWindow: Long = 0L
    private val reusableBufferInfo = MediaCodec.BufferInfo()

    private val _telemetry = MutableStateFlow(VideoTelemetry())
    val telemetry: StateFlow<VideoTelemetry> = _telemetry.asStateFlow()

    fun attachSurface(surface: Surface) {
        var shouldRequestKeyframe = false
        synchronized(codecLock) {
            if (activeSurface === surface && codec != null) {
                ensureWorkerStartedLocked()
                return
            }
            clearFrameQueue()
            releaseCodecLocked()
            activeSurface = surface
            _telemetry.value = _telemetry.value.copy(surfaceAttached = surface.isValid)

            if (surface.isValid) {
                ensureWorkerStartedLocked()
                if (cachedCsd != null && currentMeta != null) {
                    configureCodecLocked()
                    shouldRequestKeyframe = true
                } else {
                    awaitingKeyFrame = true
                    shouldRequestKeyframe = true
                }
            }
        }
        if (shouldRequestKeyframe) {
            requestKeyframeThrottled(force = true)
        }
    }

    /**
     * Releases the hardware decoder immediately when Surface is destroyed or Activity stops.
     */
    fun detachSurface() {
        stopWorker()
        synchronized(codecLock) {
            clearFrameQueue()
            releaseCodecLocked()
            activeSurface = null
            awaitingKeyFrame = true
            _telemetry.value = _telemetry.value.copy(
                surfaceAttached = false,
                decodedFps = 0,
                bitrateKbps = 0,
            )
        }
    }

    /**
     * Resets stream buffers and telemetry on disconnect or stop without discarding a live Surface.
     */
    fun resetStream() {
        synchronized(codecLock) {
            clearFrameQueue()
            releaseCodecLocked()
            cachedCsd = null
            currentMeta = null
            awaitingKeyFrame = true
            decodedFramesInWindow = 0
            receivedBytesInWindow = 0L
            _telemetry.value = VideoTelemetry(surfaceAttached = activeSurface?.isValid == true)
        }
    }

    /**
     * Forces a clean flush + keyframe request (used by Refresh Video and onStart resume).
     */
    fun flushAndRequestSync() {
        synchronized(codecLock) {
            clearFrameQueue()
            val activeCodec = codec
            if (activeCodec != null) {
                runCatching { activeCodec.flush() }.onFailure {
                    releaseCodecLocked()
                    if (activeSurface?.isValid == true && cachedCsd != null && currentMeta != null) {
                        configureCodecLocked()
                    }
                }
            }
            awaitingKeyFrame = true
        }
        requestKeyframeThrottled(force = true)
    }

    fun onVideoMeta(meta: VideoMeta) {
        synchronized(codecLock) {
            val prev = currentMeta
            currentMeta = meta
            _telemetry.value = _telemetry.value.copy(
                videoWidth = meta.width,
                videoHeight = meta.height,
                rotationDegrees = meta.rotationDegrees,
            )

            if (prev != null && (prev.width != meta.width || prev.height != meta.height)) {
                Log.i(TAG, "Stream geometry changed ${prev.width}x${prev.height} -> ${meta.width}x${meta.height}")
                clearFrameQueue()
                releaseCodecLocked()
                cachedCsd = null
                awaitingKeyFrame = true
            } else if (codec == null && activeSurface?.isValid == true && cachedCsd != null) {
                configureCodecLocked()
            }
        }
    }

    fun onCodecConfig(csd: ByteArray) {
        if (csd.isEmpty()) return
        var requestIdr = false
        synchronized(codecLock) {
            val sameCsd = cachedCsd?.contentEquals(csd) == true
            cachedCsd = csd.copyOf()

            val meta = currentMeta
            val needsReconfigure = codec == null ||
                !sameCsd ||
                (meta != null && (configuredWidth != meta.width || configuredHeight != meta.height))

            if (needsReconfigure && activeSurface?.isValid == true) {
                clearFrameQueue()
                releaseCodecLocked()
                configureCodecLocked()
                requestIdr = true
            }
        }
        if (requestIdr) {
            requestKeyframeThrottled(force = true)
        }
    }

    /**
     * Non-blocking handoff from `VideoClient` TCP reader thread into the dedicated decode thread.
     */
    fun onEncodedFrame(isKeyFrame: Boolean, ptsUs: Long, data: ByteArray) {
        if (data.isEmpty()) return
        if (activeSurface == null) return
        var needKeyframe = false

        queueLock.withLock {
            if (isKeyFrame) {
                // Fresh IDR replaces any older queued backlog immediately for minimum latency
                frameQueue.clear()
                frameQueue.addLast(EncodedFrame(true, ptsUs, data))
                queueNotEmpty.signal()
            } else {
                if (frameQueue.size >= MAX_QUEUED_FRAMES) {
                    // Queue is full: clear stale deltas and await next clean IDR instead of breaking P-chain
                    frameQueue.clear()
                    synchronized(codecLock) {
                        awaitingKeyFrame = true
                    }
                    needKeyframe = true
                } else {
                    frameQueue.addLast(EncodedFrame(false, ptsUs, data))
                    queueNotEmpty.signal()
                }
            }
        }

        if (needKeyframe) {
            requestKeyframeThrottled(force = false)
        }
    }

    private fun ensureWorkerStartedLocked() {
        if (workerRunning && workerThread?.isAlive == true) return
        workerRunning = true
        val thread = Thread(
            { decodeLoop() },
            "GlassH264Decoder",
        ).apply {
            isDaemon = true
            start()
        }
        workerThread = thread
    }

    private fun stopWorker() {
        workerRunning = false
        queueLock.withLock {
            frameQueue.clear()
            queueNotEmpty.signalAll()
        }
        val thread = workerThread
        workerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(350L) }
        }
    }

    private fun clearFrameQueue() {
        queueLock.withLock {
            frameQueue.clear()
        }
    }

    private fun decodeLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        while (workerRunning) {
            val frame = takeNextFrame() ?: continue
            processFrame(frame)
        }
    }

    private fun takeNextFrame(): EncodedFrame? {
        queueLock.withLock {
            while (workerRunning && frameQueue.isEmpty()) {
                try {
                    queueNotEmpty.awaitNanos(WAIT_SLICE_NANOS)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            if (!workerRunning || frameQueue.isEmpty()) return null
            return frameQueue.removeFirst()
        }
    }

    private fun processFrame(frame: EncodedFrame) {
        var needKeyframe = false

        synchronized(codecLock) {
            receivedBytesInWindow += frame.data.size
            val surface = activeSurface
            if (surface == null || !surface.isValid) {
                return
            }

            if (codec == null) {
                if (cachedCsd != null) {
                    configureCodecLocked()
                } else {
                    needKeyframe = true
                }
            }

            val activeCodec = codec
            if (activeCodec == null) {
                if (needKeyframe) requestKeyframeThrottled(force = false)
                return
            }

            if (awaitingKeyFrame && !frame.isKeyFrame) {
                needKeyframe = true
            } else {
                if (frame.isKeyFrame) {
                    awaitingKeyFrame = false
                }
                val flags = if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                val ok = feedAndDrainLocked(activeCodec, frame.data, frame.ptsUs, flags)
                if (!ok) {
                    releaseCodecLocked()
                    awaitingKeyFrame = true
                    if (cachedCsd != null && activeSurface?.isValid == true) {
                        configureCodecLocked()
                    }
                    needKeyframe = true
                }
            }
        }

        if (needKeyframe) {
            requestKeyframeThrottled(force = false)
        }
    }

    private fun configureCodecLocked() {
        val surface = activeSurface ?: return
        if (!surface.isValid) return

        val width = (currentMeta?.width ?: DEFAULT_WIDTH).coerceAtLeast(2)
        val height = (currentMeta?.height ?: DEFAULT_HEIGHT).coerceAtLeast(2)

        try {
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            configureFormatWithFallback(decoder, width, height, surface)
            decoder.start()

            codec = decoder
            configuredWidth = width
            configuredHeight = height
            awaitingKeyFrame = true

            cachedCsd?.let { csd ->
                feedCsdBufferLocked(decoder, csd)
            }
            Log.i(TAG, "Configured H.264 decoder ${width}x$height")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure H.264 decoder: ${e.message}", e)
            releaseCodecLocked()
        }
    }

    private fun configureFormatWithFallback(
        decoder: MediaCodec,
        width: Int,
        height: Int,
        surface: Surface,
    ) {
        val preferred = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        try {
            decoder.configure(preferred, surface, null, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Decoder rejected low-latency format hints (${e.message}); falling back")
            val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            decoder.configure(fallback, surface, null, 0)
        }
    }

    private fun feedCsdBufferLocked(decoder: MediaCodec, csd: ByteArray) {
        val inputIdx = decoder.dequeueInputBuffer(CSD_INPUT_TIMEOUT_US)
        if (inputIdx >= 0) {
            val inputBuf = decoder.getInputBuffer(inputIdx)
            if (inputBuf != null) {
                inputBuf.clear()
                inputBuf.put(csd)
                decoder.queueInputBuffer(
                    inputIdx,
                    0,
                    csd.size,
                    0L,
                    MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                )
            }
        } else {
            Log.w(TAG, "Timed out waiting for decoder input buffer to submit CSD (${csd.size}B)")
        }
    }

    private fun feedAndDrainLocked(
        decoder: MediaCodec,
        data: ByteArray,
        ptsUs: Long,
        flags: Int,
    ): Boolean {
        return try {
            val inputIdx = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (inputIdx >= 0) {
                val inputBuf = decoder.getInputBuffer(inputIdx)
                if (inputBuf != null) {
                    inputBuf.clear()
                    if (data.size <= inputBuf.capacity()) {
                        inputBuf.put(data)
                        decoder.queueInputBuffer(inputIdx, 0, data.size, ptsUs, flags)
                    } else {
                        Log.w(TAG, "Encoded frame (${data.size}B) exceeds decoder input buffer (${inputBuf.capacity()}B)")
                        decoder.queueInputBuffer(inputIdx, 0, 0, ptsUs, 0)
                    }
                }
            }

            while (true) {
                val outIdx = decoder.dequeueOutputBuffer(reusableBufferInfo, 0L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.d(TAG, "Decoder output format changed: ${decoder.outputFormat}")
                    }
                    outIdx >= 0 -> {
                        val shouldRender = reusableBufferInfo.size > 0
                        decoder.releaseOutputBuffer(outIdx, shouldRender)
                        if (shouldRender) {
                            recordRenderedFrameLocked()
                        }
                    }
                    else -> break
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Decoder frame error: ${e.message}")
            false
        }
    }

    private fun recordRenderedFrameLocked() {
        decodedFramesInWindow++
        val current = _telemetry.value
        if (!current.hasDecodedFrame) {
            _telemetry.value = current.copy(hasDecodedFrame = true)
        }

        val now = SystemClock.elapsedRealtime()
        val elapsedMs = now - statsWindowStartMs
        if (elapsedMs >= STATS_WINDOW_MS) {
            val fps = ((decodedFramesInWindow * 1000L) / elapsedMs).toInt()
            val kbps = ((receivedBytesInWindow * 8L) / elapsedMs).toInt()
            _telemetry.value = _telemetry.value.copy(
                decodedFps = fps,
                bitrateKbps = kbps,
                hasDecodedFrame = true,
            )
            statsWindowStartMs = now
            decodedFramesInWindow = 0
            receivedBytesInWindow = 0L
        }
    }

    private fun releaseCodecLocked() {
        val activeCodec = codec
        codec = null
        configuredWidth = 0
        configuredHeight = 0
        if (activeCodec != null) {
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
        }
    }

    private fun requestKeyframeThrottled(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastKeyframeRequestElapsedMs < KEYFRAME_REQUEST_COOLDOWN_MS) {
            return
        }
        lastKeyframeRequestElapsedMs = now
        onRequestKeyframe()
    }

    companion object {
        private const val TAG = "GlassH264Decoder"
        private const val DEFAULT_WIDTH = 768
        private const val DEFAULT_HEIGHT = 1280
        private const val MAX_QUEUED_FRAMES = 8
        private const val WAIT_SLICE_NANOS = 100_000_000L
        private const val INPUT_TIMEOUT_US = 15_000L
        private const val CSD_INPUT_TIMEOUT_US = 50_000L
        private const val STATS_WINDOW_MS = 1_000L
        private const val KEYFRAME_REQUEST_COOLDOWN_MS = 1_500L
    }
}
