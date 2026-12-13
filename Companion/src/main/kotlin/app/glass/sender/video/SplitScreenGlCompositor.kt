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
}

/**
 * Zero-copy OpenGL ES 2.0 GPU compositor that stitches Slot 0 and Slot 1 VirtualDisplays
 * into floating Car OS rounded window cards (anti-aliased SDF shader, obsidian canvas,
 * clean gutter spacing, and luminous active-pane glass rim) for Full, Side-by-Side, and
 * Stacked Top/Bottom layouts directly into [H264ScreenEncoder]'s hardware Surface.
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
    private var oesSizeLoc = 0
    private var oesRadiusLoc = 0
    private var oesBorderColorLoc = 0
    private var oesBorderWidthLoc = 0
    private var oesBgColorLoc = 0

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
    private var activeVisualPane: VisualPane = VisualPane.PRIMARY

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
                val pRect = spec.primaryRect
                val sRect = spec.secondaryRect
                val s0Tex = SurfaceTexture(slot0TexId).apply {
                    setDefaultBufferSize(pRect.width, pRect.height)
                    setOnFrameAvailableListener({
                        slot0Dirty = true
                        slot0HasFrame = true
                        renderFrameLocked()
                    }, glHandler)
                }
                val s1Tex = SurfaceTexture(slot1TexId).apply {
                    val initW = sRect?.width ?: maxOf(2, (spec.canvasWidth / 2) and 1.inv())
                    val initH = sRect?.height ?: pRect.height
                    setDefaultBufferSize(initW, initH)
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

            val primary = spec.primaryRect
            val secondary = spec.secondaryRect

            val slot0Rect = if (!isSwapped) primary else secondary
            val slot1Rect = if (!isSwapped) secondary else primary

            if (slot0Rect != null && slot0Rect.width >= 2 && slot0Rect.height >= 2) {
                slot0Texture?.setDefaultBufferSize(slot0Rect.width, slot0Rect.height)
            }
            if (slot1Rect != null && slot1Rect.width >= 2 && slot1Rect.height >= 2) {
                slot1Texture?.setDefaultBufferSize(slot1Rect.width, slot1Rect.height)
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

        oesProgram = buildProgram(ROUNDED_OES_VERTEX_SHADER, ROUNDED_OES_FRAGMENT_SHADER)
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        oesSizeLoc = GLES20.glGetUniformLocation(oesProgram, "uSize")
        oesRadiusLoc = GLES20.glGetUniformLocation(oesProgram, "uRadius")
        oesBorderColorLoc = GLES20.glGetUniformLocation(oesProgram, "uBorderColor")
        oesBorderWidthLoc = GLES20.glGetUniformLocation(oesProgram, "uBorderWidth")
        oesBgColorLoc = GLES20.glGetUniformLocation(oesProgram, "uBgColor")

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
        // Deep matte obsidian Car OS backdrop (#06080D) framing every rounded app card & gutter
        GLES20.glClearColor(BG_R, BG_G, BG_B, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val primaryTex = if (!swapped) slot0TexId else slot1TexId
        val primaryMtx = if (!swapped) slot0Matrix else slot1Matrix
        val primaryReady = if (!swapped) slot0HasFrame else slot1HasFrame

        val radius = spec.cornerRadiusPx.toFloat()

        if (!spec.isSplit) {
            if (primaryReady) {
                drawRoundedOesCard(
                    texId = primaryTex,
                    texMatrix = primaryMtx,
                    rect = spec.primaryRect,
                    canvasHeight = spec.canvasHeight,
                    radiusPx = radius,
                    activeHighlight = false,
                )
            }
        } else {
            val secRect = spec.secondaryRect
            val secTex = if (!swapped) slot1TexId else slot0TexId
            val secMtx = if (!swapped) slot1Matrix else slot0Matrix
            val secReady = if (!swapped) slot1HasFrame else slot0HasFrame

            if (primaryReady) {
                drawRoundedOesCard(
                    texId = primaryTex,
                    texMatrix = primaryMtx,
                    rect = spec.primaryRect,
                    canvasHeight = spec.canvasHeight,
                    radiusPx = radius,
                    activeHighlight = activeVisualPane == VisualPane.PRIMARY,
                )
            }
            if (secRect != null && secReady) {
                drawRoundedOesCard(
                    texId = secTex,
                    texMatrix = secMtx,
                    rect = secRect,
                    canvasHeight = spec.canvasHeight,
                    radiusPx = radius,
                    activeHighlight = activeVisualPane == VisualPane.SECONDARY,
                )
            }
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
        canvasHeight: Int,
        radiusPx: Float,
        activeHighlight: Boolean,
    ) {
        // Convert top-down PaneRect Y to OpenGL bottom-up viewport Y
        val glY = (canvasHeight - rect.y - rect.height).coerceAtLeast(0)
        GLES20.glViewport(rect.x, glY, rect.width, rect.height)
        GLES20.glUseProgram(oesProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(oesMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform2f(oesSizeLoc, rect.width.toFloat(), rect.height.toFloat())
        GLES20.glUniform1f(oesRadiusLoc, radiusPx)
        GLES20.glUniform4f(oesBgColorLoc, BG_R, BG_G, BG_B, 1.0f)

        if (activeHighlight) {
            // Subtle arctic-cyan glass rim around the focused split card
            GLES20.glUniform4f(oesBorderColorLoc, 0.22f, 0.74f, 0.97f, 0.52f)
            GLES20.glUniform1f(oesBorderWidthLoc, 2.0f)
        } else {
            // Whisper-subtle specular hairline rim like Apple CarPlay / Coolwalk cards
            GLES20.glUniform4f(oesBorderColorLoc, 1.0f, 1.0f, 1.0f, 0.13f)
            GLES20.glUniform1f(oesBorderWidthLoc, 1.25f)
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
            varying vec2 vTexCoord;
            varying vec2 vLocalPos;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vLocalPos = aTexCoord * uSize;
            }
        """

        private const val ROUNDED_OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexture;
            uniform vec2 uSize;
            uniform float uRadius;
            uniform vec4 uBorderColor;
            uniform float uBorderWidth;
            uniform vec4 uBgColor;
            varying vec2 vTexCoord;
            varying vec2 vLocalPos;
            void main() {
                vec2 halfSize = uSize * 0.5;
                vec2 p = vLocalPos - halfSize;
                vec2 q = abs(p) - (halfSize - vec2(uRadius));
                float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;

                float cardAlpha = 1.0 - smoothstep(-0.75, 0.75, dist);
                vec3 texRgb = texture2D(uTexture, vTexCoord).rgb;

                float rimMask = smoothstep(-uBorderWidth - 0.55, -uBorderWidth + 0.45, dist);
                vec3 cardRgb = mix(texRgb, uBorderColor.rgb, rimMask * uBorderColor.a);

                vec3 outRgb = mix(uBgColor.rgb, cardRgb, cardAlpha);
                gl_FragColor = vec4(outRgb, 1.0);
            }
        """
    }
}
