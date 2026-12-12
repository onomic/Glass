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
import app.glass.protocol.SplitLayoutSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class VisualPane {
    LEFT,
    RIGHT,
}

/**
 * Zero-copy OpenGL ES 2.0 GPU compositor that stitches Slot 0 and Slot 1 VirtualDisplays
 * side-by-side (Full / 50-50 / 60-40, with instant pane swap & subtle active-focus accent)
 * directly into [H264ScreenEncoder]'s hardware input [Surface].
 */
class SplitScreenGlCompositor(
    private val encoderSurface: Surface,
    initialSpec: SplitLayoutSpec,
) {
    private val glThread = HandlerThread("glass-gl-compositor").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val released = AtomicBoolean(false)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesProgram = 0
    private var oesPosLoc = 0
    private var oesTexLoc = 0
    private var oesMatrixLoc = 0

    private var solidProgram = 0
    private var solidPosLoc = 0
    private var solidColorLoc = 0

    private var slot0TexId = 0
    private var slot1TexId = 0
    private var slot0Texture: SurfaceTexture? = null
    private var slot1Texture: SurfaceTexture? = null

    @Volatile
    var slot0Surface: Surface? = null
        private set

    @Volatile
    var slot1Surface: Surface? = null
        private set

    private var slot0Dirty = false
    private var slot1Dirty = false
    private var slot0HasFrame = false
    private var slot1HasFrame = false

    private val slot0Matrix = FloatArray(16)
    private val slot1Matrix = FloatArray(16)

    @Volatile
    private var currentSpec: SplitLayoutSpec = initialSpec

    @Volatile
    private var swapped: Boolean = false

    @Volatile
    private var activeVisualPane: VisualPane = VisualPane.LEFT

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            // (x, y, u, v) triangle strip covering NDC [-1, 1]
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

    fun start(): Pair<Surface, Surface> {
        val latch = CountDownLatch(1)
        var initError: Throwable? = null

        glHandler.post {
            try {
                initEglAndGl()
                val spec = currentSpec
                val s0Tex = SurfaceTexture(slot0TexId).apply {
                    setDefaultBufferSize(spec.leftWidth, spec.canvasHeight)
                    setOnFrameAvailableListener({
                        slot0Dirty = true
                        slot0HasFrame = true
                        renderFrameLocked()
                    }, glHandler)
                }
                val s1Tex = SurfaceTexture(slot1TexId).apply {
                    val initRightW = if (spec.rightWidth > 0) spec.rightWidth else (spec.canvasWidth / 2).coerceAtLeast(2)
                    setDefaultBufferSize(initRightW, spec.canvasHeight)
                    setOnFrameAvailableListener({
                        slot1Dirty = true
                        slot1HasFrame = true
                        renderFrameLocked()
                    }, glHandler)
                }
                slot0Texture = s0Tex
                slot1Texture = s1Tex
                slot0Surface = Surface(s0Tex)
                slot1Surface = Surface(s1Tex)
                renderFrameLocked()
            } catch (t: Throwable) {
                initError = t
            } finally {
                latch.countDown()
            }
        }

        latch.await(5, TimeUnit.SECONDS)
        initError?.let { throw IllegalStateException("Failed to initialize GL compositor: ${it.message}", it) }

        val s0 = slot0Surface ?: throw IllegalStateException("slot0Surface null after GL init")
        val s1 = slot1Surface ?: throw IllegalStateException("slot1Surface null after GL init")
        return s0 to s1
    }

    fun updateLayout(spec: SplitLayoutSpec, isSwapped: Boolean, activePane: VisualPane) {
        if (released.get()) return
        glHandler.post {
            if (released.get()) return@post
            currentSpec = spec
            swapped = isSwapped
            activeVisualPane = activePane

            val slot0W = if (!isSwapped || !spec.isSplit) spec.leftWidth else spec.rightWidth
            val slot1W = if (!isSwapped) spec.rightWidth else spec.leftWidth

            if (slot0W >= 2) {
                slot0Texture?.setDefaultBufferSize(slot0W, spec.canvasHeight)
            }
            if (slot1W >= 2) {
                slot1Texture?.setDefaultBufferSize(slot1W, spec.canvasHeight)
            }
            renderFrameLocked()
        }
    }

    fun setActiveVisualPane(pane: VisualPane) {
        if (released.get() || activeVisualPane == pane) return
        activeVisualPane = pane
        if (currentSpec.isSplit) {
            glHandler.post {
                if (!released.get()) renderFrameLocked()
            }
        }
    }

    /**
     * Pushes a fresh GPU frame into MediaCodec (ensures Qualcomm Surface encoders emit an
     * immediate IDR sync frame when requested even on a static screen).
     */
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
                slot0Texture?.setOnFrameAvailableListener(null)
                slot1Texture?.setOnFrameAvailableListener(null)
                runCatching { slot0Surface?.release() }
                runCatching { slot1Surface?.release() }
                runCatching { slot0Texture?.release() }
                runCatching { slot1Texture?.release() }
                slot0Surface = null
                slot1Surface = null
                slot0Texture = null
                slot1Texture = null

                if (oesProgram != 0) GLES20.glDeleteProgram(oesProgram)
                if (solidProgram != 0) GLES20.glDeleteProgram(solidProgram)
                if (slot0TexId != 0 || slot1TexId != 0) {
                    GLES20.glDeleteTextures(2, intArrayOf(slot0TexId, slot1TexId), 0)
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

        oesProgram = buildProgram(OES_VERTEX_SHADER, OES_FRAGMENT_SHADER)
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")

        solidProgram = buildProgram(SOLID_VERTEX_SHADER, SOLID_FRAGMENT_SHADER)
        solidPosLoc = GLES20.glGetAttribLocation(solidProgram, "aPosition")
        solidColorLoc = GLES20.glGetUniformLocation(solidProgram, "uColor")

        val texIds = IntArray(2)
        GLES20.glGenTextures(2, texIds, 0)
        slot0TexId = texIds[0]
        slot1TexId = texIds[1]
        for (id in texIds) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        android.opengl.Matrix.setIdentityM(slot0Matrix, 0)
        android.opengl.Matrix.setIdentityM(slot1Matrix, 0)
    }

    private fun renderFrameLocked() {
        if (released.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return

        if (slot0Dirty) {
            slot0Dirty = false
            runCatching {
                slot0Texture?.updateTexImage()
                slot0Texture?.getTransformMatrix(slot0Matrix)
            }
        }
        if (slot1Dirty) {
            slot1Dirty = false
            runCatching {
                slot1Texture?.updateTexImage()
                slot1Texture?.getTransformMatrix(slot1Matrix)
            }
        }

        val spec = currentSpec
        GLES20.glViewport(0, 0, spec.canvasWidth, spec.canvasHeight)
        // Obsidian glass clear color (#060A10) also forms the 4px divider in Split Mode.
        GLES20.glClearColor(0.024f, 0.039f, 0.063f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (!spec.isSplit) {
            if (slot0HasFrame) {
                drawOesTexture(slot0TexId, slot0Matrix, 0, 0, spec.canvasWidth, spec.canvasHeight)
            }
        } else {
            val leftTex = if (!swapped) slot0TexId else slot1TexId
            val leftMtx = if (!swapped) slot0Matrix else slot1Matrix
            val leftReady = if (!swapped) slot0HasFrame else slot1HasFrame

            val rightTex = if (!swapped) slot1TexId else slot0TexId
            val rightMtx = if (!swapped) slot1Matrix else slot0Matrix
            val rightReady = if (!swapped) slot1HasFrame else slot0HasFrame

            if (leftReady) {
                drawOesTexture(leftTex, leftMtx, 0, 0, spec.leftWidth, spec.canvasHeight)
            }
            if (rightReady) {
                drawOesTexture(rightTex, rightMtx, spec.rightStartX, 0, spec.rightWidth, spec.canvasHeight)
            }

            // Subtle 1px hairline divider sheen down the center
            drawSolidRect(
                x = spec.leftWidth + (spec.dividerWidth / 2),
                y = 0,
                w = 1,
                h = spec.canvasHeight,
                r = 0.22f,
                g = 0.30f,
                b = 0.42f,
            )

            // Whisper-thin 3px arctic-cyan focus bar at the very top of the active pane
            // (OpenGL y=0 is bottom, so top strip is y = canvasHeight - 3)
            val focusX = if (activeVisualPane == VisualPane.LEFT) 0 else spec.rightStartX
            val focusW = if (activeVisualPane == VisualPane.LEFT) spec.leftWidth else spec.rightWidth
            drawSolidRect(
                x = focusX,
                y = (spec.canvasHeight - FOCUS_BAR_HEIGHT_PX).coerceAtLeast(0),
                w = focusW,
                h = FOCUS_BAR_HEIGHT_PX,
                r = 0.22f,
                g = 0.74f,
                b = 0.97f,
            )
        }

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, System.nanoTime())
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            Log.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    private fun drawOesTexture(
        texId: Int,
        texMatrix: FloatArray,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
    ) {
        GLES20.glViewport(x, y, w, h)
        GLES20.glUseProgram(oesProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(oesMatrixLoc, 1, false, texMatrix, 0)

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

    private fun drawSolidRect(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        r: Float,
        g: Float,
        b: Float,
    ) {
        GLES20.glViewport(x, y, w, h)
        GLES20.glUseProgram(solidProgram)
        GLES20.glUniform4f(solidColorLoc, r, g, b, 1.0f)

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(solidPosLoc)
        GLES20.glVertexAttribPointer(solidPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(solidPosLoc)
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
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val FOCUS_BAR_HEIGHT_PX = 3

        private const val OES_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val SOLID_VERTEX_SHADER = """
            attribute vec2 aPosition;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val SOLID_FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 uColor;
            void main() {
                gl_FragColor = uColor;
            }
        """
    }
}
