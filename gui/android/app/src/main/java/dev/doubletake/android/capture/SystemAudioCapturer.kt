package dev.doubletake.android.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class SystemAudioCapturer(
    private val mediaProjection: MediaProjection,
    private val onPcmBlock: (ByteArray, Long, Boolean) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    companion object {
        private const val TAG = "SystemAudioCapturer"
        private const val SAMPLE_RATE = 44100
        private const val BYTES_PER_FRAME = 4 // stereo S16LE
        // Two 352-sample ALAC frames per read reduces JNI/gomobile call frequency.
        private const val READ_CHUNK_BYTES = 352 * 2 * BYTES_PER_FRAME
    }

    private val running = AtomicBoolean(false)
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var workerThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(READ_CHUNK_BYTES * 4)

            val recorder = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(maxOf(minBuf, READ_CHUNK_BYTES * 4))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("AudioRecord failed to initialize for AudioPlaybackCapture")
            }

            recorder.startRecording()
            audioRecord = recorder

            workerThread = Thread(::captureLoop, "doubletake-audio-cap").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            Log.i(TAG, "SystemAudioCapturer started (44100Hz stereo PCM16)")
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start SystemAudioCapturer", t)
            stop()
            onError(t)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            releaseRecorder()
            return
        }
        workerThread?.interrupt()
        runCatching { workerThread?.join(1000) }
        workerThread = null
        releaseRecorder()
        Log.i(TAG, "SystemAudioCapturer stopped")
    }

    private fun captureLoop() {
        val recorder = audioRecord ?: return
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var firstBlock = true
        try {
            while (running.get()) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val aligned = read - (read % BYTES_PER_FRAME)
                    if (aligned > 0) {
                        val copy = buffer.copyOf(aligned)
                        onPcmBlock(copy, System.nanoTime(), firstBlock)
                        firstBlock = false
                    }
                } else if (read < 0) {
                    Log.w(TAG, "AudioRecord.read returned error code $read")
                    firstBlock = true
                    Thread.sleep(20)
                }
            }
        } catch (_: InterruptedException) {
            // Expected during stop()
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "SystemAudioCapturer loop failed", t)
                onError(t)
            }
        }
    }

    private fun releaseRecorder() {
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }
}
