package lu.andreasbraun.objectscan

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Where the camera stands as seen from the object, in degrees. The phone always points at the
 * object, so its orientation alone gives this. [azimuth] grows when walking to the right.
 */
data class ViewDir(val azimuth: Double, val elevation: Double) {
    fun angleTo(o: ViewDir): Double {
        val a = Math.toRadians(azimuth - o.azimuth)
        val e1 = Math.toRadians(elevation)
        val e2 = Math.toRadians(o.elevation)
        return Math.toDegrees(acos((sin(e1) * sin(e2) + cos(e1) * cos(e2) * cos(a)).coerceIn(-1.0, 1.0)))
    }
}

/** From Android's rotation matrix (row-major, device to world, world z up) of a rear camera. */
fun viewDir(r: FloatArray): ViewDir = ViewDir(
    azimuth = norm360(Math.toDegrees(atan2(r[5].toDouble(), r[2].toDouble()))),
    elevation = Math.toDegrees(asin(r[8].toDouble().coerceIn(-1.0, 1.0))),
)

fun norm360(d: Double): Double = ((d % 360) + 360) % 360

/** Signed shortest turn from [from] to [to], -180 to 180. */
fun turn(from: Double, to: Double): Double = norm360(to - from + 180) - 180

data class Ring(val low: Double, val high: Double, val sectors: Int) {
    val centre: Double get() = (low + high) / 2
}

enum class Move { LEFT, RIGHT, UP, DOWN }

/** The dome of views around the object: which ones are taken and where to go next. */
class Coverage(val rings: List<Ring> = DOME) {
    private val taken = LinkedHashSet<Pair<Int, Int>>()
    private val shots = ArrayList<ViewDir>()

    val total: Int get() = rings.sumOf { it.sectors }
    val done: Int get() = taken.size
    val shotCount: Int get() = shots.size
    fun cells(): Set<Pair<Int, Int>> = taken.toSet()

    fun cellOf(d: ViewDir): Pair<Int, Int>? {
        val ring = rings.indexOfFirst { d.elevation >= it.low && d.elevation < it.high }
        if (ring < 0) return null
        val n = rings[ring].sectors
        return ring to (floor(norm360(d.azimuth) / (360.0 / n)).toInt() % n)
    }

    /** True if a picture from here adds a view that is still missing. */
    fun wants(d: ViewDir): Boolean {
        val cell = cellOf(d) ?: return false
        return cell !in taken && shots.none { it.angleTo(d) < MIN_STEP }
    }

    fun add(d: ViewDir) {
        shots += d
        cellOf(d)?.let { taken += it }
    }

    /** The way to the closest missing view, or null once everything is covered. */
    fun next(from: ViewDir): Move? {
        val goal = rings.indices.flatMap { r ->
            val w = 360.0 / rings[r].sectors
            (0 until rings[r].sectors).filter { (r to it) !in taken }.map { ViewDir((it + 0.5) * w, rings[r].centre) }
        }.minByOrNull { it.angleTo(from) } ?: return null
        val up = goal.elevation - from.elevation
        // Sideways steps get shorter the higher the camera is.
        val side = turn(from.azimuth, goal.azimuth) * cos(from.elevation * PI / 180)
        return when {
            abs(up) > abs(side) -> if (up > 0) Move.UP else Move.DOWN
            else -> if (side > 0) Move.RIGHT else Move.LEFT
        }
    }

    companion object {
        const val MIN_STEP = 8.0

        /** About 15 degrees between neighbouring pictures all over the dome. */
        val DOME = listOf(
            Ring(-5.0, 27.0, 24), Ring(27.0, 52.0, 20), Ring(52.0, 76.0, 11), Ring(76.0, 90.1, 1),
        )
    }
}
