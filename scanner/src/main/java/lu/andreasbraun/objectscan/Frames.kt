package lu.andreasbraun.objectscan

import lu.andreasbraun.lensprobe.Px
import java.nio.ByteBuffer

/** One plane of a camera frame, without Android types. */
class PlaneData(val buf: ByteBuffer, val rowStride: Int, val pixelStride: Int)

private fun ByteBuffer.readRow(start: Int, into: ByteArray, count: Int) {
    position(start)
    // The very last row of a plane often ends early.
    get(into, 0, minOf(count, remaining()))
}

/** Copies a full frame into the layout that Android's JPEG encoder takes (Y, then V and U in turn). */
fun toNv21(size: Px, y: PlaneData, u: PlaneData, v: PlaneData, out: ByteArray) {
    val yb = y.buf.duplicate()
    if (y.pixelStride == 1) {
        for (r in 0 until size.h) {
            yb.position(r * y.rowStride)
            yb.get(out, r * size.w, size.w)
        }
    } else {
        for (r in 0 until size.h) for (c in 0 until size.w) out[r * size.w + c] = yb.get(r * y.rowStride + c * y.pixelStride)
    }
    val cw = size.w / 2
    val ub = u.buf.duplicate()
    val vb = v.buf.duplicate()
    val ur = ByteArray((cw - 1) * u.pixelStride + 1)
    val vr = ByteArray((cw - 1) * v.pixelStride + 1)
    var o = size.w * size.h
    for (r in 0 until size.h / 2) {
        ub.readRow(r * u.rowStride, ur, ur.size)
        vb.readRow(r * v.rowStride, vr, vr.size)
        for (c in 0 until cw) {
            out[o++] = vr[c * v.pixelStride]
            out[o++] = ur[c * u.pixelStride]
        }
    }
}

/** Shrinks a frame to a small colour picture for the screen. Not turned upright yet. */
class PreviewMaker(private val size: Px, private val step: Int) {
    val w = size.w / step
    val h = size.h / step
    val pixels = IntArray(w * h)
    private val yr = ByteArray(size.w)
    private val ur = ByteArray(size.w + 2)
    private val vr = ByteArray(size.w + 2)

    fun make(y: PlaneData, u: PlaneData, v: PlaneData) {
        val yb = y.buf.duplicate()
        val ub = u.buf.duplicate()
        val vb = v.buf.duplicate()
        val uvLen = (size.w / 2 - 1) * u.pixelStride + 1
        for (r in 0 until h) {
            val sy = r * step
            yb.readRow(sy * y.rowStride, yr, size.w)
            ub.readRow(sy / 2 * u.rowStride, ur, uvLen)
            vb.readRow(sy / 2 * v.rowStride, vr, uvLen)
            for (c in 0 until w) {
                val sx = c * step
                val l = yr[sx].toInt() and 0xFF
                val cu = (ur[sx / 2 * u.pixelStride].toInt() and 0xFF) - 128
                val cv = (vr[sx / 2 * v.pixelStride].toInt() and 0xFF) - 128
                val red = clip(l + (359 * cv shr 8))
                val green = clip(l - (88 * cu + 183 * cv shr 8))
                val blue = clip(l + (454 * cu shr 8))
                pixels[r * w + c] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
    }

    private fun clip(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v
}

class Focus(val sharpness: Double, val brightness: Double)

/**
 * Measures the middle of the frame, where the object is. Sharpness is the share of fine detail in
 * all detail, so it can be compared between different sides of an object.
 */
fun measureFocus(size: Px, y: PlaneData, part: Double): Focus {
    val side = (minOf(size.w, size.h) * part).toInt()
    val x0 = maxOf(4, (size.w - side) / 2)
    val x1 = minOf(size.w - 5, x0 + side)
    val y0 = (size.h - side) / 2
    val row = ByteArray(size.w)
    val b = y.buf.duplicate()
    var fine = 0.0
    var coarse = 0.0
    var sum = 0L
    var n = 0
    for (r in y0 until y0 + side step 6) {
        b.readRow(r * y.rowStride, row, size.w)
        for (x in x0 until x1 step 2) {
            val d1 = (row[x + 1].toInt() and 0xFF) - (row[x - 1].toInt() and 0xFF)
            val d4 = (row[x + 4].toInt() and 0xFF) - (row[x - 4].toInt() and 0xFF)
            fine += d1 * d1
            coarse += d4 * d4
            sum += row[x].toInt() and 0xFF
            n++
        }
    }
    return Focus(if (coarse <= 0.0) 0.0 else fine / coarse, if (n == 0) 0.0 else sum.toDouble() / n)
}
