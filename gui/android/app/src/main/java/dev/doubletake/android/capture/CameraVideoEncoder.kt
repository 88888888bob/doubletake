package dev.doubletake.android.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CameraVideoEncoder(
    private val context: Context,
    initialCameraId: String,
    initialUserRotationDegrees: Int = 0,
    width: Int,
    height: Int,
    fps: Int,
    bitrateKbps: Int,
    codecName: String,
    private val onEncodedUnit: (ByteArray, Long) -> Unit,
    private val onError: (Throwable) -> Unit,
) {

    companion object {
        private const val TAG = "CameraVideoEncoder"
        private const val DEQUEUE_TIMEOUT_US = 20_000L
    }

    private val width = (width.coerceAtLeast(16)) and 1.inv()
    private val height = (height.coerceAtLeast(16)) and 1.inv()
    private val fps = fps.coerceIn(1, 120)
    private val initialBitrateBps = (bitrateKbps.coerceAtLeast(500)) * 1000
    private val mimeType = if (codecName.equals("hevc", ignoreCase = true)) {
        MediaFormat.MIMETYPE_VIDEO_HEVC
    } else {
        MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private val running = AtomicBoolean(false)
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    @Volatile
    private var currentCameraId: String = initialCameraId
    @Volatile
    private var currentUserRotationDegrees: Int = ((initialUserRotationDegrees % 360) + 360) % 360
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var encoderSurface: Surface? = null
    @Volatile
    private var glRenderer: GlSurfaceRenderer? = null
    @Volatile
    private var cameraSurfaceTexture: SurfaceTexture? = null
    @Volatile
    private var cameraTargetSurface: Surface? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var workerThread: Thread? = null
    private var orientationListener: OrientationEventListener? = null

    @Volatile
    private var cameraDevice: CameraDevice? = null
    @Volatile
    private var captureSession: CameraCaptureSession? = null
    @Volatile
    private var codecConfigAnnexB: ByteArray? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, initialBitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            val encoder = MediaCodec.createEncoderByType(mimeType)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            encoderSurface = surface

            val renderer = GlSurfaceRenderer(
                encoderInputSurface = surface,
                encoderWidth = width,
                encoderHeight = height,
                onError = { err ->
                    if (running.get()) {
                        onError(err)
                    }
                },
            ).apply {
                updateUserRotation(currentUserRotationDegrees)
            }
            val st = renderer.startAndCreateSurfaceTexture(width, height)
            glRenderer = renderer
            cameraSurfaceTexture = st
            cameraTargetSurface = Surface(st)

            val camThread = HandlerThread("doubletake-cam2").apply { start() }
            cameraThread = camThread
            cameraHandler = Handler(camThread.looper)

            workerThread = Thread(::drainLoop, "doubletake-cam-enc").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

            startOrientationObserver()
            openCameraOnHandler(currentCameraId)

            Log.i(
                TAG,
                "started CameraVideoEncoder camera=$currentCameraId mime=$mimeType " +
                    "size=${width}x$height fps=$fps bitrate=${initialBitrateBps / 1000}kbps",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start CameraVideoEncoder", t)
            stop()
            onError(t)
        }
    }

    fun switchCamera(newCameraId: String) {
        if (!running.get() || newCameraId.isBlank() || newCameraId == currentCameraId) return
        Log.i(TAG, "switching camera from $currentCameraId to $newCameraId")
        currentCameraId = newCameraId
        cameraHandler?.post {
            if (!running.get()) return@post
            closeCameraOnly()
            openCameraInternal(newCameraId)
        }
    }

    fun updateUserRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        currentUserRotationDegrees = normalized
        glRenderer?.updateUserRotation(normalized)
        Log.i(TAG, "updated camera user rotation to ${normalized}°")
    }

    fun updateBitrateKbps(kbps: Int) {
        val enc = codec ?: return
        if (!running.get() || kbps <= 0) return
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000)
        }
        runCatching { enc.setParameters(params) }
            .onFailure { Log.w(TAG, "setParameters bitrate=$kbps failed: ${it.message}") }
    }

    fun requestKeyFrame() {
        val enc = codec ?: return
        if (!running.get()) return
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        runCatching { enc.setParameters(params) }
            .onFailure { Log.w(TAG, "requestKeyFrame failed: ${it.message}") }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            releaseResources()
            return
        }
        runCatching { orientationListener?.disable() }
        orientationListener = null

        val camHandler = cameraHandler
        if (camHandler != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            if (camHandler.post {
                    closeCameraOnly()
                    latch.countDown()
                }
            ) {
                runCatching { latch.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
        } else {
            closeCameraOnly()
        }

        workerThread?.interrupt()
        runCatching { workerThread?.join(1500) }
        workerThread = null

        releaseResources()
        Log.i(TAG, "CameraVideoEncoder stopped")
    }

    private fun startOrientationObserver() {
        val listener = object : OrientationEventListener(context.applicationContext) {
            private var lastRounded = -1

            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val roundedClockwise = ((orientation + 45) / 90 * 90) % 360
                if (roundedClockwise != lastRounded) {
                    lastRounded = roundedClockwise
                    val displayRotationDeg = (360 - roundedClockwise) % 360
                    glRenderer?.updateDeviceRotation(displayRotationDeg)
                }
            }
        }
        if (listener.canDetectOrientation()) {
            listener.enable()
            orientationListener = listener
        }
    }

    private fun openCameraOnHandler(cameraId: String) {
        cameraHandler?.post {
            if (running.get()) {
                openCameraInternal(cameraId)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(requestedId: String) {
        try {
            val available = CameraCatalog.listCameras(context)
            val resolvedId = available.firstOrNull { it.id == requestedId }?.id
                ?: available.firstOrNull()?.id
                ?: throw IllegalStateException("no available camera device found")
            currentCameraId = resolvedId

            val chars = cameraManager.getCameraCharacteristics(resolvedId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("missing stream configuration map for camera $resolvedId")
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT

            val outputSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val chosenSize = chooseBestSize(outputSizes, width, height)
            val fpsRange = chooseFpsRange(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), fps)

            glRenderer?.updateCameraParams(
                width = chosenSize.width,
                height = chosenSize.height,
                sensorOrientation = sensorOrientation,
                isFrontCamera = isFront,
            )

            Log.i(
                TAG,
                "opening camera id=$resolvedId size=${chosenSize.width}x${chosenSize.height} " +
                    "sensorOrient=$sensorOrientation front=$isFront fpsRange=$fpsRange",
            )

            cameraManager.openCamera(
                resolvedId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!running.get() || resolvedId != currentCameraId) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        startCaptureSession(camera, fpsRange)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "camera disconnected: ${camera.id}")
                        runCatching { camera.close() }
                        if (cameraDevice === camera) {
                            cameraDevice = null
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "camera error id=${camera.id} code=$error")
                        runCatching { camera.close() }
                        if (cameraDevice === camera) {
                            cameraDevice = null
                        }
                        if (running.get()) {
                            onError(IllegalStateException("Camera2 error code=$error"))
                        }
                    }
                },
                cameraHandler,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "failed to open camera $requestedId", t)
            if (running.get()) {
                onError(t)
            }
        }
    }

    private fun startCaptureSession(camera: CameraDevice, fpsRange: Range<Int>?) {
        val targetSurface = cameraTargetSurface ?: return
        val handler = cameraHandler ?: return
        val executor = Executor { command -> handler.post(command) }

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!running.get() || cameraDevice !== camera) {
                    runCatching { session.close() }
                    return
                }
                captureSession = session
                runCatching {
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(targetSurface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        if (fpsRange != null) {
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                        }
                    }
                    session.setRepeatingRequest(builder.build(), null, handler)
                    Log.i(TAG, "CameraCaptureSession repeating started (camera=${camera.id})")
                }.onFailure { err ->
                    Log.e(TAG, "failed to start repeating capture request", err)
                    if (running.get()) onError(err)
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "CameraCaptureSession configure failed for camera=${camera.id}")
                if (running.get()) {
                    onError(IllegalStateException("CameraCaptureSession configure failed"))
                }
            }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(targetSurface)),
            executor,
            stateCallback,
        )
        camera.createCaptureSession(sessionConfig)
    }

    private fun closeCameraOnly() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
    }

    private fun chooseBestSize(sizes: Array<Size>, targetW: Int, targetH: Int): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        val desiredLong = maxOf(targetW, targetH)
        val desiredShort = minOf(targetW, targetH)
        val desiredArea = desiredLong * desiredShort

        // Prefer sizes at or above target short side within 1920x1080, otherwise closest area.
        val candidates = sizes.filter { maxOf(it.width, it.height) <= 1920 }
            .ifEmpty { sizes.toList() }

        return candidates.minByOrNull { size ->
            val longSide = maxOf(size.width, size.height)
            val shortSide = minOf(size.width, size.height)
            val areaDiff = abs(longSide * shortSide - desiredArea)
            val aspectDiff = abs(
                (longSide.toDouble() / shortSide.coerceAtLeast(1)) -
                    (desiredLong.toDouble() / desiredShort.coerceAtLeast(1))
            )
            (aspectDiff * 1_000_000.0).toLong() + areaDiff.toLong()
        } ?: Size(1280, 720)
    }

    private fun chooseFpsRange(ranges: Array<Range<Int>>?, targetFps: Int): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        return ranges.filter { it.lower <= targetFps && it.upper >= targetFps }
            .minByOrNull { (targetFps - it.lower) + (it.upper - targetFps) }
            ?: ranges.minByOrNull { abs(it.upper - targetFps) }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        val enc = codec ?: return
        try {
            while (running.get()) {
                val index = enc.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.i(TAG, "encoder output format changed: ${enc.outputFormat}")
                    }
                    index >= 0 -> {
                        try {
                            val buf = enc.getOutputBuffer(index)
                            if (buf != null && info.size > 0) {
                                val data = ByteArray(info.size)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                buf.get(data)
                                handleEncodedBuffer(data, info)
                            }
                        } finally {
                            enc.releaseOutputBuffer(index, false)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "MediaCodec drainLoop error", t)
                onError(t)
            }
        }
    }

    private fun handleEncodedBuffer(data: ByteArray, info: MediaCodec.BufferInfo) {
        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
        if (isConfig) {
            codecConfigAnnexB = data
            return
        }
        val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val config = codecConfigAnnexB
        val payload = if (isKeyFrame && config != null && !startsWithStartCodeAndConfig(data, config)) {
            config + data
        } else {
            data
        }
        val ptsNanos = if (info.presentationTimeUs > 0) info.presentationTimeUs * 1000L else System.nanoTime()
        onEncodedUnit(payload, ptsNanos)
    }

    private fun startsWithStartCodeAndConfig(frame: ByteArray, config: ByteArray): Boolean {
        if (frame.size < config.size) return false
        for (i in config.indices) {
            if (frame[i] != config[i]) return false
        }
        return true
    }

    private fun releaseResources() {
        closeCameraOnly()
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(500) }
        cameraThread = null
        cameraHandler = null

        runCatching { glRenderer?.release() }
        glRenderer = null

        runCatching { cameraTargetSurface?.release() }
        cameraTargetSurface = null
        cameraSurfaceTexture = null

        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { encoderSurface?.release() }
        encoderSurface = null
    }
}
