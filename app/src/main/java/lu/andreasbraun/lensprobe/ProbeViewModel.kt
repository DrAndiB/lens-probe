package lu.andreasbraun.lensprobe

import android.app.Application
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import kotlin.concurrent.thread

class Progress(val done: Int, val total: Int, val label: String)

class ProbeViewModel(app: Application) : AndroidViewModel(app) {

    private val manager = app.getSystemService(CameraManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    var probe by mutableStateOf(Probe(deviceLine()))
        private set
    var reading by mutableStateOf(false)
        private set
    var readError by mutableStateOf<String?>(null)
        private set

    /** Not null while the live test is running. */
    var progress by mutableStateOf<Progress?>(null)
        private set
    val thumbs = mutableStateMapOf<String, Thumb>()

    private var tester: StreamTester? = null

    fun read() {
        if (reading || probe.cameras.isNotEmpty()) return
        reading = true
        readError = null
        thread(name = "lens-probe-read") {
            val result = runCatching {
                val reader = CameraReader(manager)
                val cameras = reader.readAll()
                Probe(deviceLine(), cameras, groupLenses(cameras), reader.concurrentIds())
            }
            main.post {
                reading = false
                result.onSuccess { probe = it }
                    .onFailure { readError = it.message ?: it.javaClass.simpleName }
            }
        }
    }

    fun startTest() {
        if (progress != null || probe.lenses.isEmpty()) return
        val start = probe.copy(lensTests = emptyList(), pairTests = emptyList(), testsComplete = false)
        val rear = start.rearLenses
        probe = start
        thumbs.clear()
        val t = StreamTester(manager)
        tester = t
        t.onThumb = { key, thumb -> main.post { thumbs[key] = thumb } }
        progress = Progress(0, rear.size + lensPairs(rear).size, "Starting")
        thread(name = "lens-probe-test") {
            try {
                runAll(t, rear)
            } finally {
                t.close()
                main.post {
                    progress = null
                    tester = null
                }
            }
        }
    }

    /** Results so far are kept, but the test is marked as incomplete. */
    fun stopTest() {
        tester?.cancelled = true
    }

    override fun onCleared() = stopTest()

    private fun runAll(t: StreamTester, rear: List<Lens>) {
        var done = 0
        var total = rear.size + lensPairs(rear).size
        fun step(label: String) {
            val p = Progress(done, total, label)
            main.post { progress = p }
        }

        val tests = ArrayList<LensTest>()
        for (lens in rear) {
            step(lens.name)
            val test = testLens(t, lens)
            if (t.cancelled) return
            tests += test
            done++
            main.post { probe = probe.copy(lensTests = probe.lensTests + test) }
        }

        val working = rear.filter { l -> tests.first { it.lensKey == l.key }.yuv.ok }
        val pairs = lensPairs(working)
        total = rear.size + pairs.size
        for ((a, b) in pairs) {
            step("${a.name} + ${b.name}")
            val test = testPair(t, a, b)
            if (t.cancelled) return
            done++
            main.post { probe = probe.copy(pairTests = probe.pairTests + test) }
        }
        main.post { probe = probe.copy(testsComplete = true) }
    }

    private fun testLens(t: StreamTester, lens: Lens): LensTest {
        val size = previewSize(lens.info.yuvSizes)
            ?: return LensTest(lens.key, StreamOutcome(false, error = "no usable picture size"))
        val (route, yuv) = firstWorking(lens.routes.take(4)) { t.run(listOf(StreamRequest(lens, it, size))) }
        val rawSize = largest(lens.info.rawSizes)
        if (rawSize == null || route == null) return LensTest(lens.key, yuv)
        val others = lens.routes.filter { it != route && !it.hidden }.take(2)
        val (_, raw) = firstWorking(listOf(route) + others) { t.run(listOf(StreamRequest(lens, it, rawSize, raw = true))) }
        return LensTest(lens.key, yuv, raw)
    }

    private fun testPair(t: StreamTester, a: Lens, b: Lens): PairTest {
        fun run(r: Pair<Route, Route>, sa: Px?, sb: Px?, raw: Boolean = false): StreamOutcome? {
            if (sa == null || sb == null) return null
            return t.run(listOf(StreamRequest(a, r.first, sa, raw), StreamRequest(b, r.second, sb, raw)))
        }

        val sa = previewSize(a.info.yuvSizes)
        val sb = previewSize(b.info.yuvSizes)
        val (routes, preview) = firstWorking(pairRoutes(a, b)) {
            run(it, sa, sb) ?: StreamOutcome(false, error = "no usable picture size")
        }
        if (routes == null) return PairTest(a.key, b.key, preview)
        return PairTest(
            a.key, b.key, preview,
            full = run(routes, largest(a.info.yuvSizes), largest(b.info.yuvSizes)),
            raw = run(routes, largest(a.info.rawSizes), largest(b.info.rawSizes), raw = true),
        )
    }

    private companion object {
        fun deviceLine() = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY}"
    }
}
