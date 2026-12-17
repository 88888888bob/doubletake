package dev.doubletake.android.capture

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import dev.doubletake.android.model.CameraDeviceOption

object CameraCatalog {
    private const val TAG = "CameraCatalog"

    fun listCameras(context: Context): List<CameraDeviceOption> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
        val ids = runCatching { manager.cameraIdList }
            .onFailure { Log.e(TAG, "failed to enumerate cameraIdList", it) }
            .getOrElse { return emptyList() }

        val result = ArrayList<CameraDeviceOption>(ids.size)
        var backIndex = 0
        var frontIndex = 0
        var extIndex = 0

        for (id in ids) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val sizes = map.getOutputSizes(SurfaceTexture::class.java)
            if (sizes == null || sizes.isEmpty()) continue

            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_EXTERNAL
            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val label = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> {
                    backIndex += 1
                    if (backIndex == 1) "后置主摄 ($id)" else "后置镜头 #$backIndex ($id)"
                }
                CameraCharacteristics.LENS_FACING_FRONT -> {
                    frontIndex += 1
                    if (frontIndex == 1) "前置摄像头 ($id)" else "前置镜头 #$frontIndex ($id)"
                }
                else -> {
                    extIndex += 1
                    "外接摄像头 #$extIndex ($id)"
                }
            }
            result.add(
                CameraDeviceOption(
                    id = id,
                    label = label,
                    lensFacing = facing,
                    sensorOrientation = orientation,
                )
            )
        }

        return result.sortedWith(
            compareBy<CameraDeviceOption> {
                when (it.lensFacing) {
                    CameraCharacteristics.LENS_FACING_BACK -> 0
                    CameraCharacteristics.LENS_FACING_FRONT -> 1
                    else -> 2
                }
            }.thenBy { it.id }
        )
    }
}
