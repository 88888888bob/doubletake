package dev.doubletake.android.model

import org.json.JSONObject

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

enum class MirrorState {
    IDLE,
    CONNECTING,
    PIN_REQUIRED,
    STREAMING,
    ERROR;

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
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val bitrateKbps: Int = 0,
    val codec: String = "h264",
    val enableAudio: Boolean = true,
    val debug: Boolean = false,
)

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
        put("width", options.width)
        put("height", options.height)
        put("fps", options.fps)
        put("bitrate_kbps", options.bitrateKbps)
        put("codec", options.codec)
        put("enable_audio", options.enableAudio)
        put("debug", options.debug)
        if (volumeDb != null) {
            put("volume_db", volumeDb)
        }
        if (receiver.rawTxt.isNotEmpty()) {
            val txt = JSONObject()
            receiver.rawTxt.forEach { (k, v) -> txt.put(k, v) }
            put("raw_txt", txt)
        }
    }
    return obj.toString()
}
