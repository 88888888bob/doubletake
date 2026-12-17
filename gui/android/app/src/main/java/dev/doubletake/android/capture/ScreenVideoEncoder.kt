package dev.doubletake.android.capture

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

class ScreenVideoEncoder(
    private val mediaProjection: MediaProjection,
    private val densityDpi: Int,
    width: Int,
    height: Int,
    fps: Int,
    bitrateKbps: Int,
    codecName: String,
    private val onEncodedUnit: (ByteArray, Long) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    companion object {
        private const val TAG = "ScreenVideoEncoder"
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
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var inputSurface: Surface? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    private var workerThread: Thread? = null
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
                setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            }

            val encoder = MediaCodec.createEncoderByType(mimeType)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            val display = mediaProjection.createVirtualDisplay(
                "doubletake-mirror",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null,
            )

            codec = encoder
            inputSurface = surface
            virtualDisplay = display

            workerThread = Thread(::drainLoop, "doubletake-video-enc").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            Log.i(
                TAG,
                "started MediaCodec mime=$mimeType size=${width}x$height fps=$fps bitrate=${initialBitrateBps / 1000}kbps",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start ScreenVideoEncoder", t)
            stop()
            onError(t)
        }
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
        workerThread?.interrupt()
        runCatching { workerThread?.join(1500) }
        workerThread = null
        releaseResources()
        Log.i(TAG, "ScreenVideoEncoder stopped")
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
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
    }
}
