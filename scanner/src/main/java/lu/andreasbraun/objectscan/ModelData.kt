package lu.andreasbraun.objectscan

import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the model maker needs to know about a scan. Lens values in the order of S3D_LENS in core/scan3d.h. */
class ModelInput(
    val files: List<String>, val lens: DoubleArray, val rotations: DoubleArray, val ring: Double,
    val distanceMm: Double, val positionKnown: Boolean, val straightened: Boolean, val pictureWidth: Int,
)

private fun JSONArray?.numbers(count: Int): DoubleArray = DoubleArray(count) { i -> this?.optDouble(i, 0.0) ?: 0.0 }

private fun lensValues(l: JSONObject): List<Double> {
    val w = l.getDouble("width")
    val h = l.getDouble("height")
    val k = l.optJSONArray("intrinsics")
    val four = if (k != null && k.optDouble(0, 0.0) > 0) {
        val grid = l.optJSONArray("intrinsics_grid")
        val sx = w / (grid?.optDouble(0, w) ?: w)
        val sy = h / (grid?.optDouble(1, h) ?: h)
        listOf(k.getDouble(0) * sx, k.getDouble(1) * sy, k.getDouble(2) * sx, k.getDouble(3) * sy)
    } else {
        val f = l.getDouble("focal_mm") / l.getJSONArray("sensor_mm").getDouble(0) * w
        listOf(f, f, (w - 1) / 2, (h - 1) / 2)
    }
    val turn = l.optJSONArray("rotation_xyzw").numbers(4)
    // Without a value, assume a rear camera whose picture is turned by a quarter, as in nearly every phone
    val rotation = if (turn.all { it == 0.0 }) doubleArrayOf(0.70710678, -0.70710678, 0.0, 0.0) else turn
    return listOf(w, h) + four + l.optJSONArray("distortion").numbers(5).toList() + l.optJSONArray("position_m").numbers(3).toList() + rotation.toList()
}

/** Reads the scan.json that [scanJson] wrote. */
fun readScan(text: String): ModelInput {
    val scan = JSONObject(text)
    val lock = scan.getJSONObject("lock")
    val shots = scan.getJSONArray("shots")
    val usable = (0 until shots.length()).map { shots.getJSONObject(it) }.filter { it.optJSONArray("rotation_xyzw") != null }
    val focus = lock.optDouble("focus_diopters", 0.0)
    return ModelInput(
        files = usable.map { it.getString("file") },
        lens = (lensValues(scan.getJSONObject("detail")) + lensValues(scan.getJSONObject("wide"))).toDoubleArray(),
        rotations = usable.flatMap { it.getJSONArray("rotation_xyzw").numbers(4).toList() }.toDoubleArray(),
        ring = scan.getDouble("ring_fraction"),
        distanceMm = if (focus > 0.3) 1000 / focus else 0.0,
        positionKnown = scan.optBoolean("baseline_known"),
        straightened = lock.optString("distortion_correction") == "on",
        pictureWidth = scan.getJSONObject("detail").getInt("width"),
    )
}

data class ModelInfo(
    val length: Double, val width: Double, val height: Double, val realSize: Boolean, val triangles: Int, val cubeMm: Double,
    val placed: Int, val pictures: Int, val patchy: Boolean, val seconds: Int, val notes: List<String>,
) {
    fun toJson(): String = json(
        mapOf(
            "length" to length, "width" to width, "height" to height, "real_size" to realSize, "triangles" to triangles, "cube_mm" to cubeMm,
            "placed" to placed, "pictures" to pictures, "patchy" to patchy, "seconds" to seconds, "notes" to notes,
        ),
    )

    companion object {
        fun fromJson(text: String): ModelInfo {
            val o = JSONObject(text)
            val n = o.getJSONArray("notes")
            return ModelInfo(
                o.getDouble("length"), o.getDouble("width"), o.getDouble("height"), o.getBoolean("real_size"), o.getInt("triangles"), o.getDouble("cube_mm"),
                o.getInt("placed"), o.getInt("pictures"), o.getBoolean("patchy"), o.getInt("seconds"), (0 until n.length()).map { n.getString(it) },
            )
        }
    }
}

/** A model for the screen: per point three floats place, three floats direction and four bytes colour. */
class ModelMesh(val vertices: ByteBuffer, val corners: ByteBuffer, val cornerCount: Int, val centre: FloatArray, val radius: Float) {
    companion object {
        const val STRIDE = 28
    }
}

/** Reads the files that core/surface.cpp writes, not PLY in general. */
fun readPly(input: InputStream): ModelMesh {
    fun line() = buildString {
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException()
            if (c == '\n'.code) break
            append(c.toChar())
        }
    }
    var points = 0
    var faces = 0
    while (true) {
        val l = line()
        if (l.startsWith("element vertex ")) points = l.substringAfterLast(' ').toInt()
        if (l.startsWith("element face ")) faces = l.substringAfterLast(' ').toInt()
        if (l == "end_header") break
    }
    fun block(size: Int): ByteArray {
        val b = ByteArray(size)
        var at = 0
        while (at < size) {
            val n = input.read(b, at, size - at)
            if (n < 0) throw EOFException()
            at += n
        }
        return b
    }
    val v = block(points * 27)
    val f = block(faces * 13)
    val vertices = ByteBuffer.allocateDirect(points * ModelMesh.STRIDE).order(ByteOrder.nativeOrder())
    val read = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN)
    val low = FloatArray(3) { Float.MAX_VALUE }
    val high = FloatArray(3) { -Float.MAX_VALUE }
    for (i in 0 until points) {
        vertices.put(v, i * 27, 27).put(-1)
        for (a in 0..2) {
            val x = read.getFloat(i * 27 + a * 4)
            low[a] = minOf(low[a], x)
            high[a] = maxOf(high[a], x)
        }
    }
    val corners = ByteBuffer.allocateDirect(faces * 12).order(ByteOrder.nativeOrder())
    for (i in 0 until faces) corners.put(f, i * 13 + 1, 12)
    vertices.rewind()
    corners.rewind()
    val centre = FloatArray(3) { (low[it] + high[it]) / 2 }
    val radius = kotlin.math.sqrt((0..2).sumOf { ((high[it] - low[it]) / 2.0).let { d -> d * d } }).toFloat()
    return ModelMesh(vertices, corners, faces * 3, centre, radius)
}
