package dev.doubletake.android.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CameraLocalPreview(
    context: Context,
    private val onStatusChanged: (active: Boolean, statusText: String) -> Unit,
) {
    companion object {
        private const val TAG = "CameraLocalPreview"
        private const val MAX_PREVIEW_LONG_SIDE = 1280
        private const val MAX_PREVIEW_SHORT_SIDE = 720
    }

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val stateLock = Any()
    private val stopping = AtomicBoolean(false)
    private var previewThread: HandlerThread? = null
    private var previewHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeSurface: Surface? = null

    @Volatile
    private var activeCameraId: String = ""
    @Volatile
    private var activeCameraLabel: String = ""
    @Volatile
    private var previewSize: Size = Size(1280, 720)
    @Volatile
    private var sensorOrientation: Int = 90
    @Volatile
    private var isFrontCamera: Boolean = false
    @Volatile
    private var generation: Int = 0

    @SuppressLint("MissingPermission")
    fun start(
        cameraId: String,
        cameraLabel: String,
        textureView: TextureView,
        mirrored: Boolean,
    ) {
        val surfaceTexture = textureView.surfaceTexture ?: return
        val viewWidth = textureView.width
        val viewHeight = textureView.height
        if (viewWidth <= 0 || viewHeight <= 0 || cameraId.isBlank()) return

        stopBlocking()
        stopping.set(false)

        val currentGen: Int
        val handler: Handler
        synchronized(stateLock) {
            generation += 1
            currentGen = generation
            val thread = HandlerThread("doubletake-preview").apply { start() }
            previewThread = thread
            handler = Handler(thread.looper)
            previewHandler = handler
        }

        activeCameraId = cameraId
        activeCameraLabel = cameraLabel.ifBlank { cameraId }
        notifyStatus(false, "正在打开预览: $activeCameraLabel...")

        handler.post {
            if (stopping.get() || currentGen != generation) return@post
            try {
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?: throw IllegalStateException("missing stream configuration map")
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                isFrontCamera = facing == CameraCharacteristics.LENS_FACING_FRONT

                val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
                val chosen = choosePreviewSize(sizes)
                previewSize = chosen
                surfaceTexture.setDefaultBufferSize(chosen.width, chosen.height)

                applyTransformOnMain(textureView, viewWidth, viewHeight, mirrored)

                Log.i(
                    TAG,
                    "opening local preview camera=$cameraId size=${chosen.width}x${chosen.height} " +
                        "sensorOrient=$sensorOrientation front=$isFrontCamera",
                )

                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (stopping.get() || currentGen != generation) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                            createPreviewSession(camera, surfaceTexture, textureView, mirrored, currentGen, handler)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            Log.w(TAG, "preview camera disconnected: ${camera.id}")
                            runCatching { camera.close() }
                            if (cameraDevice === camera) {
                                cameraDevice = null
                            }
                            if (!stopping.get() && currentGen == generation) {
                                notifyStatus(false, "摄像头连接已断开")
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "preview camera error id=${camera.id} code=$error")
                            runCatching { camera.close() }
                            if (cameraDevice === camera) {
                                cameraDevice = null
                            }
                            if (!stopping.get() && currentGen == generation) {
                                notifyStatus(false, "预览不可用 (错误码 $error)")
                            }
                        }
                    },
                    handler,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "failed to start local preview for camera=$cameraId", t)
                if (!stopping.get() && currentGen == generation) {
                    notifyStatus(false, "预览不可用: ${t.message ?: "启动失败"}")
                }
            }
        }
    }

    fun updateTransform(textureView: TextureView, mirrored: Boolean) {
        if (textureView.width <= 0 || textureView.height <= 0) return
        applyTransformOnMain(textureView, textureView.width, textureView.height, mirrored)
    }

    fun stopBlocking() {
        stopping.set(true)
        val handler: Handler?
        val thread: HandlerThread?
        synchronized(stateLock) {
            generation += 1
            handler = previewHandler
            thread = previewThread
            previewHandler = null
            previewThread = null
        }

        if (handler != null) {
            val latch = CountDownLatch(1)
            val posted = handler.post {
                closeCameraOnThread()
                latch.countDown()
            }
            if (posted) {
                runCatching { latch.await(1200, TimeUnit.MILLISECONDS) }
            }
        } else {
            closeCameraOnThread()
        }

        thread?.quitSafely()
        runCatching { thread?.join(600) }
        notifyStatus(false, "等待摄像头就绪")
        Log.d(TAG, "local camera preview stopped")
    }

    private fun createPreviewSession(
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        textureView: TextureView,
        mirrored: Boolean,
        expectedGen: Int,
        handler: Handler,
    ) {
        val surface = Surface(surfaceTexture)
        activeSurface = surface
        val executor = Executor { cmd -> handler.post(cmd) }

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (stopping.get() || expectedGen != generation || cameraDevice !== camera) {
                    runCatching { session.close() }
                    return
                }
                captureSession = session
                runCatching {
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }.build()
                    session.setRepeatingRequest(req, null, handler)
                    applyTransformOnMain(textureView, textureView.width, textureView.height, mirrored)
                    notifyStatus(
                        true,
                        "预览中: $activeCameraLabel (${previewSize.width}×${previewSize.height})",
                    )
                }.onFailure { err ->
                    Log.e(TAG, "preview setRepeatingRequest failed", err)
                    notifyStatus(false, "预览启动失败: ${err.message}")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "preview session configure failed")
                if (!stopping.get() && expectedGen == generation) {
                    notifyStatus(false, "预览配置失败")
                }
            }
        }

        runCatching {
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface)),
                executor,
                callback,
            )
            camera.createCaptureSession(cfg)
        }.onFailure { err ->
            Log.e(TAG, "createCaptureSession failed", err)
            if (!stopping.get() && expectedGen == generation) {
                notifyStatus(false, "预览创建失败: ${err.message}")
            }
        }
    }

    private fun closeCameraOnThread() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { activeSurface?.release() }
        activeSurface = null
    }

    private fun applyTransformOnMain(
        textureView: TextureView,
        viewWidth: Int,
        viewHeight: Int,
        mirrored: Boolean,
    ) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val displayRotation = getDisplayRotation(textureView)
        val sensorSwaps = sensorOrientation == 90 || sensorOrientation == 270
        val naturalW = if (sensorSwaps) previewSize.height.toFloat() else previewSize.width.toFloat()
        val naturalH = if (sensorSwaps) previewSize.width.toFloat() else previewSize.height.toFloat()
        val windowSwaps = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
        val contentW = if (windowSwaps) naturalH else naturalW
        val contentH = if (windowSwaps) naturalW else naturalH

        val matrix = Matrix()
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f

        // Fit content aspect ratio cleanly inside the TextureView bounds without stretching.
        val scale = minOf(viewWidth / contentW.coerceAtLeast(1f), viewHeight / contentH.coerceAtLeast(1f))
        val targetW = contentW * scale
        val targetH = contentH * scale
        matrix.postScale(targetW / viewWidth.toFloat(), targetH / viewHeight.toFloat(), centerX, centerY)

        when (displayRotation) {
            Surface.ROTATION_90 -> matrix.postRotate(-90f, centerX, centerY)
            Surface.ROTATION_270 -> matrix.postRotate(90f, centerX, centerY)
            Surface.ROTATION_180 -> matrix.postRotate(180f, centerX, centerY)
        }

        if (mirrored) {
            matrix.postScale(-1f, 1f, centerX, centerY)
        }

        mainHandler.post {
            if (!stopping.get()) {
                textureView.setTransform(matrix)
            }
        }
    }

    private fun getDisplayRotation(textureView: TextureView): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            textureView.display?.let { return it.rotation }
        }
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        return wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    private fun choosePreviewSize(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        val bounded = sizes.filter {
            maxOf(it.width, it.height) <= MAX_PREVIEW_LONG_SIDE &&
                minOf(it.width, it.height) <= MAX_PREVIEW_SHORT_SIDE
        }.ifEmpty { sizes.toList() }

        return bounded.minByOrNull { s ->
            val longSide = maxOf(s.width, s.height)
            val shortSide = minOf(s.width, s.height)
            val aspectDiff = abs((longSide.toDouble() / shortSide.coerceAtLeast(1)) - (16.0 / 9.0))
            val areaDiff = abs(longSide * shortSide - 1280 * 720)
            (aspectDiff * 1_000_000.0).toLong() + areaDiff.toLong()
        } ?: Size(1280, 720)
    }

    private fun notifyStatus(active: Boolean, text: String) {
        mainHandler.post {
            onStatusChanged(active, text)
        }
    }
}
