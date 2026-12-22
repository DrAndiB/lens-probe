package lu.andreasbraun.objectscan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ModelProblem(message: String) : Exception(message)
class ModelStopped : Exception()

/** Turns one saved scan into a model on this phone. [run] blocks for as long as that takes. */
class ModelMaker(private val folder: File, private val cores: Int, private val freeMegabytes: Long, private val log: RunLog) {

    private val guard = Any()
    private var job = 0L
    private var stopped = false

    fun cancel() = synchronized(guard) {
        stopped = true
        if (job != 0L) Native.cancel(job)
    }

    fun run(stl: File, ply: File, progress: (label: String, part: Float) -> Unit): ModelInfo {
        val began = SystemClock.elapsedRealtime()
        val scan = readScan(File(folder, "scan.json").readText())
        val shots = scan.files.size
        if (shots < 8) throw ModelProblem("Only $shots pictures. A scan needs at least 8, better 40.")
        val atOnce = ((freeMegabytes - 700) / 150).toInt().coerceIn(1, 4)
        // Searching a picture for points takes about 200 MB
        val searches = ((freeMegabytes - 500) / 250).toInt().coerceIn(1, minOf(4, cores))
        log.line("$shots pictures, $cores cores, $freeMegabytes MB free, $searches searches and $atOnce stereo pairs at a time")
        val created = Native.create(
            scan.lens, shots, scan.rotations, scan.ring, scan.distanceMm, scan.positionKnown, scan.straightened,
            workers = maxOf(1, cores - 1), atOnce = atOnce,
            size = 700, partners = 3, cubes = 260,
        )
        check(created != 0L) { "The scan description is damaged." }
        synchronized(guard) {
            job = created
            if (stopped) Native.cancel(job)
        }
        Native.log(job, log.file.path)
        try {
            // Half size is plenty for finding out where the pictures were taken
            val reduce = if (scan.pictureWidth > 3000) 2 else 1
            val all = (0 until shots).flatMap { listOf(0 to it, 1 to it) }
            each(all, searches, { progress("Looking for matching points", 0.18f * it) }) { (lens, shot) ->
                withPicture(if (lens == 0) "detail" else "wide", scan.files[shot], reduce) { Native.features(job, lens, shot, it) }
            }
            watch({ progress("Working out where each picture was taken", 0.18f + 0.32f * it) }) { Native.solve(job) }
            log.line("cutting out the object")
            each((0 until shots).filter { Native.placed(job, it) }, minOf(3, searches), { progress("Cutting out the object", 0.5f + 0.05f * it) }) { shot ->
                withPicture("detail", scan.files[shot], 1) { Native.crop(job, shot, it) }
            }
            watch({ progress("Measuring the surface", 0.55f + 0.44f * it) }) { Native.surface(job) }
            progress("Saving", 0.99f)
            log.line("saving")
            if (Native.save(job, stl.path, ply.path) != Native.OK) throw ModelProblem("The model could not be saved. Is the storage full?")
            val n = Native.numbers(job)
            return ModelInfo(
                length = n[0], width = n[1], height = n[2], realSize = n[3] != 0.0, triangles = n[4].toInt(), cubeMm = n[5],
                placed = n[6].toInt(), pictures = shots, patchy = n[10] != 0.0,
                seconds = ((SystemClock.elapsedRealtime() - began) / 1000).toInt(), notes = Native.text(job).lines().filter { it.isNotBlank() },
            )
        } finally {
            synchronized(guard) {
                Native.free(job)
                job = 0L
            }
        }
    }

    private fun accept(code: Int) {
        when (code) {
            Native.OK -> Unit
            Native.STOPPED -> throw ModelStopped()
            else -> throw ModelProblem(Native.text(job).ifBlank { "A picture could not be read." })
        }
    }

    private fun withPicture(lens: String, file: String, reduce: Int, use: (Bitmap) -> Int): Int {
        val options = BitmapFactory.Options().apply {
            inSampleSize = reduce
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val picture = BitmapFactory.decodeFile(File(folder, "images/$lens/$file").path, options) ?: throw ModelProblem("The picture $lens/$file is damaged or missing.")
        try {
            return use(picture)
        } finally {
            picture.recycle()
        }
    }

    /** Runs [work] for all items on several threads and stops at the first problem. */
    private fun <T> each(items: List<T>, threads: Int, progress: (Float) -> Unit, work: (T) -> Int) {
        val pool = Executors.newFixedThreadPool(threads)
        val done = AtomicInteger()
        try {
            pool.invokeAll(items.map { item -> Callable { work(item).also { if (it == Native.OK) progress(done.incrementAndGet().toFloat() / items.size) } } })
                .forEach { accept(it.get()) }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdown()
        }
    }

    /** Reports the progress of one long native call. */
    private fun watch(progress: (Float) -> Unit, work: () -> Int) {
        var running = true
        val reporter = thread(name = "object-scan-progress") {
            while (synchronized(guard) { running }) {
                progress(Native.progress(job).toFloat().coerceIn(0f, 1f))
                Thread.sleep(200)
            }
        }
        val code = try {
            work()
        } finally {
            synchronized(guard) { running = false }
            reporter.join()
        }
        accept(code)
    }
}
