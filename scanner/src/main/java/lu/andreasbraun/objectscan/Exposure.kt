package lu.andreasbraun.objectscan

enum class Light { GOOD, LOW, TOO_DARK }

data class ExposurePlan(val timeNs: Long, val iso: Int, val light: Light)

private const val MS = 1_000_000L

/**
 * Turns the automatic exposure into a fixed one that is short enough to walk with. Lamps flicker
 * 100 times a second in Europe and 120 times in the US. A shorter exposure than one flicker leaves
 * dark bands in the picture, so indoors exactly one flicker is used, and only daylight gets less.
 */
fun planExposure(
    meteredNs: Long,
    meteredIso: Int,
    timeRange: LongRange,
    isoRange: IntRange,
    flickerHz: Int?,
): ExposurePlan {
    val light = meteredNs.toDouble() * meteredIso
    val base = when {
        flickerHz == 60 -> 8_333_333L
        flickerHz == 50 || meteredNs >= 8 * MS -> 10 * MS
        else -> 4 * MS
    }
    val wantedIso = light / base
    val (time, iso) = when {
        // So bright that even the lowest ISO needs a shorter time.
        wantedIso < isoRange.first -> (light / isoRange.first).toLong() to isoRange.first
        else -> base to minOf(wantedIso.toInt(), isoRange.last, 3200)
    }
    return ExposurePlan(
        time.coerceIn(timeRange.first, timeRange.last),
        iso.coerceIn(isoRange.first, isoRange.last),
        when {
            wantedIso > 3200 -> Light.TOO_DARK
            wantedIso > 1600 -> Light.LOW
            else -> Light.GOOD
        },
    )
}

/** ISO for a second lens that shares the exposure time but gathers a different amount of light. */
fun matchIso(meteredNs: Long, meteredIso: Int, timeNs: Long, isoRange: IntRange): Int =
    (meteredNs.toDouble() * meteredIso / timeNs).toInt().coerceIn(isoRange.first, isoRange.last)

/** How far the picture smears during one exposure while the phone turns, in pixels. */
fun blurPixels(turnRadPerS: Double, exposureNs: Long, focalPx: Double): Double =
    turnRadPerS * exposureNs / 1e9 * focalPx
