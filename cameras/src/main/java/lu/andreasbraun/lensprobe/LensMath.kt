package lu.andreasbraun.lensprobe

import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Always a decimal point, whatever language the phone uses, so that reports can be compared. */
fun Number.fmt(decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", toDouble())

/** Focal length as if the sensor were 36 x 24 mm, compared over the picture diagonal. */
fun equivalentFocal(focalMm: Float, sensorW: Float, sensorH: Float): Double =
    focalMm * hypot(36.0, 24.0) / hypot(sensorW.toDouble(), sensorH.toDouble())

fun CameraInfo.equivalentMm(): Double? {
    val f = focalMm ?: return null
    val w = sensorWidthMm ?: return null
    val h = sensorHeightMm ?: return null
    if (f <= 0f || w <= 0f || h <= 0f) return null
    return equivalentFocal(f, w, h)
}

fun CameraInfo.horizontalFov(): Double? {
    val f = focalMm ?: return null
    val w = sensorWidthMm ?: return null
    if (f <= 0f || w <= 0f) return null
    return Math.toDegrees(2 * atan(w / (2.0 * f)))
}

/** Android gives the closest focus in dioptres (1 / metres). Zero means fixed focus. */
fun closestFocusCm(diopters: Float?): Double? = diopters?.takeIf { it > 0f }?.let { 100.0 / it }

fun lensName(info: CameraInfo): String {
    val eq = info.equivalentMm()
    val mm = eq?.let { " ${it.roundToInt()} mm" } ?: " (camera ${info.id})"
    val kind = when {
        info.facing == Facing.FRONT -> "Front"
        info.facing == Facing.EXTERNAL -> "External"
        eq == null -> "Rear"
        eq < 18 -> "Ultrawide"
        eq < 35 -> "Main"
        else -> "Tele"
    }
    return kind + mm
}

private fun lensKey(info: CameraInfo): String {
    val f = info.focalMm ?: return "id:${info.id}"
    val w = info.sensorWidthMm ?: return "id:${info.id}"
    return "${info.facing}|${f.fmt(2)}|${w.fmt(1)}"
}

/**
 * Phones list the same lens under several IDs. IDs with the same side, focal length and sensor
 * width are taken as one lens, and every way to reach it is kept, the most direct one first.
 */
fun groupLenses(cameras: List<CameraInfo>): List<Lens> {
    val byId = cameras.associateBy { it.id }
    val insideLogical = cameras.flatMap { it.physicalIds }.toSet()
    val routes = LinkedHashMap<String, MutableList<Pair<Int, Route>>>()
    val infos = LinkedHashMap<String, MutableList<CameraInfo>>()

    for (cam in cameras) {
        val key = lensKey(cam)
        infos.getOrPut(key) { mutableListOf() } += cam
        val list = routes.getOrPut(key) { mutableListOf() }
        when {
            cam.listed -> list += (if (cam.isLogical) 2 else 0) to Route(cam.id)
            // A lens inside a logical camera can't be opened by its own ID, only through its parent.
            cam.id !in insideLogical -> list += 3 to Route(cam.id, hidden = true)
        }
        for (p in cam.physicalIds) {
            val lens = byId[p] ?: continue
            routes.getOrPut(lensKey(lens)) { mutableListOf() } +=
                (if (cam.listed) 1 else 4) to Route(cam.id, p, hidden = !cam.listed)
        }
    }
    return infos.map { (key, list) ->
        val best = list.sortedWith(
            compareBy<CameraInfo>({ it.isLogical }, { calibrationKind(it).ordinal }, { !it.listed })
        ).first()
        val ways = routes[key].orEmpty().sortedBy { it.first }.map { it.second }.distinct()
        Lens(key, lensName(best), best, ways)
    }.sortedWith(compareBy({ it.info.facing.ordinal }, { it.info.equivalentMm() ?: 999.0 }))
}

/** Ordered from most to least useful. */
enum class Calibration { MEASURED, NOMINAL, NONE }

/**
 * Some phones fill the calibration field with zeros or with textbook values. In a real factory
 * calibration the optical centre is almost never exactly the middle of the sensor.
 */
fun calibrationKind(info: CameraInfo): Calibration {
    val k = info.intrinsics ?: return Calibration.NONE
    if (k.size < 4 || k[0] <= 0f || k[1] <= 0f) return Calibration.NONE
    val array = info.calibrationArray ?: return Calibration.MEASURED
    val centred = abs(k[2] - array.w / 2f) <= 0.5f && abs(k[3] - array.h / 2f) <= 0.5f
    return if (centred) Calibration.NOMINAL else Calibration.MEASURED
}

fun hasPose(info: CameraInfo): Boolean =
    info.poseTranslation?.size == 3 && info.poseRotation?.size == 4 && info.poseReference != "undefined"

/**
 * Keys of the lenses with a position worth using. Some phones fill in the main lens's position for
 * lenses that they have no value for. When several lenses share one position, only the lens that
 * the logical camera itself stands for (the reference) keeps it.
 */
fun lensesWithPosition(lenses: List<Lens>, logicalIds: Set<String>): Set<String> =
    lenses.filter { hasPose(it.info) }
        .groupBy { it.info.facing to it.info.poseTranslation }
        .flatMap { (_, same) ->
            if (same.size == 1) same
            else same.filter { l -> l.routes.any { it.physicalId == null && it.deviceId in logicalIds } }
        }
        .map { it.key }.toSet()

/** Distance between two lenses from their reported positions, or null if they say nothing useful. */
fun baselineMm(a: CameraInfo, b: CameraInfo): Double? {
    if (!hasPose(a) || !hasPose(b) || a.poseReference != b.poseReference) return null
    val ta = a.poseTranslation ?: return null
    val tb = b.poseTranslation ?: return null
    val d = sqrt((0..2).sumOf { val x = (ta[it] - tb[it]).toDouble(); x * x }) * 1000
    return d.takeIf { it > 0.1 }
}

/**
 * Rough depth noise of a lens pair for one matched point, assuming that a point can be matched
 * to a quarter of a pixel. The lens with the coarser picture sets the limit.
 */
fun stereoNoiseMm(distanceMm: Double, baselineMm: Double, a: CameraInfo, sa: Px, b: CameraInfo, sb: Px): Double? {
    fun focalPx(i: CameraInfo, s: Px): Double? {
        val f = i.focalMm ?: return null
        val w = i.sensorWidthMm?.takeIf { it > 0f } ?: return null
        return f / w.toDouble() * s.w
    }
    val f = minOf(focalPx(a, sa) ?: return null, focalPx(b, sb) ?: return null)
    if (f <= 0 || baselineMm <= 0) return null
    return distanceMm * distanceMm * 0.25 / (f * baselineMm)
}

private fun isFourThirds(p: Px) = abs(p.w * 3.0 / (p.h * 4.0) - 1) < 0.02

/** The largest 4:3 size up to 1440 x 1080, which phones handle for two lenses if they do at all. */
fun previewSize(sizes: List<Px>): Px? {
    val small = sizes.filter { it.w <= 1440 && it.h <= 1080 }
    return small.filter(::isFourThirds).maxByOrNull { it.area }
        ?: small.maxByOrNull { it.area }
        ?: sizes.minByOrNull { it.area }
}

fun largest(sizes: List<Px>): Px? = sizes.maxByOrNull { it.area }

fun fps(timestampsNs: List<Long>): Double? {
    if (timestampsNs.size < 2) return null
    val span = timestampsNs.last() - timestampsNs.first()
    return if (span <= 0) null else (timestampsNs.size - 1) * 1e9 / span
}

/** Median time between each frame of one lens and the closest frame of the other. */
fun medianOffsetMs(a: List<Long>, b: List<Long>): Double? {
    if (a.isEmpty() || b.isEmpty()) return null
    val from = maxOf(a.first(), b.first())
    val to = minOf(a.last(), b.last())
    val inBoth = a.filter { it in from..to }.ifEmpty { a }
    val d = inBoth.map { t -> b.minOf { abs(it - t) } }.sorted()
    return d[d.size / 2] / 1e6
}

/** Shrinks the brightness plane of a camera frame and turns it upright. */
fun makeThumb(buf: ByteBuffer, rowStride: Int, pixelStride: Int, size: Px, rotation: Int, maxSide: Int = 320): Thumb {
    val step = maxOf(1, (maxOf(size.w, size.h) + maxSide - 1) / maxSide)
    val sw = size.w / step
    val sh = size.h / step
    val quarter = rotation % 180 != 0
    val w = if (quarter) sh else sw
    val h = if (quarter) sw else sh
    val out = ByteArray(w * h)
    for (y in 0 until sh) for (x in 0 until sw) {
        val v = buf.get(y * step * rowStride + x * step * pixelStride)
        val (tx, ty) = when (((rotation % 360) + 360) % 360) {
            90 -> (sh - 1 - y) to x
            180 -> (sw - 1 - x) to (sh - 1 - y)
            270 -> y to (sw - 1 - x)
            else -> x to y
        }
        out[ty * w + tx] = v
    }
    return Thumb(w, h, out)
}
