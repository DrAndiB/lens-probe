package lu.andreasbraun.objectscan

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import lu.andreasbraun.lensprobe.CameraReader
import lu.andreasbraun.lensprobe.groupLenses
import lu.andreasbraun.lensprobe.lensesWithPosition
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

enum class Page { HOME, CAPTURE, SCAN }
enum class Stage { STARTING, AIMING, LOCKING, CAPTURING, SAVING }

/** A frame for the screen. A new object each time, so that the screen notices the change. */
class PreviewFrame(val bitmap: Bitmap)

/** A model that is being made. [scan] is its name, [part] runs from 0 to 1. */
class Making(val scan: String, val label: String, val part: Float)

class Live(val view: ViewDir?, val hint: Hint?, val move: Move?, val cells: Set<Pair<Int, Int>>, val shots: Int)

class ScanViewModel(app: Application) : AndroidViewModel(app), ScanCamera.Listener {

    private val manager = app.getSystemService(CameraManager::class.java)
    private val store = ScanStore(app)
    private val orientation = Orientation(app)
    private val diagnostics = Diagnostics(app).also { it.watch() }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    var page by mutableStateOf(Page.HOME)
        private set
    var stage by mutableStateOf(Stage.STARTING)
        private set
    var setups by mutableStateOf<List<LensSetup>?>(null)
        private set
    var chosen by mutableStateOf(0)

    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Android plays the shutter sound at a fixed volume that an app can't lower, so it's on or off. */
    var soundOn by mutableStateOf(settings.getBoolean("sound", true))
        private set

    fun switchSound(on: Boolean) {
        soundOn = on
        settings.edit().putBoolean("sound", on).apply()
    }

    var scans by mutableStateOf<List<SavedScan>>(emptyList())
        private set
    var current by mutableStateOf<SavedScan?>(null)
        private set
    var preview by mutableStateOf<PreviewFrame?>(null)
        private set
    var live by mutableStateOf(Live(null, null, null, emptySet(), 0))
        private set
    var lock by mutableStateOf<LockInfo?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var exporting by mutableStateOf<Float?>(null)
        private set

    /** Not null while a model is being made. */
    var making by mutableStateOf<Making?>(null)
        private set

    /** The model of the scan that is open, if it has one. */
    var model by mutableStateOf<Pair<ModelInfo, ModelMesh>?>(null)
        private set
    private var maker: ModelMaker? = null

    /** Told on the main thread each time a picture was taken. */
    var onTaken: (() -> Unit)? = null

    private var positioned: Set<String> = emptySet()

    /** The real size follows from the distance between the two lenses, if the phone reports it. */
    fun knowsSize(s: LensSetup) = s.detail.key in positioned && s.wide.key in positioned
    private var camera: ScanCamera? = null

    // Used on the camera thread only, once a scan has started.
    private class Run(val name: String, val lock: LockInfo, val gate: ShotGate, val coverage: Coverage)
    @Volatile private var run: Run? = null
    @Volatile private var inFlight = false
    @Volatile private var manualShot = false
    private var shots: List<ShotMeta> = emptyList()
    private var lastFocus = Focus(0.0, 0.0)
    private val saving = AtomicInteger()

    /** Not null if the app was closed unexpectedly and the person hasn't dealt with that yet. */
    var closed by mutableStateOf<Closed?>(null)
        private set

    fun forgetClosed() {
        closed?.let { settings.edit().putLong("closed", it.time).apply() }
        closed = null
    }

    /** Collects the report and hands it over as text and as a file. */
    fun report(use: (text: String, file: Uri) -> Unit) = worker.execute {
        val result = runCatching {
            val text = diagnostics.report(store.list(), store::lock)
            text to store.exportReport(text)
        }
        main.post { result.onSuccess { use(it.first, it.second) }.onFailure { message = "No report: ${it.message ?: it.javaClass.simpleName}" } }
    }

    init {
        refresh()
        val known = settings.getLong("closed", 0)
        worker.execute {
            val c = runCatching { diagnostics.lastClosed(known) }.getOrNull()
            main.post { closed = c }
        }
    }

    private fun refresh() = worker.execute {
        val list = store.list()
        main.post { scans = list }
    }

    /** Needs the camera permission, otherwise the phone hides the calibration. */
    fun findLenses() {
        if (setups != null) return
        worker.execute {
            val found = runCatching {
                val cams = CameraReader(manager).readAll()
                val lenses = groupLenses(cams)
                findSetups(lenses) to lensesWithPosition(lenses, cams.filter { it.isLogical }.map { it.id }.toSet())
            }.getOrDefault(emptyList<LensSetup>() to emptySet())
            main.post {
                positioned = found.second
                setups = found.first
            }
        }
    }

    // ---- Capture

    fun startCapture() {
        val setup = setups?.getOrNull(chosen) ?: return
        if (making != null) return // the camera and the model maker together need too much memory
        if (!orientation.start()) {
            message = "This phone has no gyroscope, which the scan needs."
            return
        }
        message = null
        lock = null
        preview = null
        shots = emptyList()
        run = null
        inFlight = false
        manualShot = false
        live = Live(null, null, null, emptySet(), 0)
        stage = Stage.STARTING
        page = Page.CAPTURE
        try {
            camera = ScanCamera(manager, setup, this).also { it.open() }
        } catch (e: Exception) {
            onCameraError(e.message ?: e.javaClass.simpleName)
        }
    }

    fun lockAndStart() {
        if (stage != Stage.AIMING) return
        stage = Stage.LOCKING
        camera?.lock()
    }

    fun shootNow() {
        if (stage == Stage.CAPTURING) manualShot = true
    }

    /** Also used when the app goes to the background: what has been taken so far is kept. */
    fun finish() {
        if (page != Page.CAPTURE || stage == Stage.SAVING) return
        val name = run?.name
        camera?.close()
        camera = null
        orientation.stop()
        run = null
        if (name == null) {
            page = Page.HOME
            return
        }
        stage = Stage.SAVING
        worker.execute {
            val info = store.info(name)
            if (info.pictures == 0) store.delete(name)
            val list = store.list()
            main.post {
                scans = list
                current = info.takeIf { it.pictures > 0 }
                model = null
                page = if (info.pictures > 0) Page.SCAN else Page.HOME
            }
        }
    }

    override fun onPreview(bitmap: Bitmap, focus: Focus, exposureNs: Long) {
        lastFocus = focus
        val r = run
        val here = orientation.latest?.view
        var hint: Hint? = null
        var move: Move? = null
        if (r != null && here != null) {
            val g = r.gate.check(here, orientation.turnRate, exposureNs, focus.sharpness)
            hint = g.hint
            move = g.move
            if (!inFlight && (g.take || manualShot)) {
                inFlight = true
                automatic = !manualShot
                manualShot = false
                camera?.shoot()
            }
        }
        val state = Live(here, hint, move, r?.coverage?.cells().orEmpty(), r?.coverage?.shotCount ?: 0)
        val frame = PreviewFrame(bitmap)
        main.post {
            if (page != Page.CAPTURE) return@post
            preview = frame
            live = state
            if (stage == Stage.STARTING) stage = Stage.AIMING
        }
    }

    private var automatic = true

    override fun onLocked(info: LockInfo) {
        val setup = camera?.setup ?: return
        val coverage = Coverage()
        run = Run(store.create(), info, ShotGate(coverage, info.sharpness, setup.focalPx), coverage)
        main.post {
            if (page != Page.CAPTURE) return@post
            lock = info
            stage = Stage.CAPTURING
        }
    }

    override fun onShot(frames: FramePair, detail: LensState, wide: LensState) {
        val cam = camera
        val r = run
        inFlight = false
        if (cam == null || r == null) return
        val pose = orientation.at(detail.timestampNs)
        val meta = ShotMeta(
            index = shots.size + 1, detail = detail, wide = wide,
            rotation = pose?.quaternion?.toList(), view = pose?.view,
            turnRadPerS = orientation.turnRate, sharpness = lastFocus.sharpness, automatic = automatic,
        )
        shots = shots + meta
        pose?.view?.let { r.coverage.add(it) }
        val all = shots
        saving.incrementAndGet()
        worker.execute {
            try {
                store.savePictures(r.name, meta.fileName, frames, cam.setup.detailSize, cam.setup.wideSize)
                store.saveDescription(
                    r.name,
                    scanJson(
                        r.name, "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}", BuildConfig.VERSION_NAME,
                        cam.setup, knowsSize(cam.setup), r.lock, all,
                    ),
                )
            } catch (e: Exception) {
                val text = e.message ?: e.javaClass.simpleName
                main.post { message = "Saving failed: $text" }
            } finally {
                saving.decrementAndGet()
                cam.recycle(frames)
            }
        }
        main.post { onTaken?.invoke() }
    }

    override fun onCameraError(message: String) {
        main.post {
            this.message = message
            finish()
        }
    }

    // ---- Saved scans

    fun openScan(s: SavedScan) {
        current = s
        model = null
        message = null
        page = Page.SCAN
        loadModel(s.name)
    }

    private fun loadModel(name: String) = worker.execute {
        val m = runCatching { store.model(name) }.getOrNull()
        main.post { if (current?.name == name) model = m }
    }

    // ---- Making a model on the phone

    fun makeModel(s: SavedScan) {
        if (making != null) return
        val memory = ActivityManager.MemoryInfo()
        getApplication<Application>().getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val m = ModelMaker(store.folder(s.name), Runtime.getRuntime().availableProcessors(), memory.availMem / 1_000_000, diagnostics.run)
        maker = m
        message = null
        making = Making(s.name, "Starting", 0f)
        thread(name = "object-scan-model") {
            val result = runCatching {
                diagnostics.run.start(s.name)
                val (stl, ply) = store.modelFiles(s.name)
                m.run(stl, ply) { label, part -> main.post { if (maker === m) making = Making(s.name, label, part) } }
                    .also { store.saveModel(s.name, it) }
            }
            runCatching {
                diagnostics.run.line(
                    RunLog.END + result.fold(
                        { " model finished" },
                        { if (it is ModelStopped) " stopped by hand" else if (it is ModelProblem) " ${it.message}" else " " + it.stackTraceToString().take(6_000) },
                    ),
                )
            }
            val info = store.info(s.name)
            main.post {
                maker = null
                making = null
                if (current?.name == s.name) current = info
                result.onSuccess { loadModel(s.name) }.onFailure {
                    if (it !is ModelStopped) message = if (it is ModelProblem) it.message else "No model: ${it.message ?: it.javaClass.simpleName}"
                }
            }
        }
    }

    fun stopModel() {
        maker?.cancel()
    }

    /** [extension] is stl for printing or ply for colours. */
    fun shareModel(s: SavedScan, extension: String, share: (Uri) -> Unit) = worker.execute {
        val result = runCatching { store.exportModel(s.name, extension) }
        main.post { result.onSuccess(share).onFailure { message = "Export failed: ${it.message ?: it.javaClass.simpleName}" } }
    }

    fun home() {
        page = Page.HOME
        refresh()
    }

    fun delete(s: SavedScan) {
        worker.execute {
            store.delete(s.name)
            main.post { home() }
        }
    }

    fun export(s: SavedScan, share: (Uri) -> Unit) {
        if (exporting != null) return
        exporting = 0f
        worker.execute {
            val result = runCatching { store.export(s.name) { p -> main.post { if (exporting != null) exporting = p } } }
            main.post {
                exporting = null
                result.onSuccess(share).onFailure { message = "Export failed: ${it.message ?: it.javaClass.simpleName}" }
            }
        }
    }

    override fun onCleared() {
        maker?.cancel()
        camera?.close()
        orientation.stop()
        worker.shutdown()
    }
}
