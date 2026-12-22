package lu.andreasbraun.lensprobe

/** Plain data without Android types, so grouping, maths and the report can be unit tested. */

data class Px(val w: Int, val h: Int) {
    val area: Long get() = w.toLong() * h
    override fun toString() = "${w}x$h"
}

enum class Facing { BACK, FRONT, EXTERNAL }

/** Everything one camera ID says about itself. A null means that the phone gives no value. */
data class CameraInfo(
    val id: String,
    val facing: Facing = Facing.BACK,
    /** True if the ID is in the official camera list, false if it only answers when asked directly. */
    val listed: Boolean = true,
    val hardwareLevel: String = "?",
    val capabilities: List<String> = emptyList(),
    /** Filled for a logical camera, which bundles several real lenses. */
    val physicalIds: List<String> = emptyList(),
    val syncType: String? = null,
    val focalLengths: List<Float> = emptyList(),
    val apertures: List<Float> = emptyList(),
    val sensorWidthMm: Float? = null,
    val sensorHeightMm: Float? = null,
    val pixelArray: Px? = null,
    val maxPixelArray: Px? = null,
    /** The pixel grid that the calibration values refer to. */
    val calibrationArray: Px? = null,
    val minFocusDiopters: Float? = null,
    val focusScale: String? = null,
    val intrinsics: List<Float>? = null,
    val distortion: List<Float>? = null,
    val poseTranslation: List<Float>? = null,
    val poseRotation: List<Float>? = null,
    val poseReference: String? = null,
    val yuvSizes: List<Px> = emptyList(),
    val rawSizes: List<Px> = emptyList(),
    val highResSizes: List<Px> = emptyList(),
    val depthSizes: List<Px> = emptyList(),
    val exposureNs: Pair<Long, Long>? = null,
    val iso: Pair<Int, Int>? = null,
    val manualSensor: Boolean = false,
    val manualFocus: Boolean = false,
    val hasOis: Boolean = false,
    val oisCanBeOff: Boolean = false,
    val realtimeClock: Boolean = false,
    val sensorOrientation: Int = 90,
) {
    val focalMm: Float? get() = focalLengths.firstOrNull()
    val isLogical: Boolean get() = physicalIds.isNotEmpty()
}

/** One way to get pictures from a lens: open [deviceId], and ask for [physicalId] inside it if set. */
data class Route(val deviceId: String, val physicalId: String? = null, val hidden: Boolean = false) {
    override fun toString() = buildString {
        append("camera ").append(deviceId)
        if (physicalId != null) append(" > lens ").append(physicalId)
        if (hidden) append(" (unlisted)")
    }
}

/** A real lens. Several camera IDs often lead to the same one. */
data class Lens(val key: String, val name: String, val info: CameraInfo, val routes: List<Route>)

/** A small grey picture, already turned upright. */
class Thumb(val w: Int, val h: Int, val luma: ByteArray)

data class StreamStat(
    val lensKey: String,
    val route: Route,
    val size: Px,
    val raw: Boolean,
    val frames: Int,
    val fps: Double?,
    val focalMm: Float? = null,
    val focusDiopters: Float? = null,
    val rollingShutterMs: Double? = null,
)

data class StreamOutcome(
    val ok: Boolean,
    val streams: List<StreamStat> = emptyList(),
    /** Typical time between the matching frames of two lenses. */
    val offsetMs: Double? = null,
    /** What the phone claims beforehand. Null if it gives no answer. */
    val declaredSupported: Boolean? = null,
    val error: String? = null,
)

data class LensTest(val lensKey: String, val yuv: StreamOutcome, val raw: StreamOutcome? = null)

data class PairTest(
    val a: String,
    val b: String,
    val preview: StreamOutcome,
    val full: StreamOutcome? = null,
    val raw: StreamOutcome? = null,
)

data class Probe(
    val device: String,
    val cameras: List<CameraInfo> = emptyList(),
    val lenses: List<Lens> = emptyList(),
    val concurrentIds: List<Set<String>> = emptyList(),
    val lensTests: List<LensTest> = emptyList(),
    val pairTests: List<PairTest> = emptyList(),
    /** False until a live test ran through to the end. */
    val testsComplete: Boolean = false,
) {
    val rearLenses: List<Lens> get() = lenses.filter { it.info.facing == Facing.BACK }
    /** Lenses whose reported position is a real one. */
    val positioned: Set<String> by lazy {
        lensesWithPosition(lenses, cameras.filter { it.isLogical }.map { it.id }.toSet())
    }

    fun baseline(a: Lens, b: Lens): Double? =
        if (a.key in positioned && b.key in positioned) baselineMm(a.info, b.info) else null

    fun lens(key: String): Lens? = lenses.firstOrNull { it.key == key }
    fun lensTest(key: String): LensTest? = lensTests.firstOrNull { it.lensKey == key }
}
