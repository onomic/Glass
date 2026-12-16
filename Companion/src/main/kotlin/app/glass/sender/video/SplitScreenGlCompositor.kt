package app.glass.sender.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import app.glass.protocol.GlassConstants
import app.glass.protocol.PaneRect
import app.glass.protocol.SplitLayoutSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class VisualPane {
    PRIMARY,   // Left (Side-by-Side) or Top (Stacked) or Full
    SECONDARY, // Right (Side-by-Side) or Bottom (Stacked)
    PIP,       // Floating 16:9 rounded PiP overlay card above Primary/Secondary
}

/**
 * Zero-copy OpenGL ES 2.0 GPU compositor that stitches up to three independent VirtualDisplays
 * (`Slot 0`, `Slot 1`, `Slot 2`) into floating Car OS rounded window cards (anti-aliased SDF shader,
 * obsidian canvas, clean gutter spacing, active-pane glass rim, and true alpha-blended floating 16:9
 * Picture-in-Picture overlay card) directly into [H264ScreenEncoder]'s hardware Surface.
 */
class SplitScreenGlCompositor(
    private val encoderSurface: Surface,
    initialSpec: SplitLayoutSpec,
    initialTargetFps: Int = 30,
) {
    private val glThread = HandlerThread("glass-gl-compositor").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val released = AtomicBoolean(false)

    @Volatile
    private var targetFps: Int = initialTargetFps.coerceIn(15, 60)

    private var lastSwapTimeNs: Long = 0L
    private var renderScheduled: Boolean = false
    private val scheduledRenderRunnable = Runnable {
        renderScheduled = false
        if (!released.get()) {
            renderFrameLocked()
        }
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesProgram = 0
    private var oesPosLoc = 0
    private var oesTexLoc = 0
    private var oesMatrixLoc = 0
    private var oesSizeLoc = 0
    private var oesRadiusLoc = 0
    private var oesBorderColorLoc = 0
    private var oesBorderWidthLoc = 0
    private var oesBgColorLoc = 0
    private var oesTransparentBgLoc = 0
    private var oesUvStepLoc = 0

    private val slotTexIds = IntArray(SLOT_COUNT)
    private val slotTextures = arrayOfNulls<SurfaceTexture>(SLOT_COUNT)
    private val slotSurfaces = arrayOfNulls<Surface>(SLOT_COUNT)
    private val slotDirty = BooleanArray(SLOT_COUNT)
    private val slotHasFrame = BooleanArray(SLOT_COUNT)
    private val slotMatrices = Array(SLOT_COUNT) { FloatArray(16) }

    @Volatile
    private var currentSpec: SplitLayoutSpec = initialSpec

    @Volatile
    private var primarySlotIndex: Int = 0

    @Volatile
    private var secondarySlotIndex: Int = 1

    @Volatile
    private var pipSlotIndex: Int = -1

    @Volatile
    private var activeVisualPane: VisualPane = VisualPane.PRIMARY

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f,
                )
            )
            position(0)
        }

    fun surfaceForSlot(slot: Int): Surface? =
        if (slot in 0 until SLOT_COUNT) slotSurfaces[slot] else null

    fun setTargetFps(fps: Int) {
        targetFps = fps.coerceIn(15, 60)
    }

    fun start(): Array<Surface> {
        val latch = CountDownLatch(1)
        var initError: Throwable? = null

        glHandler.post {
            try {
                initEglAndGl()
                val spec = currentSpec
                val defaultSizes = arrayOf(
                    spec.primaryDisplayWidth to spec.primaryDisplayHeight,
                    spec.secondaryDisplayWidth to spec.secondaryDisplayHeight,
                    spec.pipDisplayWidth to spec.pipDisplayHeight,
                )
                for (slot in 0 until SLOT_COUNT) {
                    val (w, h) = defaultSizes[slot]
                    val st = SurfaceTexture(slotTexIds[slot]).apply {
                        setDefaultBufferSize(w, h)
                        setOnFrameAvailableListener({
                            slotDirty[slot] = true
                            slotHasFrame[slot] = true
                            schedulePacedRenderLocked()
                        }, glHandler)
                    }
                    slotTextures[slot] = st
                    slotSurfaces[slot] = Surface(st)
                }
                renderFrameLocked()
            } catch (t: Throwable) {
                initError = t
            } finally {
                latch.countDown()
            }
        }

        latch.await(5, TimeUnit.SECONDS)
        initError?.let { throw IllegalStateException("Failed to initialize GL compositor: ${it.message}", it) }

        return Array(SLOT_COUNT) { idx ->
            slotSurfaces[idx] ?: throw IllegalStateException("slot${idx}Surface null after GL init")
        }
    }

    fun updateLayout(
        spec: SplitLayoutSpec,
        primarySlot: Int,
        secondarySlot: Int,
        pipSlot: Int,
        activePane: VisualPane,
    ) {
        if (released.get()) return
        glHandler.post {
            if (released.get()) return@post
            currentSpec = spec
            primarySlotIndex = primarySlot.coerceIn(0, SLOT_COUNT - 1)
            secondarySlotIndex = secondarySlot.coerceIn(0, SLOT_COUNT - 1)
            pipSlotIndex = if (pipSlot in 0 until SLOT_COUNT) pipSlot else -1
            activeVisualPane = activePane

            if (spec.primaryDisplayWidth >= 2 && spec.primaryDisplayHeight >= 2) {
                slotTextures[primarySlotIndex]?.setDefaultBufferSize(
                    spec.primaryDisplayWidth,
                    spec.primaryDisplayHeight,
                )
            }
            if (spec.secondaryRect != null && spec.secondaryDisplayWidth >= 2 && spec.secondaryDisplayHeight >= 2) {
                slotTextures[secondarySlotIndex]?.setDefaultBufferSize(
                    spec.secondaryDisplayWidth,
                    spec.secondaryDisplayHeight,
                )
            }
            if (pipSlotIndex in 0 until SLOT_COUNT) {
                slotTextures[pipSlotIndex]?.setDefaultBufferSize(
                    spec.pipDisplayWidth,
                    spec.pipDisplayHeight,
                )
            }
            renderFrameLocked()
        }
    }

    fun clearSlotFrameState(slot: Int) {
        if (released.get() || slot !in 0 until SLOT_COUNT) return
        glHandler.post {
            if (!released.get()) {
                slotHasFrame[slot] = false
                slotDirty[slot] = false
                renderFrameLocked()
            }
        }
    }

    fun setActiveVisualPane(pane: VisualPane) {
        if (released.get() || activeVisualPane == pane) return
        activeVisualPane = pane
        if (currentSpec.isSplit || currentSpec.hasPip) {
            glHandler.post {
                if (!released.get()) renderFrameLocked()
            }
        }
    }

    fun triggerRedraw() {
        if (released.get()) return
        glHandler.post {
            if (!released.get()) renderFrameLocked()
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                glHandler.removeCallbacks(scheduledRenderRunnable)
                renderScheduled = false
                for (slot in 0 until SLOT_COUNT) {
                    slotTextures[slot]?.setOnFrameAvailableListener(null)
                    runCatching { slotSurfaces[slot]?.release() }
                    runCatching { slotTextures[slot]?.release() }
                    slotSurfaces[slot] = null
                    slotTextures[slot] = null
                }

                if (oesProgram != 0) GLES20.glDeleteProgram(oesProgram)
                if (slotTexIds.any { it != 0 }) {
                    GLES20.glDeleteTextures(SLOT_COUNT, slotTexIds, 0)
                }

                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT,
                    )
                    if (eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    }
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                    }
                    EGL14.eglTerminate(eglDisplay)
                }
            } finally {
                eglDisplay = EGL14.EGL_NO_DISPLAY
                eglContext = EGL14.EGL_NO_CONTEXT
                eglSurface = EGL14.EGL_NO_SURFACE
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        glThread.quitSafely()
    }

    private fun initEglAndGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }

        val version = IntArray(2)
        require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "Unable to init EGL14" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        require(
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
        ) { "Unable to find recordable EGLConfig" }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        require(eglContext != EGL14.EGL_NO_CONTEXT) { "Unable to create EGLContext" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfaceAttribs, 0)
        require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create EGLWindowSurface" }

        require(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed"
        }

        oesProgram = buildProgram(ROUNDED_OES_VERTEX_SHADER, ROUNDED_OES_FRAGMENT_SHADER)
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        oesSizeLoc = GLES20.glGetUniformLocation(oesProgram, "uSize")
        oesRadiusLoc = GLES20.glGetUniformLocation(oesProgram, "uRadius")
        oesBorderColorLoc = GLES20.glGetUniformLocation(oesProgram, "uBorderColor")
        oesBorderWidthLoc = GLES20.glGetUniformLocation(oesProgram, "uBorderWidth")
        oesBgColorLoc = GLES20.glGetUniformLocation(oesProgram, "uBgColor")
        oesTransparentBgLoc = GLES20.glGetUniformLocation(oesProgram, "uTransparentBg")
        oesUvStepLoc = GLES20.glGetUniformLocation(oesProgram, "uUvStep")

        GLES20.glGenTextures(SLOT_COUNT, slotTexIds, 0)
        for (slot in 0 until SLOT_COUNT) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, slotTexIds[slot])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            android.opengl.Matrix.setIdentityM(slotMatrices[slot], 0)
        }
    }

    /**
     * Coalesces multi-display `onFrameAvailable` bursts (e.g., 60 Hz Maps + 60 Hz YouTube PiP = 120 Hz)
     * to the configured [targetFps] so the hardware H.264 encoder is never flooded above its bitrate budget.
     */
    private fun schedulePacedRenderLocked() {
        if (released.get() || renderScheduled) return
        val nowNs = System.nanoTime()
        // Allow a 1.5 ms scheduling slack so 30/60 Hz vsync jitter never halves effective frame rate
        val minIntervalNs = (1_000_000_000L / targetFps.coerceIn(15, 60)) - 1_500_000L
        val elapsedNs = nowNs - lastSwapTimeNs
        if (lastSwapTimeNs == 0L || elapsedNs >= minIntervalNs) {
            renderFrameLocked()
        } else {
            val delayMs = ((minIntervalNs - elapsedNs) / 1_000_000L).coerceAtLeast(1L)
            renderScheduled = true
            glHandler.postDelayed(scheduledRenderRunnable, delayMs)
        }
    }

    private fun renderFrameLocked() {
        if (released.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return
        if (renderScheduled) {
            glHandler.removeCallbacks(scheduledRenderRunnable)
            renderScheduled = false
        }
        lastSwapTimeNs = System.nanoTime()

        for (slot in 0 until SLOT_COUNT) {
            if (slotDirty[slot]) {
                slotDirty[slot] = false
                runCatching {
                    slotTextures[slot]?.updateTexImage()
                    slotTextures[slot]?.getTransformMatrix(slotMatrices[slot])
                }
            }
        }

        val spec = currentSpec
        GLES20.glViewport(0, 0, spec.canvasWidth, spec.canvasHeight)
        GLES20.glDisable(GLES20.GL_BLEND)
        // Deep matte obsidian Car OS backdrop (#06080D) framing every rounded app card & gutter
        GLES20.glClearColor(BG_R, BG_G, BG_B, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val radius = spec.cornerRadiusPx.toFloat()
        val pSlot = primarySlotIndex
        val sSlot = secondarySlotIndex
        val pipSlot = pipSlotIndex

        if (!spec.isSplit) {
            if (slotHasFrame[pSlot]) {
                drawRoundedOesCard(
                    texId = slotTexIds[pSlot],
                    texMatrix = slotMatrices[pSlot],
                    rect = spec.primaryRect,
                    sourceWidth = spec.primaryDisplayWidth,
                    sourceHeight = spec.primaryDisplayHeight,
                    canvasHeight = spec.canvasHeight,
                    radiusPx = radius,
                    activeHighlight = false,
                    isFloatingPip = false,
                )
            }
        } else {
            val secRect = spec.secondaryRect
            if (slotHasFrame[pSlot]) {
                drawRoundedOesCard(
                    texId = slotTexIds[pSlot],
                    texMatrix = slotMatrices[pSlot],
                    rect = spec.primaryRect,
                    sourceWidth = spec.primaryDisplayWidth,
                    sourceHeight = spec.primaryDisplayHeight,
                    canvasHeight = spec.canvasHeight,
                    radiusPx = radius,
                    activeHighlight = activeVisualPane == VisualPane.PRIMARY,
                    isFloatingPip = false,
                )
            }
            if (secRect != null && slotHasFrame[sSlot]) {
                drawRoundedOesCard(
                    texId = slotTexIds[sSlot],
                    texMatrix = slotMatrices[sSlot],
                    rect = secRect,
                    sourceWidth = spec.secondaryDisplayWidth,
                    sourceHeight = spec.secondaryDisplayHeight,
                    canvasHeight = spec.canvasHeight,
                    radiusPx = radius,
                    activeHighlight = activeVisualPane == VisualPane.SECONDARY,
                    isFloatingPip = false,
                )
            }
        }

        // Floating Glass-Native PiP Card drawn ON TOP of Primary/Secondary with transparent rounded corners
        val pipRect = spec.pipRect
        if (pipRect != null && pipSlot in 0 until SLOT_COUNT && slotHasFrame[pipSlot]) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            drawRoundedOesCard(
                texId = slotTexIds[pipSlot],
                texMatrix = slotMatrices[pipSlot],
                rect = pipRect,
                sourceWidth = spec.pipDisplayWidth,
                sourceHeight = spec.pipDisplayHeight,
                canvasHeight = spec.canvasHeight,
                radiusPx = spec.pipCornerRadiusPx.toFloat(),
                activeHighlight = true,
                isFloatingPip = true,
            )
            GLES20.glDisable(GLES20.GL_BLEND)
        }

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, System.nanoTime())
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            Log.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    private fun drawRoundedOesCard(
        texId: Int,
        texMatrix: FloatArray,
        rect: PaneRect,
        sourceWidth: Int,
        sourceHeight: Int,
        canvasHeight: Int,
        radiusPx: Float,
        activeHighlight: Boolean,
        isFloatingPip: Boolean,
    ) {
        val glY = (canvasHeight - rect.y - rect.height).coerceAtLeast(0)
        GLES20.glViewport(rect.x, glY, rect.width, rect.height)
        GLES20.glUseProgram(oesProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(oesMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform2f(oesSizeLoc, rect.width.toFloat(), rect.height.toFloat())
        GLES20.glUniform1f(oesRadiusLoc, radiusPx)
        GLES20.glUniform4f(oesBgColorLoc, BG_R, BG_G, BG_B, 1.0f)
        GLES20.glUniform1f(oesTransparentBgLoc, if (isFloatingPip) 1.0f else 0.0f)
        // Enable crisp 4-tap 2x2 sub-pixel supersampling when downscaling a Phone-DPI VirtualDisplay
        val supersampled = sourceWidth > rect.width * 1.25f || sourceHeight > rect.height * 1.25f
        if (supersampled) {
            GLES20.glUniform2f(
                oesUvStepLoc,
                0.25f / rect.width.coerceAtLeast(1).toFloat(),
                0.25f / rect.height.coerceAtLeast(1).toFloat(),
            )
        } else {
            GLES20.glUniform2f(oesUvStepLoc, 0f, 0f)
        }

        when {
            isFloatingPip -> {
                // Crisp luminous arctic-cyan specular glass rim distinguishing floating PiP above maps
                GLES20.glUniform4f(oesBorderColorLoc, 0.22f, 0.74f, 0.97f, 0.80f)
                GLES20.glUniform1f(oesBorderWidthLoc, 2.5f)
            }
            activeHighlight -> {
                GLES20.glUniform4f(oesBorderColorLoc, 0.22f, 0.74f, 0.97f, 0.52f)
                GLES20.glUniform1f(oesBorderWidthLoc, 2.0f)
            }
            else -> {
                GLES20.glUniform4f(oesBorderColorLoc, 1.0f, 1.0f, 1.0f, 0.13f)
                GLES20.glUniform1f(oesBorderWidthLoc, 1.25f)
            }
        }

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(oesPosLoc)
        GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES20.glEnableVertexAttribArray(oesTexLoc)
        GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(oesPosLoc)
        GLES20.glDisableVertexAttribArray(oesTexLoc)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vShader)
        GLES20.glAttachShader(program, fShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        require(linkStatus[0] != 0) {
            "GL program link failed: ${GLES20.glGetProgramInfoLog(program)}"
        }
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        require(status[0] != 0) {
            "GL shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}"
        }
        return shader
    }

    companion object {
        private const val TAG = "GlassSplitGlComp"
        private const val SLOT_COUNT = 3
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        // #06080D matte obsidian automotive backdrop
        private const val BG_R = 0.0235f
        private const val BG_G = 0.0314f
        private const val BG_B = 0.0510f

        private const val ROUNDED_OES_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform vec2 uSize;
            varying vec2 vBaseUv;
            varying vec2 vTexCoord;
            varying vec2 vLocalPos;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vBaseUv = aTexCoord;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vLocalPos = aTexCoord * uSize;
            }
        """

        private const val ROUNDED_OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexture;
            uniform mat4 uTexMatrix;
            uniform vec2 uSize;
            uniform vec2 uUvStep;
            uniform float uRadius;
            uniform vec4 uBorderColor;
            uniform float uBorderWidth;
            uniform vec4 uBgColor;
            uniform float uTransparentBg;
            varying vec2 vBaseUv;
            varying vec2 vTexCoord;
            varying vec2 vLocalPos;
            void main() {
                vec2 halfSize = uSize * 0.5;
                vec2 p = vLocalPos - halfSize;
                vec2 q = abs(p) - (halfSize - vec2(uRadius));
                float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;

                float cardAlpha = 1.0 - smoothstep(-0.75, 0.75, dist);
                vec3 texRgb;
                if (uUvStep.x > 0.0) {
                    vec2 uv0 = clamp(vBaseUv + vec2(-uUvStep.x, -uUvStep.y), 0.001, 0.999);
                    vec2 uv1 = clamp(vBaseUv + vec2( uUvStep.x, -uUvStep.y), 0.001, 0.999);
                    vec2 uv2 = clamp(vBaseUv + vec2(-uUvStep.x,  uUvStep.y), 0.001, 0.999);
                    vec2 uv3 = clamp(vBaseUv + vec2( uUvStep.x,  uUvStep.y), 0.001, 0.999);
                    vec3 c0 = texture2D(uTexture, (uTexMatrix * vec4(uv0, 0.0, 1.0)).xy).rgb;
                    vec3 c1 = texture2D(uTexture, (uTexMatrix * vec4(uv1, 0.0, 1.0)).xy).rgb;
                    vec3 c2 = texture2D(uTexture, (uTexMatrix * vec4(uv2, 0.0, 1.0)).xy).rgb;
                    vec3 c3 = texture2D(uTexture, (uTexMatrix * vec4(uv3, 0.0, 1.0)).xy).rgb;
                    texRgb = (c0 + c1 + c2 + c3) * 0.25;
                } else {
                    texRgb = texture2D(uTexture, vTexCoord).rgb;
                }

                float rimMask = smoothstep(-uBorderWidth - 0.55, -uBorderWidth + 0.45, dist);
                vec3 cardRgb = mix(texRgb, uBorderColor.rgb, rimMask * uBorderColor.a);

                if (uTransparentBg > 0.5) {
                    gl_FragColor = vec4(cardRgb, cardAlpha);
                } else {
                    vec3 outRgb = mix(uBgColor.rgb, cardRgb, cardAlpha);
                    gl_FragColor = vec4(outRgb, 1.0);
                }
            }
        """
    }
}
