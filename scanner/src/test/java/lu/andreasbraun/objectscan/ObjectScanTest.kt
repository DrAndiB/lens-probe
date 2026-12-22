package lu.andreasbraun.objectscan

import lu.andreasbraun.lensprobe.CameraInfo
import lu.andreasbraun.lensprobe.Px
import lu.andreasbraun.lensprobe.groupLenses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ObjectScanTest {

    @Test fun `reads the view from the phone's orientation`() {
        // Flat on a table, screen up: the camera looks straight down, so it stands above the object.
        assertEquals(90.0, viewDir(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)).elevation, 0.01)
        // Upright, screen facing the world's -y (south): columns are the device axes in the world.
        val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        val v = viewDir(upright)
        assertEquals(0.0, v.elevation, 0.01)
        assertEquals(270.0, v.azimuth, 0.01)
    }

    @Test fun `azimuth grows when walking to the right`() {
        // Standing south of the object and looking north, right is east. East of south is a larger azimuth.
        val south = ViewDir(270.0, 0.0)
        val southEast = ViewDir(norm360(Math.toDegrees(kotlin.math.atan2(-1.0, 1.0))), 0.0)
        assertTrue(turn(south.azimuth, southEast.azimuth) > 0)
    }

    @Test fun `turns the short way`() {
        assertEquals(20.0, turn(350.0, 10.0), 1e-9)
        assertEquals(-20.0, turn(10.0, 350.0), 1e-9)
    }

    @Test fun `fills the whole dome when walking around`() {
        val c = Coverage()
        var el = -4.0
        while (el < 90) {
            var az = 0.0
            while (az < 360) {
                val d = ViewDir(az, el)
                if (c.wants(d)) c.add(d)
                az += 1.0
            }
            el += 2.0
        }
        assertEquals(c.total, c.done)
        assertEquals(56, c.total)
        assertNull(c.next(ViewDir(0.0, 10.0)))
    }

    @Test fun `does not take the same view twice, even across a border`() {
        val c = Coverage()
        c.add(ViewDir(14.9, 11.0))
        assertFalse(c.wants(ViewDir(15.1, 11.0)))
        assertTrue(c.wants(ViewDir(23.5, 11.0)))
        assertFalse("below the table", c.wants(ViewDir(100.0, -20.0)))
    }

    @Test fun `points to the closest missing view`() {
        val c = Coverage()
        for (s in 0 until 24) if (s != 3) c.add(ViewDir((s + 0.5) * 15, 11.0))
        assertEquals(Move.RIGHT, c.next(ViewDir(35.0, 11.0)))
        assertEquals(Move.LEFT, c.next(ViewDir(70.0, 11.0)))
        c.add(ViewDir(52.5, 11.0))
        assertEquals(Move.UP, c.next(ViewDir(52.0, 11.0)))
    }

    private val times = 43_000L..255_000_000L
    private val isos = 9..3200

    @Test fun `plans the exposure`() {
        // Living room: 1/15 s at ISO 400 becomes one lamp flicker with more gain.
        val dim = planExposure(66_000_000, 400, times, isos, 50)
        assertEquals(10_000_000L, dim.timeNs)
        assertEquals(2640, dim.iso)
        assertEquals(Light.LOW, dim.light)
        assertEquals(Light.TOO_DARK, planExposure(66_000_000, 800, times, isos, null).light)
        // Daylight without lamps gets a short exposure.
        val day = planExposure(2_000_000, 50, times, isos, null)
        assertEquals(4_000_000L, day.timeNs)
        assertEquals(25, day.iso)
        // Bright sun: even the lowest ISO needs less time.
        val sun = planExposure(100_000, 10, times, isos, null)
        assertEquals(9, sun.iso)
        assertTrue(sun.timeNs < 4_000_000L)
        assertEquals(8_333_333L, planExposure(20_000_000, 200, times, isos, 60).timeNs)
        assertEquals(200, matchIso(10_000_000, 100, 5_000_000, isos))
    }

    @Test fun `takes a picture only when it is new, still and sharp`() {
        val c = Coverage()
        val g = ShotGate(c, 0.4, 2823.0)
        val here = ViewDir(5.0, 15.0)
        assertEquals(Hint.HOLD_STILL, g.check(here, 0.3, 10_000_000, 0.4).hint)
        assertEquals(Hint.TOO_SOFT, g.check(here, 0.03, 10_000_000, 0.1).hint)
        assertTrue(g.check(here, 0.03, 10_000_000, 0.38).take)
        c.add(here)
        assertEquals(Hint.MOVE_ON, g.check(here, 0.03, 10_000_000, 0.38).hint)
        assertEquals(Hint.OUT_OF_DOME, g.check(ViewDir(5.0, -30.0), 0.03, 10_000_000, 0.38).hint)
    }

    /** A frame as Samsung delivers it: padded rows, V and U interleaved in one block. */
    private fun frame(size: Px, pad: Int, y: (Int, Int) -> Int, u: (Int, Int) -> Int, v: (Int, Int) -> Int): Triple<PlaneData, PlaneData, PlaneData> {
        val stride = size.w + pad
        val yb = ByteBuffer.allocateDirect(stride * (size.h - 1) + size.w)
        for (r in 0 until size.h) for (c in 0 until size.w) yb.put(r * stride + c, y(c, r).toByte())
        val vu = ByteBuffer.allocateDirect(stride * (size.h / 2 - 1) + size.w)
        for (r in 0 until size.h / 2) for (c in 0 until size.w / 2) {
            vu.put(r * stride + 2 * c, v(c, r).toByte())
            vu.put(r * stride + 2 * c + 1, u(c, r).toByte())
        }
        val vb = vu.duplicate().also { it.limit(it.capacity() - 1) }.slice()
        val ub = vu.duplicate().also { it.position(1) }.slice()
        return Triple(PlaneData(yb, stride, 1), PlaneData(ub, stride, 2), PlaneData(vb, stride, 2))
    }

    @Test fun `copies a padded frame for the JPEG encoder`() {
        val size = Px(8, 4)
        val (y, u, v) = frame(size, 5, { c, r -> r * 10 + c }, { c, r -> 100 + r * 10 + c }, { c, r -> 200 + r * 10 + c })
        val out = ByteArray(8 * 4 * 3 / 2)
        toNv21(size, y, u, v, out)
        val i = out.map { it.toInt() and 0xFF }
        assertEquals(listOf(30, 31, 32, 33, 34, 35, 36, 37), i.subList(24, 32))
        assertEquals(listOf(200, 100, 201, 101, 202, 102, 203, 103, 210, 110, 211, 111, 212, 112, 213, 113), i.subList(32, 48))
    }

    @Test fun `makes a colour preview`() {
        val size = Px(40, 20)
        // Pure red in full-range YUV
        val (y, u, v) = frame(size, 8, { _, _ -> 76 }, { _, _ -> 85 }, { _, _ -> 255 })
        val p = PreviewMaker(size, 5)
        p.make(y, u, v)
        assertEquals(8 * 4, p.pixels.size)
        val c = p.pixels.last()
        assertTrue((c shr 16 and 0xFF) > 245)
        assertTrue((c shr 8 and 0xFF) < 12)
        assertTrue((c and 0xFF) < 12)
    }

    @Test fun `sharpness falls with blur but not with contrast`() {
        val size = Px(400, 300)
        val rnd = java.util.Random(1)
        val noise = Array(300) { DoubleArray(400) { rnd.nextGaussian() } }
        fun view(sigma: Int, contrast: Double): Focus {
            val (y, _, _) = frame(size, 0, { c, r ->
                var s = 0.0
                var n = 0
                for (k in -sigma..sigma) if (c + k in 0..399) { s += noise[r][c + k]; n++ }
                (128 + contrast * s / n).toInt().coerceIn(0, 255)
            }, { _, _ -> 128 }, { _, _ -> 128 })
            return measureFocus(size, y, 0.7)
        }
        val sharp = view(1, 40.0)
        val soft = view(4, 40.0)
        val pale = view(1, 20.0)
        assertTrue("${soft.sharpness} vs ${sharp.sharpness}", soft.sharpness < sharp.sharpness * ShotGate.MIN_SHARPNESS)
        assertEquals(sharp.sharpness, pale.sharpness, sharp.sharpness * 0.1)
        assertEquals(128.0, sharp.brightness, 3.0)
    }

    /** The lenses of an S26 Ultra as it reports them. */
    private val phone = listOf(
        CameraInfo("0", physicalIds = listOf("2", "5", "6", "7"), focalLengths = listOf(6.5f), sensorWidthMm = 9.79f, sensorHeightMm = 7.34f, yuvSizes = listOf(Px(4080, 3060))),
        CameraInfo("2", focalLengths = listOf(2.2f), sensorWidthMm = 5.71f, sensorHeightMm = 4.28f, yuvSizes = listOf(Px(4080, 3060))),
        CameraInfo("5", listed = false, focalLengths = listOf(6.5f), sensorWidthMm = 9.79f, sensorHeightMm = 7.34f, yuvSizes = listOf(Px(4080, 3060)), intrinsics = listOf(2822.932f, 2826.521f, 2023.9f, 1543.3f, 0f)),
        CameraInfo("6", listed = false, focalLengths = listOf(7f), sensorWidthMm = 3.65f, sensorHeightMm = 2.74f, yuvSizes = listOf(Px(3648, 2736))),
        CameraInfo("7", listed = false, focalLengths = listOf(18.6f), sensorWidthMm = 5.71f, sensorHeightMm = 4.28f, yuvSizes = listOf(Px(4080, 3060))),
    )

    @Test fun `offers main and 3x together with the ultrawide`() {
        val s = findSetups(groupLenses(phone))
        assertEquals(listOf("5", "6"), s.map { it.detailId })
        assertTrue(s.all { it.wideId == "2" && it.cameraId == "0" })
        assertEquals(2822.9, s[0].focalPx, 0.1)
        assertTrue(findSetups(groupLenses(phone.drop(2))).isEmpty())
    }

    @Test fun `writes a description that a parser accepts`() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            assertEquals("""{"a\"b":[1,2.5,null,true,"x\\y\u000a"]}""", json(mapOf("a\"b" to listOf(1, 2.5, Double.NaN, true, "x\\y\n"))))
            val st = LensState(5L, 3.3f, false, 10_000_000L, 400, false, listOf(0, 0, 4080, 3060))
            val shot = ShotMeta(7, st, st, listOf(0f, 0f, 0f, 1f), ViewDir(12.5, 30.0), 0.02, 0.4, true)
            val lock = LockInfo(true, true, false, null, 3.3f, 10_000_000L, 400, Light.GOOD, 0.4, "off")
            val text = scanJson("scan", "S26", "1", findSetups(groupLenses(phone))[0], true, lock, listOf(shot))
            assertTrue(text.contains("\"file\":\"0007.jpg\""))
            assertTrue(text.contains("\"azimuth\":12.5"))
            assertNotNull(System.getProperty("scanJsonOut")?.let { java.io.File(it).writeText(text) } ?: Unit)
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test fun `the model maker reads back what the capture wrote`() {
        val lens = CameraInfo(
            "5", focalLengths = listOf(6.5f), sensorWidthMm = 9.79f, sensorHeightMm = 7.34f, yuvSizes = listOf(Px(4080, 3060)),
            intrinsics = listOf(2822.932f, 2826.521f, 2023.901f, 1543.313f, 0f), calibrationArray = Px(4080, 3060),
            distortion = listOf(0.122198f, -0.316282f, 0.239248f, 0.01f, 0.02f), poseTranslation = listOf(0f, 0.018f, 0f), poseRotation = listOf(0.7f, -0.7f, 0f, 0.1f),
        )
        val both = findSetups(groupLenses(listOf(phone[0], phone[1], lens.copy(listed = false))))[0]
        val st = LensState(5L)
        val shots = listOf(
            ShotMeta(1, st, st, listOf(0.1f, 0.2f, 0.3f, 0.9f), ViewDir(0.0, 0.0), 0.0, 0.4, true),
            ShotMeta(2, st, st, null, null, 0.0, 0.4, true),
        )
        val lock = LockInfo(true, true, false, null, 4f, 10_000_000L, 400, Light.GOOD, 0.4, "off")
        val scan = readScan(scanJson("scan", "S26", "1", both, true, lock, shots))
        assertEquals("pictures without motion data can't be used", listOf("0001.jpg"), scan.files)
        assertEquals(4, scan.rotations.size)
        assertEquals(0.9, scan.rotations[3], 1e-6)
        assertEquals(250.0, scan.distanceMm, 1e-6)
        assertTrue(scan.positionKnown)
        assertFalse(scan.straightened)
        assertEquals(4080, scan.pictureWidth)
        val want = listOf(4080.0, 3060.0, 2822.932, 2826.521, 2023.901, 1543.313, 0.122198, -0.316282, 0.239248, 0.01, 0.02, 0.0, 0.018, 0.0, 0.7, -0.7, 0.0, 0.1)
        assertEquals(36, scan.lens.size)
        want.forEachIndexed { i, v -> assertEquals("value $i", v, scan.lens[i], 1e-3) }
        // The ultrawide in this phone has no calibration: estimated from its focal length instead
        assertEquals(2.2 / 5.71 * 4080, scan.lens[18 + 2], 1e-2)
        assertEquals(0.7071, scan.lens[18 + 14], 1e-3)
    }

    @Test fun `keeps the facts about a model`() {
        val info = ModelInfo(97.5, 61.6, 69.9, true, 199000, 0.5, 55, 56, false, 84, listOf("One \"note\"", "Another"))
        assertEquals(info, ModelInfo.fromJson(info.toJson()))
    }

    @Test fun `reads a coloured model`() {
        val head = "ply\nformat binary_little_endian 1.0\nelement vertex 3\nproperty float x\nelement face 1\nend_header\n".toByteArray()
        val body = ByteBuffer.allocate(3 * 27 + 13).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0..2) {
            body.putFloat(i * 2f).putFloat(0f).putFloat(5f).putFloat(0f).putFloat(0f).putFloat(1f)
            body.put(10).put(20).put((200 + i).toByte())
        }
        body.put(3).putInt(0).putInt(1).putInt(2)
        val m = readPly((head + body.array()).inputStream())
        assertEquals(3, m.cornerCount)
        assertEquals(2f, m.vertices.getFloat(ModelMesh.STRIDE), 0f)
        assertEquals(202.toByte(), m.vertices.get(2 * ModelMesh.STRIDE + 26))
        assertEquals((-1).toByte(), m.vertices.get(2 * ModelMesh.STRIDE + 27))
        assertEquals(2, m.corners.getInt(8))
        assertEquals(listOf(2f, 0f, 5f), m.centre.toList())
        assertEquals(2f, m.radius, 1e-6f)
    }

    @Test fun `reads Android's record of a crash`() {
        fun varint(v: Long): ByteArray { var x = v; val o = java.io.ByteArrayOutputStream(); while (x and 0x7FL.inv() != 0L) { o.write((x and 0x7F or 0x80).toInt()); x = x ushr 7 }; o.write(x.toInt()); return o.toByteArray() }
        fun num(f: Int, v: Long) = varint(f * 8L) + varint(v)
        fun block(f: Int, b: ByteArray) = varint(f * 8L + 2) + varint(b.size.toLong()) + b
        fun text(f: Int, s: String) = block(f, s.toByteArray())
        val frame = num(1, 0x1a2b) + num(2, 0x7000001a2bL) + text(4, "s3d::match(int)") + num(5, 44) + text(6, "/data/app/x/lib/arm64/libobjectscan.so")
        val wrong = num(1, 7) + block(2, num(1, 7) + text(2, "main"))
        val right = num(1, 4242) + block(2, num(1, 4242) + text(2, "object-scan-mod") + block(4, frame))
        val all = num(5, 4200) + num(6, 4242) + block(10, num(1, 11) + text(2, "SIGSEGV") + text(4, "SEGV_MAPERR") + num(8, 1) + num(9, 0x10)) +
            text(14, "it broke") + block(16, wrong) + block(16, right)
        val got = readTombstone(all)
        assertTrue(got, got.contains("signal 11 SIGSEGV, SEGV_MAPERR, address 0x10"))
        assertTrue(got, got.contains("message: it broke"))
        assertTrue(got, got.contains("thread object-scan-mod"))
        assertTrue(got, got.contains("#0 0x1a2b libobjectscan.so s3d::match(int)+44"))
        // Damaged records must not cause a second crash
        for (cut in all.indices) readTombstone(all.copyOf(cut))
    }

    @Test fun `measures angles between views`() {
        assertEquals(90.0, ViewDir(0.0, 0.0).angleTo(ViewDir(90.0, 0.0)), 1e-6)
        assertEquals(10.0, ViewDir(0.0, 80.0).angleTo(ViewDir(180.0, 90.0)), 1e-6)
        assertEquals(cos(60 * PI / 180) * sin(PI / 2), cos(Math.toRadians(ViewDir(0.0, 0.0).angleTo(ViewDir(60.0, 0.0)))), 1e-9)
    }
}
