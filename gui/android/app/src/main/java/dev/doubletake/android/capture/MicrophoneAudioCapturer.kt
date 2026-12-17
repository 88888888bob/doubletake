package dev.doubletake.android.capture

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class MicrophoneAudioCapturer(
    private val onPcmBlock: (ByteArray, Long, Boolean) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    companion object {
        private const val TAG = "MicrophoneAudioCapturer"
        private const val SAMPLE_RATE = 44100
        private const val STEREO_BYTES_PER_FRAME = 4 // stereo S16LE
        private const val MONO_BYTES_PER_FRAME = 2   // mono S16LE
        // Two 352-sample ALAC frames per read reduces JNI/gomobile call frequency.
        private const val TARGET_SAMPLES_PER_READ = 352 * 2
    }

    private val running = AtomicBoolean(false)
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var workerThread: Thread? = null
    @Volatile
    private var isMonoCapture = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val (recorder, mono) = openRecorder()
            recorder.startRecording()
            audioRecord = recorder
            isMonoCapture = mono

            workerThread = Thread(::captureLoop, "doubletake-mic-cap").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            Log.i(
                TAG,
                "MicrophoneAudioCapturer started (rate=${SAMPLE_RATE}Hz, input=${if (mono) "mono->stereo" else "stereo"})",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start MicrophoneAudioCapturer", t)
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
        Log.i(TAG, "MicrophoneAudioCapturer stopped")
    }

    @SuppressLint("MissingPermission")
    private fun openRecorder(): Pair<AudioRecord, Boolean> {
        val stereoAttempt = tryCreateRecorder(AudioFormat.CHANNEL_IN_STEREO, STEREO_BYTES_PER_FRAME)
        if (stereoAttempt != null) {
            return stereoAttempt to false
        }
        Log.w(TAG, "stereo MIC unsupported; falling back to mono MIC")
        val monoAttempt = tryCreateRecorder(AudioFormat.CHANNEL_IN_MONO, MONO_BYTES_PER_FRAME)
        if (monoAttempt != null) {
            return monoAttempt to true
        }
        throw IllegalStateException("AudioRecord failed to initialize for microphone capture (stereo & mono)")
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateRecorder(channelMask: Int, bytesPerFrame: Int): AudioRecord? {
        val minChunkBytes = TARGET_SAMPLES_PER_READ * bytesPerFrame
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.w(TAG, "getMinBufferSize failed for channelMask=$channelMask: code=$minBuf")
            return null
        }

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(channelMask)
            .build()

        val recorder = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(maxOf(minBuf, minChunkBytes * 4))
                .build()
        }.onFailure {
            Log.w(TAG, "AudioRecord.Builder failed for channelMask=$channelMask: ${it.message}")
        }.getOrNull() ?: return null

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }
        return recorder
    }

    private fun captureLoop() {
        val recorder = audioRecord ?: return
        val mono = isMonoCapture
        val frameBytes = if (mono) MONO_BYTES_PER_FRAME else STEREO_BYTES_PER_FRAME
        val buffer = ByteArray(TARGET_SAMPLES_PER_READ * frameBytes)
        var firstBlock = true
        try {
            while (running.get()) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val aligned = read - (read % frameBytes)
                    if (aligned > 0) {
                        val stereoOut = if (mono) {
                            upmixMonoToStereo(buffer, aligned)
                        } else {
                            buffer.copyOf(aligned)
                        }
                        onPcmBlock(stereoOut, System.nanoTime(), firstBlock)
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
                Log.e(TAG, "MicrophoneAudioCapturer loop failed", t)
                onError(t)
            }
        }
    }

    private fun upmixMonoToStereo(monoBuf: ByteArray, lengthBytes: Int): ByteArray {
        val samples = lengthBytes / 2
        val out = ByteArray(samples * 4)
        var src = 0
        var dst = 0
        while (src < lengthBytes) {
            val lo = monoBuf[src]
            val hi = monoBuf[src + 1]
            out[dst] = lo
            out[dst + 1] = hi
            out[dst + 2] = lo
            out[dst + 3] = hi
            src += 2
            dst += 4
        }
        return out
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
