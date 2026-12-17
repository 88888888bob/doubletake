package dev.doubletake.android.model

import org.json.JSONObject
import kotlin.math.roundToInt

const val MUTE_VOLUME_DB = -144.0
const val DEFAULT_VOLUME_PERCENT = 80
private const val MIN_AUDIBLE_VOLUME_DB = -30.0
private const val MAX_AUDIBLE_VOLUME_DB = 0.0

fun volumePercentToDb(percent: Int): Double {
    val clamped = percent.coerceIn(0, 100)
    if (clamped <= 0) return MUTE_VOLUME_DB
    return MIN_AUDIBLE_VOLUME_DB + (clamped / 100.0) * (MAX_AUDIBLE_VOLUME_DB - MIN_AUDIBLE_VOLUME_DB)
}

enum class VideoSourceMode(val wireValue: String, val displayName: String) {
    SCREEN("screen", "屏幕投屏"),
    CAMERA("camera", "摄像头投屏");

    companion object {
        fun fromWire(value: String?): VideoSourceMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: SCREEN
    }
}

enum class AudioSourceMode(val wireValue: String, val displayName: String) {
    SYSTEM("system", "系统声音"),
    MICROPHONE("microphone", "麦克风"),
    NONE("none", "禁用");

    companion object {
        fun fromWire(value: String?): AudioSourceMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: SYSTEM
    }
}

enum class ResolutionPreset(val wireValue: String, val displayName: String) {
    MAX("max", "自动 (max)"),
    HD_720P("720p", "720p"),
    FHD_1080P("1080p", "1080p"),
    CUSTOM("custom", "自定义");

    companion object {
        fun fromWire(value: String?): ResolutionPreset =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: MAX
    }
}

data class CameraDeviceOption(
    val id: String,
    val label: String,
    val lensFacing: Int,
    val sensorOrientation: Int,
)

data class AirPlayReceiver(
    val name: String,
    val host: String,
    val port: Int,
    val deviceId: String = "",
    val model: String = "",
    val rawTxt: Map<String, String> = emptyMap(),
) {
    val stableKey: String
        get() = if (deviceId.isNotBlank()) deviceId else "$host:$port"
}

enum class MirrorState(val displayName: String) {
    IDLE("空闲"),
    CONNECTING("连接中"),
    PIN_REQUIRED("等待认证"),
    STREAMING("投屏中"),
    ERROR("异常");

    companion object {
        fun fromWire(value: String): MirrorState = when (value) {
            "connecting" -> CONNECTING
            "pin_required" -> PIN_REQUIRED
            "streaming" -> STREAMING
            "error" -> ERROR
            else -> IDLE
        }
    }
}

data class MirrorOptions(
    val videoSourceMode: VideoSourceMode = VideoSourceMode.SCREEN,
    val cameraId: String = "",
    val cameraRotationDegrees: Int = 0,
    val audioSourceMode: AudioSourceMode = AudioSourceMode.SYSTEM,
    val resolutionPreset: ResolutionPreset = ResolutionPreset.MAX,
    val customWidth: Int = 1920,
    val customHeight: Int = 1080,
    val fps: Int = 30,
    val bitrateKbps: Int = 0,
    val codec: String = "h264",
    val debug: Boolean = false,
) {
    val effectiveWidth: Int
        get() = when (resolutionPreset) {
            ResolutionPreset.MAX -> 0
            ResolutionPreset.HD_720P -> 1280
            ResolutionPreset.FHD_1080P -> 1920
            ResolutionPreset.CUSTOM -> (customWidth.coerceIn(320, 3840)) and 1.inv()
        }

    val effectiveHeight: Int
        get() = when (resolutionPreset) {
            ResolutionPreset.MAX -> 0
            ResolutionPreset.HD_720P -> 720
            ResolutionPreset.FHD_1080P -> 1080
            ResolutionPreset.CUSTOM -> (customHeight.coerceIn(240, 2160)) and 1.inv()
        }

    val effectiveAudioSourceMode: AudioSourceMode
        get() = if (videoSourceMode == VideoSourceMode.CAMERA && audioSourceMode == AudioSourceMode.SYSTEM) {
            AudioSourceMode.MICROPHONE
        } else {
            audioSourceMode
        }

    val enableAudio: Boolean
        get() = effectiveAudioSourceMode != AudioSourceMode.NONE
}

data class VideoConfigRequest(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val codec: String,
)

data class StreamStats(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val codec: String = "",
    val adaptive: Boolean = false,
    val estimatedBandwidthKbps: Int = 0,
) {
    companion object {
        fun fromJson(raw: String): StreamStats? = runCatching {
            val obj = JSONObject(raw)
            StreamStats(
                width = obj.optInt("width"),
                height = obj.optInt("height"),
                fps = obj.optInt("fps"),
                bitrateKbps = obj.optInt("bitrate_kbps"),
                codec = obj.optString("codec"),
                adaptive = obj.optBoolean("adaptive"),
                estimatedBandwidthKbps = obj.optInt("estimated_bandwidth_kbps"),
            )
        }.getOrNull()
    }
}

fun buildConnectConfigJson(
    receiver: AirPlayReceiver,
    options: MirrorOptions,
    volumeDb: Double?,
): String {
    val obj = JSONObject().apply {
        put("host", receiver.host)
        put("port", receiver.port)
        if (receiver.deviceId.isNotBlank()) put("device_id", receiver.deviceId)
        if (receiver.name.isNotBlank()) put("name", receiver.name)
        if (receiver.model.isNotBlank()) put("model", receiver.model)
        put("width", options.effectiveWidth)
        put("height", options.effectiveHeight)
        put("fps", options.fps)
        put("bitrate_kbps", options.bitrateKbps)
        put("codec", options.codec)
        put("enable_audio", options.enableAudio)
        put("debug", options.debug)
        if (volumeDb != null) {
            put("volume_db", (volumeDb * 10.0).roundToInt() / 10.0)
        }
        if (receiver.rawTxt.isNotEmpty()) {
            val txt = JSONObject()
            receiver.rawTxt.forEach { (k, v) -> txt.put(k, v) }
            put("raw_txt", txt)
        }
    }
    return obj.toString()
}
