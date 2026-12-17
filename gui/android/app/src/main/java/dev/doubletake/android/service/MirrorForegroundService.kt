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
import dev.doubletake.android.capture.ScreenVideoEncoder
import dev.doubletake.android.capture.SystemAudioCapturer
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.MirrorOptions
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.VideoConfigRequest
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

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_CONFIG_JSON = "config_json"
        private const val EXTRA_ENABLE_AUDIO = "enable_audio"
        private const val EXTRA_RECEIVER_NAME = "receiver_name"

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            receiver: AirPlayReceiver,
            options: MirrorOptions,
            volumeDb: Double?,
        ): Intent {
            return Intent(context, MirrorForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_CONFIG_JSON, buildConnectConfigJson(receiver, options, volumeDb))
                putExtra(EXTRA_ENABLE_AUDIO, options.enableAudio)
                putExtra(EXTRA_RECEIVER_NAME, receiver.name.ifBlank { receiver.host })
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
    private var videoEncoder: ScreenVideoEncoder? = null
    private var audioCapturer: SystemAudioCapturer? = null
    private var audioEnabled = true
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
            ACTION_START -> {
                receiverName = intent.getStringExtra(EXTRA_RECEIVER_NAME) ?: "AirPlay Receiver"
                audioEnabled = intent.getBooleanExtra(EXTRA_ENABLE_AUDIO, true)
                startAsForeground("Connecting to $receiverName...")

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val configJson = intent.getStringExtra(EXTRA_CONFIG_JSON)

                if (resultCode != Activity.RESULT_OK || resultData == null || configJson.isNullOrBlank()) {
                    Log.e(TAG, "missing MediaProjection result or config JSON")
                    stopMirroringAndSelf()
                    return START_NOT_STICKY
                }
                beginSession(resultCode, resultData, configJson)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun beginSession(resultCode: Int, resultData: Intent, configJson: String) {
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
                        videoEncoder?.updateBitrateKbps(cmd.bitrateKbps)
                    }
                    if (cmd.requestKeyFrame) {
                        videoEncoder?.requestKeyFrame()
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
                        updateNotification("Mirroring to $receiverName")
                    }
                    MirrorState.PIN_REQUIRED -> {
                        seenActiveState = true
                        updateNotification("Enter code for $receiverName")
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

    private fun startCapturers(projection: MediaProjection, req: VideoConfigRequest) {
        cleanupCaptureOnly()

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
        videoEncoder = encoder
        encoder.start()

        if (audioEnabled && hasRecordAudioPermission()) {
            val capturer = SystemAudioCapturer(
                mediaProjection = projection,
                onPcmBlock = { pcm, ptsNanos, discontinuity ->
                    runCatching { GoCoreBridge.pushAudioPCM(pcm, ptsNanos, discontinuity) }
                        .onFailure { Log.v(TAG, "pushAudioPCM skipped: ${it.message}") }
                },
                onError = { err ->
                    GoCoreBridge.appendLog("[ANDROID] audio capture warning: ${err.message}")
                },
            )
            audioCapturer = capturer
            capturer.start()
        } else if (audioEnabled) {
            GoCoreBridge.appendLog("[ANDROID] RECORD_AUDIO not granted; mirroring video only")
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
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
        videoEncoder?.stop()
        videoEncoder = null
        audioCapturer?.stop()
        audioCapturer = null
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
            description = "Active screen mirroring session"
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
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }
}
