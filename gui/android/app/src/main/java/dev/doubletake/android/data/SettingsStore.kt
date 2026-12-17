package dev.doubletake.android.data

import android.content.Context
import android.util.Log
import dev.doubletake.android.model.AudioSourceMode
import dev.doubletake.android.model.DEFAULT_VOLUME_PERCENT
import dev.doubletake.android.model.MirrorOptions
import dev.doubletake.android.model.ResolutionPreset
import dev.doubletake.android.model.VideoSourceMode
import org.json.JSONObject

data class PersistedSettings(
    val options: MirrorOptions = MirrorOptions(),
    val volumePercent: Int = DEFAULT_VOLUME_PERCENT,
    val isMuted: Boolean = false,
    val isCameraPreviewEnabled: Boolean = true,
    val isCameraPreviewMirrored: Boolean = false,
    val favoriteKeys: Set<String> = emptySet(),
    val deviceAliases: Map<String, String> = emptyMap(),
    val manualHost: String = "",
    val manualPort: String = "7000",
)

class SettingsStore(context: Context) {
    companion object {
        private const val TAG = "SettingsStore"
        private const val PREFS_NAME = "doubletake_settings"

        private const val KEY_VIDEO_MODE = "video_source_mode"
        private const val KEY_CAMERA_ID = "camera_id"
        private const val KEY_CAMERA_ROTATION = "camera_rotation_degrees"
        private const val KEY_AUDIO_MODE = "audio_source_mode"
        private const val KEY_RESOLUTION_PRESET = "resolution_preset"
        private const val KEY_CUSTOM_WIDTH = "custom_width"
        private const val KEY_CUSTOM_HEIGHT = "custom_height"
        private const val KEY_FPS = "fps"
        private const val KEY_CODEC = "codec"
        private const val KEY_DEBUG = "debug"
        private const val KEY_VOLUME_PERCENT = "volume_percent"
        private const val KEY_IS_MUTED = "is_muted"
        private const val KEY_CAMERA_PREVIEW_ENABLED = "camera_preview_enabled"
        private const val KEY_CAMERA_PREVIEW_MIRRORED = "camera_preview_mirrored"
        private const val KEY_FAVORITES = "favorite_keys"
        private const val KEY_ALIASES_JSON = "device_aliases_json"
        private const val KEY_MANUAL_HOST = "manual_host"
        private const val KEY_MANUAL_PORT = "manual_port"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PersistedSettings {
        return try {
            val options = MirrorOptions(
                videoSourceMode = VideoSourceMode.fromWire(prefs.getString(KEY_VIDEO_MODE, null)),
                cameraId = prefs.getString(KEY_CAMERA_ID, "") ?: "",
                cameraRotationDegrees = ((prefs.getInt(KEY_CAMERA_ROTATION, 0) % 360) + 360) % 360,
                audioSourceMode = AudioSourceMode.fromWire(prefs.getString(KEY_AUDIO_MODE, null)),
                resolutionPreset = ResolutionPreset.fromWire(prefs.getString(KEY_RESOLUTION_PRESET, null)),
                customWidth = prefs.getInt(KEY_CUSTOM_WIDTH, 1920).coerceIn(320, 3840),
                customHeight = prefs.getInt(KEY_CUSTOM_HEIGHT, 1080).coerceIn(240, 2160),
                fps = prefs.getInt(KEY_FPS, 30).let { if (it in listOf(30, 60)) it else 30 },
                codec = prefs.getString(KEY_CODEC, "h264") ?: "h264",
                debug = prefs.getBoolean(KEY_DEBUG, false),
            )
            val volumePercent = prefs.getInt(KEY_VOLUME_PERCENT, DEFAULT_VOLUME_PERCENT).coerceIn(0, 100)
            val isMuted = prefs.getBoolean(KEY_IS_MUTED, false)
            val previewEnabled = prefs.getBoolean(KEY_CAMERA_PREVIEW_ENABLED, true)
            val previewMirrored = prefs.getBoolean(KEY_CAMERA_PREVIEW_MIRRORED, false)
            val favorites = prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()
            val aliases = parseAliases(prefs.getString(KEY_ALIASES_JSON, null))
            val manualHost = prefs.getString(KEY_MANUAL_HOST, "") ?: ""
            val manualPort = prefs.getString(KEY_MANUAL_PORT, "7000") ?: "7000"

            Log.i(
                TAG,
                "loaded settings: video=${options.videoSourceMode}, audio=${options.audioSourceMode}, " +
                    "res=${options.resolutionPreset}, fps=${options.fps}, codec=${options.codec}, " +
                    "vol=$volumePercent%, muted=$isMuted, favorites=${favorites.size}, aliases=${aliases.size}",
            )
            PersistedSettings(
                options = options,
                volumePercent = volumePercent,
                isMuted = isMuted,
                isCameraPreviewEnabled = previewEnabled,
                isCameraPreviewMirrored = previewMirrored,
                favoriteKeys = favorites,
                deviceAliases = aliases,
                manualHost = manualHost,
                manualPort = manualPort,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "failed to load settings, using defaults", t)
            PersistedSettings()
        }
    }

    fun save(settings: PersistedSettings) {
        try {
            val aliasesJson = JSONObject().apply {
                settings.deviceAliases.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) {
                        put(k, v)
                    }
                }
            }.toString()

            prefs.edit()
                .putString(KEY_VIDEO_MODE, settings.options.videoSourceMode.wireValue)
                .putString(KEY_CAMERA_ID, settings.options.cameraId)
                .putInt(KEY_CAMERA_ROTATION, ((settings.options.cameraRotationDegrees % 360) + 360) % 360)
                .putString(KEY_AUDIO_MODE, settings.options.audioSourceMode.wireValue)
                .putString(KEY_RESOLUTION_PRESET, settings.options.resolutionPreset.wireValue)
                .putInt(KEY_CUSTOM_WIDTH, settings.options.customWidth)
                .putInt(KEY_CUSTOM_HEIGHT, settings.options.customHeight)
                .putInt(KEY_FPS, settings.options.fps)
                .putString(KEY_CODEC, settings.options.codec)
                .putBoolean(KEY_DEBUG, settings.options.debug)
                .putInt(KEY_VOLUME_PERCENT, settings.volumePercent.coerceIn(0, 100))
                .putBoolean(KEY_IS_MUTED, settings.isMuted)
                .putBoolean(KEY_CAMERA_PREVIEW_ENABLED, settings.isCameraPreviewEnabled)
                .putBoolean(KEY_CAMERA_PREVIEW_MIRRORED, settings.isCameraPreviewMirrored)
                .putStringSet(KEY_FAVORITES, settings.favoriteKeys.toSet())
                .putString(KEY_ALIASES_JSON, aliasesJson)
                .putString(KEY_MANUAL_HOST, settings.manualHost)
                .putString(KEY_MANUAL_PORT, settings.manualPort)
                .apply()
        } catch (t: Throwable) {
            Log.e(TAG, "failed to save settings", t)
        }
    }

    private fun parseAliases(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.optString(key)
                if (key.isNotBlank() && value.isNotBlank()) {
                    map[key] = value
                }
            }
            map
        }.onFailure {
            Log.w(TAG, "failed to parse device aliases JSON: ${it.message}")
        }.getOrDefault(emptyMap())
    }
}
