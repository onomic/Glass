package app.glass.sender.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import app.glass.protocol.VideoMeta
import app.glass.protocol.VideoPacket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 (video/avc) MediaCodec screen encoder using Surface input.
 * Configured for low-latency mirroring with periodic frame repeat and on-demand IDR sync.
 */
class H264ScreenEncoder(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val rotationDegrees: Int,
    private val onPacket: (VideoPacket) -> Unit,
    private val onError: (Exception) -> Unit,
) {
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null
    private val running = AtomicBoolean(false)

    @Volatile
    private var emittedCodecConfig = false

    fun start(): Surface {
        require(width >= 2 && width % 2 == 0) { "Encoder width must be even: $width" }
        require(height >= 2 && height % 2 == 0) { "Encoder height must be even: $height" }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        configureWithFallback(encoder)

        val surface = encoder.createInputSurface()
        encoder.start()

        codec = encoder
        inputSurface = surface
        running.set(true)

        // Emit VIDEO_META immediately before any CSD or frame buffers.
        onPacket(
            VideoPacket.Meta(
                VideoMeta(
                    width = width,
                    height = height,
                    rotationDegrees = rotationDegrees,
                )
            )
        )

        val thread = Thread(
            { drainLoop(encoder) },
            "glass-h264-encoder",
        ).apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
        drainThread = thread

        Log.i(TAG, "Started H.264 encoder ${width}x$height @ ${fps}fps, ${bitrateBps / 1000} kbps")
        return surface
    }

    fun requestSyncFrame() {
        val activeCodec = codec ?: return
        if (!running.get()) return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            activeCodec.setParameters(params)
        }.onFailure { e ->
            Log.d(TAG, "requestSyncFrame failed: ${e.message}")
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val thread = drainThread
        drainThread = null
        thread?.interrupt()
        runCatching { thread?.join(500L) }

        val activeCodec = codec
        codec = null
        runCatching { activeCodec?.stop() }
        runCatching { activeCodec?.release() }

        val surface = inputSurface
        inputSurface = null
        runCatching { surface?.release() }

        Log.i(TAG, "Stopped H.264 encoder ${width}x$height")
    }

    private fun configureWithFallback(encoder: MediaCodec) {
        val preferredFormat = buildFormat(includeLowLatencyHints = true)
        try {
            encoder.configure(preferredFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "Encoder rejected low-latency hints (${e.message}); retrying standard format")
            val fallbackFormat = buildFormat(includeLowLatencyHints = false)
            encoder.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun buildFormat(includeLowLatencyHints: Boolean): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            // Repeat last frame every 100ms when screen is static so newly attached Receivers get frames immediately.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_AFTER_US)

            if (includeLowLatencyHints) {
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                }
            }
        }
    }

    private fun drainLoop(encoder: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val csd = extractCsdFromFormat(encoder.outputFormat)
                        if (csd != null && csd.isNotEmpty() && !emittedCodecConfig) {
                            emittedCodecConfig = true
                            onPacket(VideoPacket.CodecConfig(ptsUs = 0L, data = csd))
                        }
                    }

                    outIndex >= 0 -> {
                        try {
                            val outBuf = encoder.getOutputBuffer(outIndex)
                            if (outBuf != null && bufferInfo.size > 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val bytes = ByteArray(bufferInfo.size)
                                outBuf.get(bytes)

                                val flags = bufferInfo.flags
                                when {
                                    (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> {
                                        emittedCodecConfig = true
                                        onPacket(VideoPacket.CodecConfig(bufferInfo.presentationTimeUs, bytes))
                                    }

                                    (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 -> {
                                        onPacket(VideoPacket.KeyFrame(bufferInfo.presentationTimeUs, bytes))
                                    }

                                    else -> {
                                        onPacket(VideoPacket.DeltaFrame(bufferInfo.presentationTimeUs, bytes))
                                    }
                                }
                            }
                        } finally {
                            encoder.releaseOutputBuffer(outIndex, false)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Encoder drain loop error: ${e.message}", e)
                onError(e)
            }
        }
    }

    private fun extractCsdFromFormat(format: MediaFormat): ByteArray? {
        val csd0 = format.getByteBuffer("csd-0")
        val csd1 = format.getByteBuffer("csd-1")
        if (csd0 == null && csd1 == null) return null

        val b0 = csd0?.toByteArray() ?: ByteArray(0)
        val b1 = csd1?.toByteArray() ?: ByteArray(0)
        return b0 + b1
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val dup = duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    companion object {
        private const val TAG = "GlassH264Encoder"
        private const val I_FRAME_INTERVAL_SEC = 1
        private const val REPEAT_FRAME_AFTER_US = 100_000L
        private const val DEQUEUE_TIMEOUT_US = 20_000L
    }
}
