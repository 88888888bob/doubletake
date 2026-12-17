package dev.doubletake.android.capture

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GlSurfaceRenderer(
    private val encoderInputSurface: Surface,
    private val encoderWidth: Int,
    private val encoderHeight: Int,
    private val onError: (Throwable) -> Unit,
) : SurfaceTexture.OnFrameAvailableListener {

    companion object {
        private const val TAG = "GlSurfaceRenderer"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private val FULL_QUAD_COORDS = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f,
        )

        private val FULL_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )
    }

    private val released = AtomicBoolean(false)
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWidth: Int = 0
    private var previewHeight: Int = 0

    private var programId: Int = 0
    private var uMvpMatrixLoc: Int = -1
    private var uTexMatrixLoc: Int = -1
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var textureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null

    private val vertexBuf: FloatBuffer = createFloatBuffer(FULL_QUAD_COORDS)
    private val texCoordBuf: FloatBuffer = createFloatBuffer(FULL_TEX_COORDS)
    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    @Volatile
    private var srcWidth: Int = encoderWidth
    @Volatile
    private var srcHeight: Int = encoderHeight
    @Volatile
    private var sensorOrientation: Int = 90
    @Volatile
    private var isFrontCamera: Boolean = false
    @Volatile
    private var displayRotationDegrees: Int = 0
    @Volatile
    private var userRotationDegrees: Int = 0

    fun startAndCreateSurfaceTexture(defaultBufW: Int, defaultBufH: Int): SurfaceTexture {
        val thread = HandlerThread("doubletake-gl").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        val latch = CountDownLatch(1)
        var initError: Throwable? = null
        var createdSt: SurfaceTexture? = null

        handler.post {
            try {
                initEgl()
                initShaders()
                textureId = createExternalTexture()
                val st = SurfaceTexture(textureId).apply {
                    setDefaultBufferSize(defaultBufW, defaultBufH)
                    setOnFrameAvailableListener(this@GlSurfaceRenderer, handler)
                }
                surfaceTexture = st
                createdSt = st
            } catch (t: Throwable) {
                initError = t
            } finally {
                latch.countDown()
            }
        }

        if (!latch.await(3, TimeUnit.SECONDS)) {
            release()
            throw IllegalStateException("timed out initializing GlSurfaceRenderer")
        }
        initError?.let {
            release()
            throw it
        }
        return createdSt ?: throw IllegalStateException("SurfaceTexture creation failed")
    }

    fun updateCameraParams(
        width: Int,
        height: Int,
        sensorOrientation: Int,
        isFrontCamera: Boolean,
    ) {
        this.srcWidth = width.coerceAtLeast(2)
        this.srcHeight = height.coerceAtLeast(2)
        this.sensorOrientation = sensorOrientation
        this.isFrontCamera = isFrontCamera
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            runCatching {
                surfaceTexture?.setDefaultBufferSize(this.srcWidth, this.srcHeight)
            }
            latch.countDown()
        }
        if (posted) {
            runCatching { latch.await(500, TimeUnit.MILLISECONDS) }
        }
    }

    fun updateDeviceRotation(displayRotationDegrees: Int) {
        this.displayRotationDegrees = ((displayRotationDegrees % 360) + 360) % 360
    }

    fun updateUserRotation(userRotationDegrees: Int) {
        this.userRotationDegrees = ((userRotationDegrees % 360) + 360) % 360
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        if (released.get() || width <= 0 || height <= 0 || !surface.isValid) return
        glHandler?.post {
            if (released.get() || !surface.isValid) return@post
            destroyPreviewSurfaceOnGlThread()
            runCatching {
                val cfg = eglConfig ?: return@runCatching
                val attribs = intArrayOf(EGL14.EGL_NONE)
                val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attribs, 0)
                if (eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                    previewEglSurface = eglSurface
                    previewWidth = width
                    previewHeight = height
                }
            }.onFailure {
                Log.w(TAG, "attachPreviewSurface failed: ${it.message}")
            }
        }
    }

    fun detachPreviewSurface() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            destroyPreviewSurfaceOnGlThread()
            latch.countDown()
        }
        if (posted) {
            runCatching { latch.await(400, TimeUnit.MILLISECONDS) }
        }
    }

    override fun onFrameAvailable(st: SurfaceTexture) {
        if (released.get()) return
        try {
            if (!makeCurrent(encoderEglSurface)) return
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)

            val rotationDeg = computeClockwiseRotation()
            drawToSurface(
                dstW = encoderWidth,
                dstH = encoderHeight,
                cwRotation = rotationDeg,
                mirrorHorizontal = false,
            )
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, st.timestamp)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)

            val prevSurf = previewEglSurface
            if (prevSurf != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0) {
                if (makeCurrent(prevSurf)) {
                    drawToSurface(
                        dstW = previewWidth,
                        dstH = previewHeight,
                        cwRotation = rotationDeg,
                        mirrorHorizontal = isFrontCamera,
                    )
                    EGL14.eglSwapBuffers(eglDisplay, prevSurf)
                }
            }
        } catch (t: Throwable) {
            if (!released.get()) {
                Log.e(TAG, "render frame failed", t)
                onError(t)
            }
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val handler = glHandler
        val latch = CountDownLatch(1)
        val posted = handler?.post {
            releaseOnGlThread()
            latch.countDown()
        } ?: false
        if (posted) {
            runCatching { latch.await(1, TimeUnit.SECONDS) }
        }
        glThread?.quitSafely()
        runCatching { glThread?.join(500) }
        glThread = null
        glHandler = null
        Log.i(TAG, "GlSurfaceRenderer released")
    }

    // Camera2 HAL sets buffer transform on SurfaceTexture so texMatrix already aligns
    // frames to the device's natural portrait orientation (displayRotationDegrees = 0).
    // Compensate additional device orientation plus manual user rotation.
    private fun computeClockwiseRotation(): Int = (displayRotationDegrees + userRotationDegrees) % 360

    private fun drawToSurface(
        dstW: Int,
        dstH: Int,
        cwRotation: Int,
        mirrorHorizontal: Boolean,
    ) {
        GLES20.glViewport(0, 0, dstW, dstH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // Base portrait orientation already swaps srcWidth/srcHeight when sensorOrientation is 90/270.
        val sensorSwaps = sensorOrientation == 90 || sensorOrientation == 270
        val naturalW = (if (sensorSwaps) srcHeight else srcWidth).toFloat()
        val naturalH = (if (sensorSwaps) srcWidth else srcHeight).toFloat()
        val rotatedSwap = cwRotation == 90 || cwRotation == 270
        val effW = if (rotatedSwap) naturalH else naturalW
        val effH = if (rotatedSwap) naturalW else naturalH
        val srcAspect = effW / effH.coerceAtLeast(1f)
        val dstAspect = dstW.toFloat() / dstH.toFloat().coerceAtLeast(1f)

        val scaleX: Float
        val scaleY: Float
        if (srcAspect > dstAspect) {
            scaleX = 1f
            scaleY = dstAspect / srcAspect
        } else {
            scaleX = srcAspect / dstAspect
            scaleY = 1f
        }

        val rotateMat = FloatArray(16)
        Matrix.setIdentityM(rotateMat, 0)
        Matrix.rotateM(rotateMat, 0, -cwRotation.toFloat(), 0f, 0f, 1f)

        val scaleMat = FloatArray(16)
        Matrix.setIdentityM(scaleMat, 0)
        Matrix.scaleM(
            scaleMat,
            0,
            if (mirrorHorizontal) -scaleX else scaleX,
            scaleY,
            1f,
        )
        Matrix.multiplyMM(mvpMatrix, 0, scaleMat, 0, rotateMat, 0)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)

        vertexBuf.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)

        texCoordBuf.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glUseProgram(0)
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw IllegalStateException("unable to get EGL14 display")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw IllegalStateException("unable to initialize EGL14")
        }

        val attribList = intArrayOf(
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
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0) ||
            numConfigs[0] <= 0 ||
            configs[0] == null
        ) {
            throw IllegalStateException("unable to find RGB888+recordable ES2 EGLConfig")
        }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        checkEglError("eglCreateContext")

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        encoderEglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            eglConfig,
            encoderInputSurface,
            surfaceAttribs,
            0,
        )
        checkEglError("eglCreateWindowSurface")

        if (!makeCurrent(encoderEglSurface)) {
            throw IllegalStateException("eglMakeCurrent failed for encoder surface")
        }
    }

    private fun initShaders() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] != GLES20.GL_TRUE) {
            val info = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("GL program link failed: $info")
        }
        programId = prog
        uMvpMatrixLoc = GLES20.glGetUniformLocation(prog, "uMvpMatrix")
        uTexMatrixLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix")
        aPositionLoc = GLES20.glGetAttribLocation(prog, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(prog, "aTexCoord")
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val info = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("shader compile failed: $info")
        }
        return shader
    }

    private fun createExternalTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val texId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return texId
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || surface == EGL14.EGL_NO_SURFACE) return false
        return EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
    }

    private fun destroyPreviewSurfaceOnGlThread() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                makeCurrent(encoderEglSurface)
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            }
            previewEglSurface = EGL14.EGL_NO_SURFACE
            previewWidth = 0
            previewHeight = 0
        }
    }

    private fun releaseOnGlThread() {
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null

        destroyPreviewSurfaceOnGlThread()

        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun checkEglError(op: String) {
        val error = EGL14.eglGetError()
        if (error != EGL14.EGL_SUCCESS) {
            throw IllegalStateException("$op failed: EGL error 0x${Integer.toHexString(error)}")
        }
    }

    private fun createFloatBuffer(coords: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(coords)
            .apply { position(0) }
    }
}
