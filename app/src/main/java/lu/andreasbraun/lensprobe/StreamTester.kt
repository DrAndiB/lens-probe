package lu.andreasbraun.lensprobe

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class StreamRequest(val lens: Lens, val route: Route, val size: Px, val raw: Boolean = false)

/**
 * Opens lenses for real and counts the pictures that arrive. All functions block and must be
 * called from a worker thread, one at a time.
 */
class StreamTester(private val manager: CameraManager) : Closeable {

    private val thread = HandlerThread("lens-probe-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    @Volatile
    var cancelled = false

    /** The last picture of each lens, from single-lens tests. */
    var onThumb: ((lensKey: String, thumb: Thumb) -> Unit)? = null

    override fun close() {
        cancelled = true
        thread.quitSafely()
    }

    private class Failure(message: String) : Exception(message)

    private inner class Stream(val req: StreamRequest, wantThumb: Boolean) {
        val times: MutableList<Long> = ArrayList()

        @Volatile var result: CaptureResult? = null

        val reader: ImageReader = ImageReader.newInstance(
            req.size.w, req.size.h, if (req.raw) ImageFormat.RAW_SENSOR else ImageFormat.YUV_420_888, 3,
        )

        init {
            reader.setOnImageAvailableListener({ r ->
                // The reader may be closed while a frame is still on its way.
                try {
                    r.acquireNextImage()?.use { img ->
                        val n = synchronized(times) { times.add(img.timestamp); times.size }
                        if (wantThumb && n == THUMB_FRAME) {
                            val y = img.planes[0]
                            val thumb = makeThumb(y.buffer, y.rowStride, y.pixelStride, req.size, req.lens.info.sensorOrientation)
                            onThumb?.invoke(req.lens.key, thumb)
                        }
                    }
                } catch (_: IllegalStateException) {
                }
            }, handler)
        }

        fun count() = synchronized(times) { times.size }
        fun snapshot() = synchronized(times) { times.toList() }
        fun restart() = synchronized(times) { times.clear() }
    }

    private inner class OpenCamera(val id: String) {
        private val opened = CountDownLatch(1)
        private val closed = CountDownLatch(1)

        @Volatile private var abandoned = false
        private var requested = false
        @Volatile private var device: CameraDevice? = null
        @Volatile var error: String? = null

        @SuppressLint("MissingPermission") // the screen only offers the test after the permission is granted
        fun open(): CameraDevice {
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    if (abandoned) camera.close()
                    opened.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    error = "camera $id was taken away"
                    camera.close()
                    opened.countDown()
                }

                override fun onError(camera: CameraDevice, code: Int) {
                    error = "camera $id: ${deviceError(code)}"
                    camera.close()
                    opened.countDown()
                }

                override fun onClosed(camera: CameraDevice) = closed.countDown()
            })
            requested = true
            if (!await(opened, OPEN_TIMEOUT_MS)) throw Failure("camera $id did not open in time")
            error?.let { throw Failure(it) }
            return device ?: throw Failure("camera $id did not open")
        }

        /** Waits until the lens is really free, otherwise the next test could fail for no good reason. */
        fun close() {
            abandoned = true
            // Stopped while the camera was still opening: wait for it, or it would stay open.
            if (requested && device == null && error == null) opened.await(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            device?.let {
                it.close()
                closed.await(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    /** Waits in small steps so that Stop takes effect at once. */
    private fun await(latch: CountDownLatch, timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (cancelled) throw Failure("stopped")
            if (latch.await(50, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    fun run(requests: List<StreamRequest>): StreamOutcome {
        if (cancelled) return StreamOutcome(false, error = "stopped")
        val streams = ArrayList<Stream>()
        val cameras = ArrayList<OpenCamera>()
        var declared: Boolean? = null
        var error: String? = null
        try {
            requests.forEach { streams += Stream(it, wantThumb = requests.size == 1 && !it.raw) }
            for ((id, group) in streams.groupBy { it.req.route.deviceId }) {
                val camera = OpenCamera(id).also { cameras += it }
                val device = camera.open()
                val supported = startSession(device, group)
                if (supported != null) declared = (declared ?: true) && supported
            }
            // Count only from here on: starting the second camera can silently freeze the first one.
            if (cameras.size > 1) streams.forEach { it.restart() }
            val wanted = if (requests.any { it.raw }) RAW_FRAMES else YUV_FRAMES
            val end = SystemClock.elapsedRealtime() + STREAM_TIMEOUT_MS
            while (SystemClock.elapsedRealtime() < end && streams.any { it.count() < wanted }) {
                if (cancelled) throw Failure("stopped")
                cameras.firstNotNullOfOrNull { it.error }?.let { throw Failure(it) }
                Thread.sleep(30)
            }
        } catch (e: Failure) {
            error = e.message
        } catch (e: CameraAccessException) {
            error = accessError(e)
        } catch (e: Exception) {
            // Camera drivers throw all kinds of things for combinations that they don't support.
            error = "${e.javaClass.simpleName}: ${e.message?.lineSequence()?.first()?.take(120)}"
        } finally {
            cameras.asReversed().forEach { runCatching { it.close() } }
            streams.forEach { runCatching { it.reader.close() } }
        }

        val stats = streams.map { s ->
            val t = s.snapshot()
            StreamStat(
                lensKey = s.req.lens.key, route = s.req.route, size = s.req.size, raw = s.req.raw,
                frames = t.size, fps = fps(t),
                focalMm = s.result?.get(CaptureResult.LENS_FOCAL_LENGTH),
                focusDiopters = s.result?.get(CaptureResult.LENS_FOCUS_DISTANCE),
                rollingShutterMs = s.result?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let { it / 1e6 },
            )
        }
        if (error == null) error = judge(requests, stats)
        val offset = if (error == null && streams.size == 2) {
            medianOffsetMs(streams[0].snapshot(), streams[1].snapshot())
        } else null
        return StreamOutcome(error == null, stats, offset, declared, error)
    }

    /** Null if every lens delivered, otherwise what went wrong. */
    private fun judge(requests: List<StreamRequest>, stats: List<StreamStat>): String? {
        for ((req, st) in requests.zip(stats)) {
            val need = if (req.raw) 2 else 5
            if (st.frames < need) return "${req.lens.name} sent ${st.frames} pictures"
            val want = req.lens.info.focalMm
            val got = st.focalMm
            if (want != null && got != null && abs(got - want) > want * 0.03f) {
                return "pictures for ${req.lens.name} came from another lens (${got.fmt(2)} mm)"
            }
        }
        return null
    }

    /** Starts the pictures and returns what the phone said beforehand about this combination. */
    private fun startSession(device: CameraDevice, streams: List<Stream>): Boolean? {
        val outputs = streams.map { s ->
            OutputConfiguration(s.reader.surface).apply { s.req.route.physicalId?.let { setPhysicalCameraId(it) } }
        }
        val ready = CountDownLatch(1)
        var session: CameraCaptureSession? = null
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    ready.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = ready.countDown()
            },
        )
        val declared = runCatching { device.isSessionConfigurationSupported(config) }.getOrNull()
        device.createCaptureSession(config)
        if (!await(ready, CONFIG_TIMEOUT_MS)) throw Failure("the phone did not answer")
        val s = session ?: throw Failure("the phone refused this combination")

        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            streams.forEach { addTarget(it.reader.surface) }
        }.build()
        s.setSingleRepeatingRequest(request, executor, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val perLens = result.physicalCameraTotalResults
                for (st in streams) {
                    val id = st.req.route.physicalId
                    // Without a result of its own, a lens inside a logical camera stays unverified.
                    st.result = if (id == null) result else perLens[id] ?: st.result
                }
            }
        })
        return declared
    }

    private fun deviceError(code: Int) = when (code) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "in use by another app"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open at once"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "blocked by the system"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "device error"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "camera service error"
        else -> "error $code"
    }

    private fun accessError(e: CameraAccessException) = when (e.reason) {
        CameraAccessException.CAMERA_IN_USE -> "in use by another app"
        CameraAccessException.MAX_CAMERAS_IN_USE -> "too many cameras open at once"
        CameraAccessException.CAMERA_DISABLED -> "blocked by the system"
        CameraAccessException.CAMERA_DISCONNECTED -> "disconnected"
        else -> "camera error"
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 4_000L
        const val CONFIG_TIMEOUT_MS = 4_000L
        const val CLOSE_TIMEOUT_MS = 2_000L
        const val STREAM_TIMEOUT_MS = 4_000L
        const val YUV_FRAMES = 30
        const val RAW_FRAMES = 6
        const val THUMB_FRAME = 25
    }
}
