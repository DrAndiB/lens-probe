package lu.andreasbraun.lensprobe

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size

/**
 * Reads what every camera ID says about itself. Nothing is opened. Calibration and lens positions
 * stay empty until the camera permission has been granted.
 */
class CameraReader(private val manager: CameraManager) {

    fun readAll(): List<CameraInfo> {
        val listed = manager.cameraIdList.toList()
        val found = LinkedHashMap<String, CameraInfo>()
        for (id in listed) read(id, true)?.let { found[id] = it }
        for (id in found.values.flatMap { it.physicalIds }) {
            if (id !in found) read(id, false)?.let { found[id] = it }
        }
        // Samsung phones often answer for IDs that they leave out of the official list.
        for (n in 0..HIGHEST_ID_TO_TRY) {
            val id = n.toString()
            if (id !in found) read(id, false)?.let { found[id] = it }
        }
        return found.values.toList()
    }

    fun concurrentIds(): List<Set<String>> =
        runCatching { manager.concurrentCameraIds.map { it.toSet() } }.getOrDefault(emptyList())

    private fun read(id: String, listed: Boolean): CameraInfo? {
        val c = try {
            manager.getCameraCharacteristics(id)
        } catch (e: Exception) {
            return null
        }
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        fun has(cap: Int) = cap in caps
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val highRes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val grid = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val exposure = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val logical = has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)

        return CameraInfo(
            id = id,
            listed = listed,
            facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraMetadata.LENS_FACING_FRONT -> Facing.FRONT
                CameraMetadata.LENS_FACING_EXTERNAL -> Facing.EXTERNAL
                else -> Facing.BACK
            },
            hardwareLevel = when (val l = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level 3"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "external"
                else -> "unknown ($l)"
            },
            capabilities = caps.map { CAPABILITY_NAMES[it] ?: "capability $it" },
            physicalIds = if (logical) c.physicalCameraIds.sorted() else emptyList(),
            syncType = when (c.get(CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE)) {
                CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_CALIBRATED -> "calibrated"
                CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE -> "approximate"
                else -> null
            },
            focalLengths = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty(),
            apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty(),
            sensorWidthMm = sensor?.width,
            sensorHeightMm = sensor?.height,
            pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.px(),
            maxPixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.px(),
            calibrationArray = grid?.let { Px(it.width(), it.height()) },
            minFocusDiopters = minFocus,
            focusScale = when (c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) {
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approximate"
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "uncalibrated"
                else -> null
            },
            intrinsics = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.toList(),
            distortion = c.get(CameraCharacteristics.LENS_DISTORTION)?.toList(),
            poseTranslation = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.toList(),
            poseRotation = c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.toList(),
            poseReference = when (val r = c.get(CameraCharacteristics.LENS_POSE_REFERENCE)) {
                null -> null
                CameraMetadata.LENS_POSE_REFERENCE_PRIMARY_CAMERA -> "primary camera"
                CameraMetadata.LENS_POSE_REFERENCE_GYROSCOPE -> "gyroscope"
                CameraMetadata.LENS_POSE_REFERENCE_UNDEFINED -> "undefined"
                else -> "reference $r"
            },
            yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888).px(),
            rawSizes = if (has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                map?.getOutputSizes(ImageFormat.RAW_SENSOR).px()
            } else emptyList(),
            highResSizes = highRes?.getOutputSizes(ImageFormat.YUV_420_888).px(),
            depthSizes = if (has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)) {
                map?.getOutputSizes(ImageFormat.DEPTH16).px()
            } else emptyList(),
            exposureNs = exposure?.let { it.lower to it.upper },
            iso = iso?.let { it.lower to it.upper },
            manualSensor = has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
            manualFocus = (minFocus ?: 0f) > 0f && CameraMetadata.CONTROL_AF_MODE_OFF in afModes,
            hasOis = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in ois,
            oisCanBeOff = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF in ois,
            realtimeClock = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
        )
    }

    private fun Size.px() = Px(width, height)
    private fun Array<Size>?.px(): List<Px> = this?.map { it.px() }.orEmpty()

    private companion object {
        const val HIGHEST_ID_TO_TRY = 160

        // Written as numbers because the newer names don't exist on every supported Android version.
        val CAPABILITY_NAMES = mapOf(
            0 to "basic", 1 to "manual sensor", 2 to "manual processing", 3 to "RAW",
            4 to "private reprocessing", 5 to "reads sensor settings", 6 to "burst", 7 to "YUV reprocessing",
            8 to "depth output", 9 to "high-speed video", 10 to "motion tracking", 11 to "logical multi-camera",
            12 to "monochrome", 13 to "secure image", 14 to "system only", 15 to "offline processing",
            16 to "ultra high resolution", 17 to "remosaic reprocessing", 18 to "10-bit", 19 to "stream use cases",
            20 to "colour profiles",
        )
    }
}
