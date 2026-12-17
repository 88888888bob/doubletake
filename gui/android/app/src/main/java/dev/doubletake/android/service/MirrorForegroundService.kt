package dev.doubletake.android.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.doubletake.android.bridge.GoCoreBridge
import dev.doubletake.android.capture.CameraVideoEncoder
import dev.doubletake.android.capture.MicrophoneAudioCapturer
import dev.doubletake.android.capture.ScreenVideoEncoder
import dev.doubletake.android.capture.SystemAudioCapturer
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.AudioSourceMode
import dev.doubletake.android.model.MirrorOptions
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.VideoConfigRequest
import dev.doubletake.android.model.VideoSourceMode
import dev.doubletake.android.model.buildConnectConfigJson
import dev.doubletake.android.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MirrorForegroundService : Service() {

    companion object {
        private const val TAG = "MirrorForegroundSvc"
        private const val CHANNEL_ID = "doubletake_mirror"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "dev.doubletake.android.action.START_MIRROR"
        const val ACTION_STOP = "dev.doubletake.android.action.STOP_MIRROR"
        const val ACTION_SWITCH_CAMERA = "dev.doubletake.android.action.SWITCH_CAMERA"
        const val ACTION_ROTATE_CAMERA = "dev.doubletake.android.action.ROTATE_CAMERA"

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_CONFIG_JSON = "config_json"
        private const val EXTRA_VIDEO_SOURCE_MODE = "video_source_mode"
        private const val EXTRA_CAMERA_ID = "camera_id"
        private const val EXTRA_CAMERA_ROTATION = "camera_rotation"
        private const val EXTRA_AUDIO_SOURCE_MODE = "audio_source_mode"
        private const val EXTRA_RECEIVER_NAME = "receiver_name"

        fun createStartScreenIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            receiver: AirPlayReceiver,
            options: MirrorOptions,
            volumeDb: Double?,
        ): Intent {
            val screenOpts = options.copy(videoSourceMode = VideoSourceMode.SCREEN)
            return Intent(context, MirrorForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_CONFIG_JSON, buildConnectConfigJson(receiver, screenOpts, volumeDb))
                putExtra(EXTRA_VIDEO_SOURCE_MODE, VideoSourceMode.SCREEN.wireValue)
                putExtra(EXTRA_AUDIO_SOURCE_MODE, screenOpts.effectiveAudioSourceMode.wireValue)
                putExtra(EXTRA_RECEIVER_NAME, receiver.name.ifBlank { receiver.host })
            }
        }

        fun createStartCameraIntent(
            context: Context,
            receiver: AirPlayReceiver,
            options: MirrorOptions,
            volumeDb: Double?,
        ): Intent {
            val camOpts = options.copy(videoSourceMode = VideoSourceMode.CAMERA)
            return Intent(context, MirrorForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONFIG_JSON, buildConnectConfigJson(receiver, camOpts, volumeDb))
                putExtra(EXTRA_VIDEO_SOURCE_MODE, VideoSourceMode.CAMERA.wireValue)
                putExtra(EXTRA_CAMERA_ID, camOpts.cameraId)
                putExtra(EXTRA_CAMERA_ROTATION, camOpts.cameraRotationDegrees)
                putExtra(EXTRA_AUDIO_SOURCE_MODE, camOpts.effectiveAudioSourceMode.wireValue)
                putExtra(EXTRA_RECEIVER_NAME, receiver.name.ifBlank { receiver.host })
            }
        }

        fun createSwitchCameraIntent(context: Context, cameraId: String): Intent {
            return Intent(context, MirrorForegroundService::class.java).apply {
                action = ACTION_SWITCH_CAMERA
                putExtra(EXTRA_CAMERA_ID, cameraId)
            }
        }

        fun createRotateCameraIntent(context: Context, rotationDegrees: Int): Intent {
            return Intent(context, MirrorForegroundService::class.java).apply {
                action = ACTION_ROTATE_CAMERA
                putExtra(EXTRA_CAMERA_ROTATION, rotationDegrees)
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, MirrorForegroundService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var collectorJob: Job? = null
    private var stateMonitorJob: Job? = null

    private var mediaProjection: MediaProjection? = null
    private var screenEncoder: ScreenVideoEncoder? = null
    private var cameraEncoder: CameraVideoEncoder? = null
    private var systemAudioCapturer: SystemAudioCapturer? = null
    private var microphoneCapturer: MicrophoneAudioCapturer? = null

    private var videoMode: VideoSourceMode = VideoSourceMode.SCREEN
    private var cameraId: String = ""
    private var cameraRotationDegrees: Int = 0
    private var audioMode: AudioSourceMode = AudioSourceMode.SYSTEM
    private var receiverName = "AirPlay Receiver"

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopMirroringAndSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMirroringAndSelf()
                return START_NOT_STICKY
            }
            ACTION_SWITCH_CAMERA -> {
                val newCamId = intent.getStringExtra(EXTRA_CAMERA_ID).orEmpty()
                if (newCamId.isNotBlank()) {
                    cameraId = newCamId
                    cameraEncoder?.switchCamera(newCamId)
                    GoCoreBridge.appendLog("[ANDROID] switched camera to id=$newCamId")
                }
                return START_NOT_STICKY
            }
            ACTION_ROTATE_CAMERA -> {
                val deg = ((intent.getIntExtra(EXTRA_CAMERA_ROTATION, 0) % 360) + 360) % 360
                cameraRotationDegrees = deg
                cameraEncoder?.updateUserRotation(deg)
                GoCoreBridge.appendLog("[ANDROID] rotated camera stream to ${deg}°")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                receiverName = intent.getStringExtra(EXTRA_RECEIVER_NAME) ?: "AirPlay Receiver"
                videoMode = VideoSourceMode.fromWire(intent.getStringExtra(EXTRA_VIDEO_SOURCE_MODE))
                cameraId = intent.getStringExtra(EXTRA_CAMERA_ID).orEmpty()
                cameraRotationDegrees = ((intent.getIntExtra(EXTRA_CAMERA_ROTATION, 0) % 360) + 360) % 360
                audioMode = AudioSourceMode.fromWire(intent.getStringExtra(EXTRA_AUDIO_SOURCE_MODE))

                val configJson = intent.getStringExtra(EXTRA_CONFIG_JSON)
                if (configJson.isNullOrBlank()) {
                    Log.e(TAG, "missing config JSON")
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (videoMode == VideoSourceMode.CAMERA && !hasCameraPermission()) {
                    Log.e(TAG, "CAMERA permission missing for camera mode")
                    GoCoreBridge.appendLog("[ANDROID] 缺少相机权限，无法启动摄像头投屏")
                    stopSelf()
                    return START_NOT_STICKY
                }

                var projectionResultCode = Activity.RESULT_CANCELED
                var projectionResultData: Intent? = null
                if (videoMode == VideoSourceMode.SCREEN) {
                    projectionResultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    projectionResultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_RESULT_DATA)
                    }
                    if (projectionResultCode != Activity.RESULT_OK || projectionResultData == null) {
                        Log.e(TAG, "missing MediaProjection result for screen mode")
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }

                val fgStarted = runCatching {
                    startAsForeground("正在连接 $receiverName...")
                }.onFailure { err ->
                    Log.e(TAG, "startForeground failed", err)
                    GoCoreBridge.appendLog("[ANDROID] 启动前台服务失败: ${err.message}")
                }.isSuccess
                if (!fgStarted) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (videoMode == VideoSourceMode.SCREEN) {
                    beginScreenSession(projectionResultCode, projectionResultData!!, configJson)
                } else {
                    beginCameraSession(configJson)
                }
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        isRunning = false
        cleanupSession()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startAsForeground(contentText: String) {
        val notification = buildNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var serviceType = if (videoMode == VideoSourceMode.CAMERA) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            if (audioMode == AudioSourceMode.MICROPHONE && hasRecordAudioPermission()) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (videoMode == VideoSourceMode.SCREEN) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun beginScreenSession(resultCode: Int, resultData: Intent, configJson: String) {
        cleanupCaptureOnly()

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            Log.e(TAG, "getMediaProjection returned null")
            stopMirroringAndSelf()
            return
        }
        // Android 14+ requires registering a callback before creating a VirtualDisplay.
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        mediaProjection = projection

        startSessionCollectors(projection, configJson)
    }

    private fun beginCameraSession(configJson: String) {
        cleanupCaptureOnly()
        mediaProjection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        mediaProjection = null

        startSessionCollectors(null, configJson)
    }

    private fun startSessionCollectors(projection: MediaProjection?, configJson: String) {
        collectorJob?.cancel()
        collectorJob = serviceScope.launch {
            launch {
                GoCoreBridge.videoConfigEvents.collect { req ->
                    startCapturers(projection, req)
                }
            }
            launch {
                GoCoreBridge.encoderControlEvents.collect { cmd ->
                    if (cmd.bitrateKbps > 0) {
                        screenEncoder?.updateBitrateKbps(cmd.bitrateKbps)
                        cameraEncoder?.updateBitrateKbps(cmd.bitrateKbps)
                    }
                    if (cmd.requestKeyFrame) {
                        screenEncoder?.requestKeyFrame()
                        cameraEncoder?.requestKeyFrame()
                    }
                }
            }
        }

        stateMonitorJob?.cancel()
        stateMonitorJob = serviceScope.launch {
            var seenActiveState = false
            GoCoreBridge.state.collect { st ->
                when (st) {
                    MirrorState.CONNECTING -> {
                        seenActiveState = true
                    }
                    MirrorState.STREAMING -> {
                        seenActiveState = true
                        val modeLabel = if (videoMode == VideoSourceMode.CAMERA) "摄像头投屏" else "屏幕投屏"
                        updateNotification("$modeLabel -> $receiverName")
                    }
                    MirrorState.PIN_REQUIRED -> {
                        seenActiveState = true
                        updateNotification("请为 $receiverName 输入配对码/密码")
                    }
                    MirrorState.IDLE, MirrorState.ERROR -> {
                        if (seenActiveState) {
                            stopMirroringAndSelf()
                        }
                    }
                }
            }
        }

        runCatching {
            GoCoreBridge.startMirror(applicationContext, configJson)
        }.onFailure { err ->
            Log.e(TAG, "startMirror failed", err)
            GoCoreBridge.appendLog("[ANDROID] startMirror error: ${err.message}")
            stopMirroringAndSelf()
        }
    }

    private fun startCapturers(projection: MediaProjection?, req: VideoConfigRequest) {
        cleanupCaptureOnly()

        if (videoMode == VideoSourceMode.CAMERA) {
            val targetW = (if (req.width > 0) req.width else 1280).coerceAtLeast(16) and 1.inv()
            val targetH = (if (req.height > 0) req.height else 720).coerceAtLeast(16) and 1.inv()
            val encoder = CameraVideoEncoder(
                context = applicationContext,
                initialCameraId = cameraId,
                initialUserRotationDegrees = cameraRotationDegrees,
                width = targetW,
                height = targetH,
                fps = req.fps,
                bitrateKbps = req.bitrateKbps,
                codecName = req.codec,
                onEncodedUnit = { annexB, ptsNanos ->
                    runCatching { GoCoreBridge.pushVideoFrame(annexB, ptsNanos) }
                        .onFailure { Log.v(TAG, "pushVideoFrame skipped: ${it.message}") }
                },
                onError = { err ->
                    GoCoreBridge.appendLog("[ANDROID] camera video error: ${err.message}")
                    stopMirroringAndSelf()
                },
            )
            cameraEncoder = encoder
            encoder.start()
        } else if (projection != null) {
            val metrics = resources.displayMetrics
            val (targetW, targetH) = fitAspectRatio(
                srcW = metrics.widthPixels,
                srcH = metrics.heightPixels,
                maxW = req.width,
                maxH = req.height,
            )

            val encoder = ScreenVideoEncoder(
                mediaProjection = projection,
                densityDpi = metrics.densityDpi,
                width = targetW,
                height = targetH,
                fps = req.fps,
                bitrateKbps = req.bitrateKbps,
                codecName = req.codec,
                onEncodedUnit = { annexB, ptsNanos ->
                    runCatching { GoCoreBridge.pushVideoFrame(annexB, ptsNanos) }
                        .onFailure { Log.v(TAG, "pushVideoFrame skipped: ${it.message}") }
                },
                onError = { err ->
                    GoCoreBridge.appendLog("[ANDROID] video encoder error: ${err.message}")
                    stopMirroringAndSelf()
                },
            )
            screenEncoder = encoder
            encoder.start()
        }

        when (audioMode) {
            AudioSourceMode.SYSTEM -> {
                if (projection != null && hasRecordAudioPermission()) {
                    val capturer = SystemAudioCapturer(
                        mediaProjection = projection,
                        onPcmBlock = { pcm, ptsNanos, discontinuity ->
                            runCatching { GoCoreBridge.pushAudioPCM(pcm, ptsNanos, discontinuity) }
                                .onFailure { Log.v(TAG, "pushAudioPCM skipped: ${it.message}") }
                        },
                        onError = { err ->
                            GoCoreBridge.appendLog("[ANDROID] system audio warning: ${err.message}")
                        },
                    )
                    systemAudioCapturer = capturer
                    capturer.start()
                } else {
                    GoCoreBridge.appendLog("[ANDROID] 无法内录系统声音（缺少权限或无投影会话），仅传输视频")
                }
            }
            AudioSourceMode.MICROPHONE -> {
                if (hasRecordAudioPermission()) {
                    val capturer = MicrophoneAudioCapturer(
                        onPcmBlock = { pcm, ptsNanos, discontinuity ->
                            runCatching { GoCoreBridge.pushAudioPCM(pcm, ptsNanos, discontinuity) }
                                .onFailure { Log.v(TAG, "pushAudioPCM skipped: ${it.message}") }
                        },
                        onError = { err ->
                            GoCoreBridge.appendLog("[ANDROID] mic audio warning: ${err.message}")
                        },
                    )
                    microphoneCapturer = capturer
                    capturer.start()
                } else {
                    GoCoreBridge.appendLog("[ANDROID] 未授予 RECORD_AUDIO 权限，仅传输视频")
                }
            }
            AudioSourceMode.NONE -> Unit
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun fitAspectRatio(srcW: Int, srcH: Int, maxW: Int, maxH: Int): Pair<Int, Int> {
        val safeMaxW = if (maxW > 0) maxW else 1920
        val safeMaxH = if (maxH > 0) maxH else 1080
        val safeSrcW = srcW.coerceAtLeast(2)
        val safeSrcH = srcH.coerceAtLeast(2)
        val scale = minOf(
            safeMaxW.toDouble() / safeSrcW.toDouble(),
            safeMaxH.toDouble() / safeSrcH.toDouble(),
            1.0,
        )
        val outW = ((safeSrcW * scale).toInt().coerceAtLeast(16)) and 1.inv()
        val outH = ((safeSrcH * scale).toInt().coerceAtLeast(16)) and 1.inv()
        return outW to outH
    }

    private fun stopMirroringAndSelf() {
        cleanupSession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupCaptureOnly() {
        screenEncoder?.stop()
        screenEncoder = null
        cameraEncoder?.stop()
        cameraEncoder = null
        systemAudioCapturer?.stop()
        systemAudioCapturer = null
        microphoneCapturer?.stop()
        microphoneCapturer = null
    }

    private fun cleanupSession() {
        collectorJob?.cancel()
        collectorJob = null
        stateMonitorJob?.cancel()
        stateMonitorJob = null
        cleanupCaptureOnly()
        mediaProjection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        mediaProjection = null
        GoCoreBridge.stop()
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AirPlay Mirroring",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Active screen or camera mirroring session"
        }
        mgr.createNotificationChannel(channel)
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            createStopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Doubletake AirPlay")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopIntent)
            .build()
    }
}
