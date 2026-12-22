package lu.andreasbraun.objectscan

import android.graphics.Bitmap

/** The C++ code in core/ that turns pictures into a model. See core/scan3d.h for what each call does. */
object Native {
    const val OK = 0
    const val STOPPED = 2

    init {
        System.loadLibrary("objectscan")
    }

    external fun create(
        lens: DoubleArray, shots: Int, rotations: DoubleArray, ring: Double, distance: Double, positionKnown: Boolean, straightened: Boolean,
        workers: Int, atOnce: Int, size: Int, partners: Int, cubes: Int,
    ): Long

    external fun free(job: Long)
    external fun log(job: Long, path: String)
    external fun cancel(job: Long)
    external fun progress(job: Long): Double
    external fun text(job: Long): String
    external fun features(job: Long, lens: Int, shot: Int, bitmap: Bitmap): Int
    external fun solve(job: Long): Int
    external fun placed(job: Long, shot: Int): Boolean
    external fun crop(job: Long, shot: Int, bitmap: Bitmap): Int
    external fun surface(job: Long): Int
    external fun save(job: Long, stl: String, ply: String): Int
    external fun numbers(job: Long): DoubleArray
}
