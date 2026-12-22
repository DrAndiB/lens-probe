package lu.andreasbraun.objectscan

import lu.andreasbraun.lensprobe.CameraInfo
import lu.andreasbraun.lensprobe.Px

/** What was really in force for one lens in one picture, as reported by the phone. */
data class LensState(
    val timestampNs: Long,
    val focusDiopters: Float? = null,
    val focusMoving: Boolean? = null,
    val exposureNs: Long? = null,
    val iso: Int? = null,
    val oisOn: Boolean? = null,
    val crop: List<Int>? = null,
    val intrinsics: List<Float>? = null,
)

data class ShotMeta(
    val index: Int,
    val detail: LensState,
    val wide: LensState,
    /** Device to world, x y z w, world z up, no fixed north. */
    val rotation: List<Float>?,
    val view: ViewDir?,
    val turnRadPerS: Double,
    val sharpness: Double,
    val automatic: Boolean,
) {
    val fileName: String get() = "%04d.jpg".format(java.util.Locale.ROOT, index)
}

data class LockInfo(
    val focusFixed: Boolean,
    val exposureFixed: Boolean,
    /** True if focus and exposure can be set for each lens on its own. */
    val perLens: Boolean,
    val stabiliserOff: Boolean?,
    val focusDiopters: Float?,
    val exposureNs: Long?,
    val iso: Int?,
    val light: Light,
    val sharpness: Double,
    val distortionCorrection: String,
)

/** Just enough JSON writing for [scanJson]. Always uses a decimal point. */
fun json(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Float -> if (v.isFinite()) v.toString() else "null"
    is Double -> if (v.isFinite()) v.toString() else "null"
    is Number -> v.toString()
    is Map<*, *> -> v.entries.joinToString(",", "{", "}") { "${json(it.key.toString())}:${json(it.value)}" }
    is Iterable<*> -> v.joinToString(",", "[", "]") { json(it) }
    else -> buildString {
        append('"')
        for (c in v.toString()) when {
            c == '"' || c == '\\' -> append('\\').append(c)
            c < ' ' -> append("\\u%04x".format(java.util.Locale.ROOT, c.code))
            else -> append(c)
        }
        append('"')
    }
}

private fun lens(name: String, id: String, i: CameraInfo, size: Px) = mapOf(
    "name" to name, "id" to id, "width" to size.w, "height" to size.h,
    "focal_mm" to i.focalMm, "sensor_mm" to listOf(i.sensorWidthMm, i.sensorHeightMm),
    "aperture" to i.apertures.firstOrNull(),
    "intrinsics" to i.intrinsics, "intrinsics_grid" to i.calibrationArray?.let { listOf(it.w, it.h) },
    "distortion" to i.distortion,
    "position_m" to i.poseTranslation, "rotation_xyzw" to i.poseRotation, "position_reference" to i.poseReference,
    "sensor_orientation" to i.sensorOrientation, "closest_focus_diopters" to i.minFocusDiopters,
)

private fun state(s: LensState) = mapOf(
    "timestamp_ns" to s.timestampNs, "focus_diopters" to s.focusDiopters, "focus_moving" to s.focusMoving,
    "exposure_ns" to s.exposureNs, "iso" to s.iso, "stabiliser_on" to s.oisOn, "crop" to s.crop,
    "intrinsics" to s.intrinsics,
)

/** The description that travels with the pictures. The processing script depends on these names. */
fun scanJson(name: String, device: String, app: String, setup: LensSetup, wideHasPosition: Boolean, lock: LockInfo, shots: List<ShotMeta>): String = json(
    mapOf(
        "format" to 1, "name" to name, "device" to device, "app" to app,
        "ring_fraction" to RING_FRACTION,
        "detail" to lens(setup.detail.name, setup.detailId, setup.detail.info, setup.detailSize),
        "wide" to lens(setup.wide.name, setup.wideId, setup.wide.info, setup.wideSize),
        "baseline_known" to wideHasPosition,
        "lock" to mapOf(
            "focus_fixed" to lock.focusFixed, "exposure_fixed" to lock.exposureFixed, "per_lens" to lock.perLens,
            "stabiliser_off" to lock.stabiliserOff, "focus_diopters" to lock.focusDiopters,
            "exposure_ns" to lock.exposureNs, "iso" to lock.iso, "light" to lock.light.name.lowercase(),
            "sharpness" to lock.sharpness, "distortion_correction" to lock.distortionCorrection,
        ),
        "shots" to shots.map {
            mapOf(
                "file" to it.fileName, "detail" to state(it.detail), "wide" to state(it.wide),
                "rotation_xyzw" to it.rotation, "azimuth" to it.view?.azimuth, "elevation" to it.view?.elevation,
                "turn_rad_s" to it.turnRadPerS, "sharpness" to it.sharpness, "automatic" to it.automatic,
            )
        },
    ),
)

/** Diameter of the circle on the screen that the object should stay inside, as a part of the short side. */
const val RING_FRACTION = 0.72
