package dev.doubletake.android.bridge

import android.content.Context
import android.util.Log
import androidcore.Androidcore
import androidcore.Engine
import androidcore.EngineListener
import dev.doubletake.android.model.AirPlayReceiver
import dev.doubletake.android.model.MirrorState
import dev.doubletake.android.model.StreamStats
import dev.doubletake.android.model.VideoConfigRequest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import java.io.File

data class CredentialPrompt(
    val kind: String,
    val sequence: Long,
)

data class EncoderControlCommand(
    val bitrateKbps: Int,
    val requestKeyFrame: Boolean,
)

object GoCoreBridge {
    private const val TAG = "DoubletakeGoBridge"
    private const val MAX_LOGS = 500

    private val lock = Any()
    @Volatile
    private var engine: Engine? = null

    private val _state = MutableStateFlow(MirrorState.IDLE)
    val state: StateFlow<MirrorState> = _state.asStateFlow()

    private val _statusDetail = MutableStateFlow("Ready")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _credentialPrompt = MutableStateFlow<CredentialPrompt?>(null)
    val credentialPrompt: StateFlow<CredentialPrompt?> = _credentialPrompt.asStateFlow()

    private val _stats = MutableStateFlow<StreamStats?>(null)
    val stats: StateFlow<StreamStats?> = _stats.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _videoConfigEvents = MutableSharedFlow<VideoConfigRequest>(extraBufferCapacity = 4)
    val videoConfigEvents: SharedFlow<VideoConfigRequest> = _videoConfigEvents.asSharedFlow()

    private val _encoderControlEvents = MutableSharedFlow<EncoderControlCommand>(extraBufferCapacity = 16)
    val encoderControlEvents: SharedFlow<EncoderControlCommand> = _encoderControlEvents.asSharedFlow()

    private var promptSeq = 0L
    @Volatile
    private var lastCredentialKind = "pin"

    fun ensureInitialized(context: Context): Engine {
        engine?.let { return it }
        synchronized(lock) {
            engine?.let { return it }
            val configDir = File(context.applicationContext.filesDir, "doubletake")
            if (!configDir.exists()) {
                configDir.mkdirs()
            }
            val listener = object : EngineListener {
                override fun onStateChanged(state: String, detail: String) {
                    val mapped = MirrorState.fromWire(state)
                    Log.i(TAG, "state=$mapped detail=$detail")
                    _state.value = mapped
                    _statusDetail.value = detail
                    if (mapped != MirrorState.PIN_REQUIRED) {
                        _credentialPrompt.value = null
                    }
                    if (mapped == MirrorState.IDLE || mapped == MirrorState.ERROR) {
                        _stats.value = null
                    }
                }

                override fun onCredentialRequired(kind: String) {
                    Log.i(TAG, "credential required: $kind")
                    lastCredentialKind = kind
                    promptSeq += 1
                    _credentialPrompt.value = CredentialPrompt(kind = kind, sequence = promptSeq)
                }

                override fun onVideoConfigured(
                    width: Long,
                    height: Long,
                    fps: Long,
                    bitrateKbps: Long,
                    codec: String,
                ) {
                    Log.i(TAG, "video configured: ${width}x$height@${fps}fps ${bitrateKbps}kbps codec=$codec")
                    _videoConfigEvents.tryEmit(
                        VideoConfigRequest(
                            width = width.toInt(),
                            height = height.toInt(),
                            fps = fps.toInt(),
                            bitrateKbps = bitrateKbps.toInt(),
                            codec = codec,
                        )
                    )
                }

                override fun onEncoderControl(bitrateKbps: Long, requestKeyFrame: Boolean) {
                    _encoderControlEvents.tryEmit(
                        EncoderControlCommand(
                            bitrateKbps = bitrateKbps.toInt(),
                            requestKeyFrame = requestKeyFrame,
                        )
                    )
                }

                override fun onStats(statsJSON: String) {
                    StreamStats.fromJson(statsJSON)?.let { _stats.value = it }
                }

                override fun onLog(line: String) {
                    appendLog(line)
                }
            }
            val created = Androidcore.newEngine(configDir.absolutePath, listener)
            engine = created
            appendLog("[ANDROID] Go AirPlay core initialized at ${configDir.absolutePath}")
            return created
        }
    }

    fun appendLog(line: String) {
        if (line.isBlank()) return
        Log.d(TAG, line)
        _logs.update { current ->
            val next = if (current.size >= MAX_LOGS) current.drop(current.size - MAX_LOGS + 1) else current
            next + line
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    fun reopenCredentialPrompt() {
        if (_state.value == MirrorState.PIN_REQUIRED) {
            promptSeq += 1
            _credentialPrompt.value = CredentialPrompt(kind = lastCredentialKind, sequence = promptSeq)
        }
    }

    fun discoverDevices(context: Context, timeoutMs: Int = 3000): List<AirPlayReceiver> {
        val eng = ensureInitialized(context)
        val raw = eng.discoverDevices(timeoutMs.toLong())
        val arr = JSONArray(raw)
        val out = ArrayList<AirPlayReceiver>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val txtObj = obj.optJSONObject("raw_txt")
            val txt = mutableMapOf<String, String>()
            if (txtObj != null) {
                val keys = txtObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    txt[key] = txtObj.optString(key)
                }
            }
            out.add(
                AirPlayReceiver(
                    name = obj.optString("name"),
                    host = obj.optString("ip"),
                    port = obj.optInt("port", 7000),
                    deviceId = obj.optString("device_id"),
                    model = obj.optString("model"),
                    rawTxt = txt,
                )
            )
        }
        return out
    }

    fun startMirror(context: Context, configJson: String) {
        val eng = ensureInitialized(context)
        eng.startMirror(configJson)
    }

    fun submitCredential(secret: String) {
        _credentialPrompt.value = null
        engine?.submitCredential(secret)
    }

    fun pushVideoFrame(annexB: ByteArray, ptsNanos: Long) {
        engine?.pushVideoFrame(annexB, ptsNanos)
    }

    fun pushAudioPCM(pcm: ByteArray, ptsNanos: Long, discontinuity: Boolean) {
        engine?.pushAudioPCM(pcm, ptsNanos, discontinuity)
    }

    fun setVolumeDB(db: Double) {
        engine?.setVolumeDB(db)
    }

    fun stop() {
        _credentialPrompt.value = null
        runCatching { engine?.stop() }
            .onFailure { Log.w(TAG, "stop failed: ${it.message}", it) }
    }
}
