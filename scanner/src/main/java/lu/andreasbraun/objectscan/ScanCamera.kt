package lu.andreasbraun.objectscan

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.Closeable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import kotlin.math.abs

/** Two full frames taken at the same moment. Must be given back with [ScanCamera.recycle]. */
class FramePair(detailBytes: Int, wideBytes: Int) {
    val detail = ByteArray(detailBytes)
    val wide = ByteArray(wideBytes)
}

/**
 * Runs the detail lens and the ultrawide together at full size, exactly the combination that Lens
 * Probe found to work. The screen picture is made from the same frames, so no third stream is
 * needed. Everything except the constructor, [recycle] and [close] happens on the camera thread,
 * and so do all calls to the listener.
 */
class ScanCamera(
    private val manager: CameraManager,
    val setup: LensSetup,
    private val listener: Listener,
) : Closeable {

    interface Listener {
        fun onPreview(bitmap: Bitmap, focus: Focus, exposureNs: Long)
        fun onLocked(info: LockInfo)
        fun onShot(frames: FramePair, detail: LensState, wide: LensState)
        fun onCameraError(message: String)
    }

    private enum class Phase { AIMING, FOCUSING, SETTLING, LOCKED }

    private val thread = HandlerThread("object-scan-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val chars = manager.getCameraCharacteristics(setup.cameraId)
    private val detailChars = manager.getCameraCharacteristics(setup.detailId)
    private val wideChars = manager.getCameraCharacteristics(setup.wideId)

    /** Settings that this phone accepts for each lens separately. */
    private val perLensKeys = chars.availablePhysicalCameraRequestKeys.orEmpty().map { it.name }.toSet()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var closed = false

    private val detailReader = reader(setup.detailSize.w, setup.detailSize.h)
    private val wideReader = reader(setup.wideSize.w, setup.wideSize.h)
    private var detailImage: Image? = null
    /** The last few, because the two lenses rarely hand over their frames in the same instant. */
    private val wideImages = ArrayDeque<Image>()
    private val results = ArrayDeque<TotalCaptureResult>()

    private val previewMaker = PreviewMaker(setup.detailSize, maxOf(1, setup.detailSize.w / 800))
    private val bitmaps = List(3) { Bitmap.createBitmap(previewMaker.w, previewMaker.h, Bitmap.Config.ARGB_8888) }
    private var bitmapIndex = 0
    private var lastFocus = Focus(0.0, 0.0)

    private var phase = Phase.AIMING
    private var phaseStart = 0L
    private var settleFrames = 0
    private var manualExposure = true
    private var manualFocus = true
    private var plan: ExposurePlan? = null
    private var focusTarget: Float? = null
    private var brightnessBefore = 0.0
    private var light = Light.GOOD
    private var correction = "unknown"

    private var shotWanted = false
    private val pool = ConcurrentLinkedQueue<FramePair>()
    private var made = 0

    private fun reader(w: Int, h: Int) = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 5)

    // ---- Opening and closing

    @SuppressLint("MissingPermission") // the screen only starts the camera after the permission is granted
    fun open() = onThread {
        manager.openCamera(setup.cameraId, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) return camera.close()
                device = camera
                onThread { startSession(camera) }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                fail("Another app took the camera.")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                fail("The camera stopped with error $error.")
            }
        })
    }

    override fun close() {
        handler.post {
            closed = true
            // Closing the device also ends the session. The readers go last, after the last frame.
            runCatching { device?.close() }
            detailImage?.close()
            wideImages.forEach { it.close() }
            detailImage = null
            wideImages.clear()
            runCatching { detailReader.close() }
            runCatching { wideReader.close() }
            thread.quitSafely()
        }
    }

    private fun fail(message: String) {
        if (!closed) listener.onCameraError(message)
    }

    private fun onThread(block: () -> Unit) {
        handler.post {
            if (closed) return@post
            try {
                block()
            } catch (e: CameraAccessException) {
                fail("The camera is not available (${e.reason}).")
            } catch (e: Exception) {
                fail("${e.javaClass.simpleName}: ${e.message?.take(160)}")
            }
        }
    }

    private fun startSession(camera: CameraDevice) {
        detailReader.setOnImageAvailableListener({ r -> take(r.latest()) { onDetail(it) } }, handler)
        wideReader.setOnImageAvailableListener({ r -> take(r.next()) { onWide(it) } }, handler)
        val outputs = listOf(detailReader to setup.detailId, wideReader to setup.wideId).map { (r, id) ->
            OutputConfiguration(r.surface).apply { setPhysicalCameraId(id) }
        }
        camera.createCaptureSession(
            SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    onThread { startAiming(camera) }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = fail("This phone refused to run the two lenses together.")
            }),
        )
    }

    // A reader can be empty or already closed when its message arrives.
    private fun ImageReader.latest(): Image? = runCatching { acquireLatestImage() }.getOrNull()
    private fun ImageReader.next(): Image? = runCatching { acquireNextImage() }.getOrNull()

    private fun take(image: Image?, use: (Image) -> Unit) {
        if (image == null) return
        if (closed) image.close() else use(image)
    }

    // ---- Settings

    private fun startAiming(camera: CameraDevice) {
        val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW, setOf(setup.detailId, setup.wideId))
        b.addTarget(detailReader.surface)
        b.addTarget(wideReader.surface)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        // The calibration describes the uncorrected picture.
        val modes = chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
        if (CameraMetadata.DISTORTION_CORRECTION_MODE_OFF in modes) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_OFF)
        }
        stabiliserOff(b)
        middle()?.let { area ->
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, area)
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, area)
        }
        builder = b
        repeat()
    }

    private fun middle(): Array<MeteringRectangle>? {
        val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val side = minOf(a.width(), a.height()) / 5
        return arrayOf(MeteringRectangle(a.centerX() - side / 2, a.centerY() - side / 2, side, side, MeteringRectangle.METERING_WEIGHT_MAX - 1))
    }

    /** A stabiliser moves the lens and with it the optical centre that the calibration relies on. */
    private fun stabiliserOff(b: CaptureRequest.Builder) {
        val key = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE
        val off = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        runCatching { b.set(key, off) }
        setFor(b, setup.detailId, key, off)
    }

    private fun <T> setFor(b: CaptureRequest.Builder, lensId: String, key: CaptureRequest.Key<T>, value: T): Boolean {
        if (key.name !in perLensKeys) return false
        return runCatching { b.setPhysicalCameraKey(key, value, lensId) }.isSuccess
    }

    private fun repeat() {
        val s = session ?: return
        val b = builder ?: return
        s.setSingleRepeatingRequest(b.build(), executor, onResult)
    }

    private val onResult = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (closed) return
            results.addLast(result)
            while (results.size > 20) results.removeFirst()
            onThread { advance(result) }
        }
    }

    private fun of(result: TotalCaptureResult, lensId: String): CaptureResult = result.physicalCameraTotalResults[lensId] ?: result

    // ---- Locking focus and exposure

    /** Focuses once on the middle and freezes everything. Answers with [Listener.onLocked]. */
    fun lock() = onThread {
        if (phase != Phase.AIMING) return@onThread
        brightnessBefore = lastFocus.brightness
        startFocus()
    }

    private fun startFocus() {
        val s = session ?: return
        val b = builder ?: return
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        s.captureSingleRequest(b.build(), executor, onResult)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        repeat()
        enter(Phase.FOCUSING)
    }

    private fun enter(p: Phase) {
        phase = p
        phaseStart = SystemClock.elapsedRealtime()
        settleFrames = 0
    }

    private fun advance(result: TotalCaptureResult) {
        val waited = SystemClock.elapsedRealtime() - phaseStart
        when (phase) {
            Phase.FOCUSING -> {
                val af = of(result, setup.detailId).get(CaptureResult.CONTROL_AF_STATE) ?: result.get(CaptureResult.CONTROL_AF_STATE)
                val settled = af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                if (waited > 3_000 || (waited > 400 && settled)) freeze(result)
            }
            Phase.SETTLING -> if (++settleFrames >= SETTLE_FRAMES) verify(result)
            else -> Unit
        }
    }

    private fun freeze(result: TotalCaptureResult) {
        val b = builder ?: return
        val now = of(result, setup.detailId)
        val wideNow = of(result, setup.wideId)
        val time = now.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = now.get(CaptureResult.SENSOR_SENSITIVITY)
        val times = detailChars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isos = detailChars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)

        if (plan == null && time != null && iso != null && times != null && isos != null) {
            val flicker = when (result.get(CaptureResult.STATISTICS_SCENE_FLICKER)) {
                CameraMetadata.STATISTICS_SCENE_FLICKER_50HZ -> 50
                CameraMetadata.STATISTICS_SCENE_FLICKER_60HZ -> 60
                else -> null
            }
            plan = planExposure(time, iso, times.lower..times.upper, isos.lower..isos.upper, flicker).also { light = it.light }
        }
        val p = plan
        if (p == null) manualExposure = false
        if (manualExposure && p != null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.timeNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, p.iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
            // The ultrawide gathers less light, so it gets its own ISO where the phone allows that.
            val wt = wideNow.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val wi = wideNow.get(CaptureResult.SENSOR_SENSITIVITY)
            val wr = wideChars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            if (wt != null && wi != null && wr != null) {
                setFor(b, setup.wideId, CaptureRequest.SENSOR_EXPOSURE_TIME, p.timeNs)
                setFor(b, setup.wideId, CaptureRequest.SENSOR_SENSITIVITY, matchIso(wt, wi, p.timeNs, wr.lower..wr.upper))
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }

        val focus = now.get(CaptureResult.LENS_FOCUS_DISTANCE)
        if (manualFocus && focus != null && focus > 0f) {
            focusTarget = focus
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
            wideNow.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { it > 0f }?.let {
                setFor(b, setup.wideId, CaptureRequest.LENS_FOCUS_DISTANCE, it)
            }
        } else {
            // Without a new trigger, this mode keeps the lens where the last search left it.
            manualFocus = false
        }
        b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        repeat()
        enter(Phase.SETTLING)
    }

    /** Believes the phone's own report, not the request. Falls back to its automatic locks if needed. */
    private fun verify(result: TotalCaptureResult) {
        val now = of(result, setup.detailId)
        val time = now.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = now.get(CaptureResult.SENSOR_SENSITIVITY)
        val focus = now.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val p = plan
        if (manualExposure && p != null) {
            val obeyed = time != null && iso != null && abs(time - p.timeNs) < p.timeNs * 0.15 && abs(iso - p.iso) < maxOf(3.0, p.iso * 0.15)
            val dark = p.light != Light.TOO_DARK && lastFocus.brightness < brightnessBefore * 0.4
            if (!obeyed || dark) {
                manualExposure = false
                return startFocusAgain()
            }
        }
        val target = focusTarget
        if (manualFocus && target != null && (focus == null || abs(focus - target) > maxOf(0.15f, target * 0.06f))) {
            manualFocus = false
            return startFocusAgain()
        }
        correction = when (now.get(CaptureResult.DISTORTION_CORRECTION_MODE) ?: result.get(CaptureResult.DISTORTION_CORRECTION_MODE)) {
            null -> "unknown"
            CameraMetadata.DISTORTION_CORRECTION_MODE_OFF -> "off"
            else -> "on"
        }
        enter(Phase.LOCKED)
        listener.onLocked(
            LockInfo(
                focusFixed = manualFocus, exposureFixed = manualExposure,
                perLens = CaptureRequest.LENS_FOCUS_DISTANCE.name in perLensKeys,
                stabiliserOff = now.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)?.let { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF },
                focusDiopters = focus, exposureNs = time, iso = iso, light = light,
                sharpness = lastFocus.sharpness, distortionCorrection = correction,
            ),
        )
    }

    private fun startFocusAgain() {
        val b = builder ?: return
        if (!manualExposure) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_LOCK, false)
        }
        startFocus()
    }

    // ---- Frames

    private fun plane(p: Image.Plane) = PlaneData(p.buffer, p.rowStride, p.pixelStride)

    private fun onDetail(image: Image) {
        detailImage?.close()
        detailImage = image
        val (y, u, v) = image.planes.map(::plane)
        previewMaker.make(y, u, v)
        lastFocus = measureFocus(setup.detailSize, y, RING_FRACTION * 0.8)
        val bmp = bitmaps[bitmapIndex]
        bitmapIndex = (bitmapIndex + 1) % bitmaps.size
        bmp.setPixels(previewMaker.pixels, 0, previewMaker.w, 0, 0, previewMaker.w, previewMaker.h)
        val exposure = results.lastOrNull()?.let { of(it, setup.detailId).get(CaptureResult.SENSOR_EXPOSURE_TIME) } ?: 10_000_000L
        listener.onPreview(bmp, lastFocus, exposure)
        matchFrames()
    }

    private fun onWide(image: Image) {
        wideImages.addLast(image)
        while (wideImages.size > 2) wideImages.removeFirst().close()
        matchFrames()
    }

    /** Asks for the next pair of frames that belong together. */
    fun shoot() = onThread { if (phase == Phase.LOCKED) shotWanted = true }

    private fun matchFrames() {
        if (!shotWanted) return
        val d = detailImage ?: return
        val w = wideImages.minByOrNull { abs(it.timestamp - d.timestamp) } ?: return
        if (abs(d.timestamp - w.timestamp) > MAX_OFFSET_NS) return
        val frames = pool.poll() ?: if (made < POOL_SIZE) {
            made++
            FramePair(setup.detailSize.area.toInt() * 3 / 2, setup.wideSize.area.toInt() * 3 / 2)
        } else return // Still saving the last ones: the next frames will do as well.
        shotWanted = false
        val dp = d.planes.map(::plane)
        val wp = w.planes.map(::plane)
        toNv21(setup.detailSize, dp[0], dp[1], dp[2], frames.detail)
        toNv21(setup.wideSize, wp[0], wp[1], wp[2], frames.wide)
        val dt = d.timestamp
        val wt = w.timestamp
        // The description of a frame can arrive a little later than the frame itself.
        handler.postDelayed({
            if (!closed) listener.onShot(frames, state(setup.detailId, dt), state(setup.wideId, wt))
        }, 150)
    }

    fun recycle(frames: FramePair) {
        pool.add(frames)
    }

    private fun state(lensId: String, timestamp: Long): LensState {
        val r = results.map { of(it, lensId) }.minByOrNull { abs((it.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) - timestamp) }
            ?.takeIf { abs((it.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) - timestamp) < MAX_OFFSET_NS }
            ?: return LensState(timestamp)
        return LensState(
            timestampNs = timestamp,
            focusDiopters = r.get(CaptureResult.LENS_FOCUS_DISTANCE),
            focusMoving = r.get(CaptureResult.LENS_STATE)?.let { it == CameraMetadata.LENS_STATE_MOVING },
            exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = r.get(CaptureResult.SENSOR_SENSITIVITY),
            oisOn = r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)?.let { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON },
            crop = r.get(CaptureResult.SCALER_CROP_REGION)?.let { listOf(it.left, it.top, it.right, it.bottom) },
            intrinsics = r.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)?.toList(),
        )
    }

    private companion object {
        const val SETTLE_FRAMES = 15
        const val MAX_OFFSET_NS = 15_000_000L
        const val POOL_SIZE = 2
    }
}
