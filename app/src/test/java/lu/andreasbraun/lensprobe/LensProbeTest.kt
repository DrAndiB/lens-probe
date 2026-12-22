package lu.andreasbraun.lensprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Locale

class LensProbeTest {

    private fun cam(
        id: String, focal: Float, w: Float, h: Float, listed: Boolean = true,
        physical: List<String> = emptyList(), facing: Facing = Facing.BACK,
    ) = CameraInfo(
        id = id, facing = facing, listed = listed, physicalIds = physical, focalLengths = listOf(focal),
        sensorWidthMm = w, sensorHeightMm = h, yuvSizes = listOf(Px(4000, 3000), Px(1440, 1080), Px(1920, 1080)),
    )

    /** Shaped like a phone with four rear lenses, of which one is only reachable inside camera 0. */
    private val cameras = listOf(
        cam("0", 6.3f, 9.6f, 7.2f, physical = listOf("2", "5", "6")),
        cam("1", 3.3f, 4.5f, 3.4f, facing = Facing.FRONT),
        cam("2", 2.2f, 5.76f, 4.32f),
        cam("5", 6.3f, 9.6f, 7.2f, listed = false),
        cam("6", 7.0f, 3.65f, 2.74f, listed = false),
        cam("52", 18.6f, 5.73f, 4.3f, listed = false),
    )

    private val lenses = groupLenses(cameras)
    private val rear = lenses.filter { it.info.facing == Facing.BACK }

    @Test fun `names lenses by their 35 mm equivalent`() {
        assertEquals(listOf("Ultrawide 13 mm", "Main 23 mm", "Tele 66 mm", "Tele 112 mm"), rear.map { it.name })
        assertEquals("Front 25 mm", lenses.last().name)
    }

    @Test fun `merges IDs of the same lens and keeps every way to it`() {
        val main = rear[1]
        assertEquals("5", main.info.id)
        assertEquals(listOf(Route("0", "5"), Route("0")), main.routes)
        assertEquals(listOf(Route("2"), Route("0", "2")), rear[0].routes)
        // Hidden inside camera 0: never offered as a camera of its own.
        assertEquals(listOf(Route("0", "6")), rear[2].routes)
        // Not listed anywhere: a last resort.
        assertEquals(listOf(Route("52", hidden = true)), rear[3].routes)
    }

    @Test fun `prefers two lenses inside one camera, then two cameras, then unlisted ones`() {
        val r = pairRoutes(rear[0], rear[1])
        assertEquals(Route("0", "2") to Route("0", "5"), r.first())
        assertEquals(Route("0", "2") to Route("0"), r[1])
        assertEquals(Route("2") to Route("0"), r[2])
        assertTrue(pairRoutes(rear[0], rear[3]).all { it.second.hidden })
        assertTrue(r.none { (a, b) -> a == b })
    }

    @Test fun `makes every pair once`() {
        assertEquals(6, lensPairs(rear).size)
        assertEquals(0, lensPairs(rear.take(1)).size)
    }

    @Test fun `tries ways until one works and keeps the first failure`() {
        val tried = mutableListOf<Int>()
        val (hit, ok) = firstWorking(listOf(1, 2, 3)) { tried += it; StreamOutcome(it == 2, error = "e$it") }
        assertEquals(2, hit)
        assertTrue(ok.ok)
        assertEquals(listOf(1, 2), tried)
        val (none, bad) = firstWorking(listOf(1, 2)) { StreamOutcome(false, error = "e$it") }
        assertNull(none)
        assertEquals("e1", bad.error)
        assertFalse(firstWorking(emptyList<Int>()) { StreamOutcome(true) }.second.ok)
    }

    @Test fun `tells measured calibration from textbook values and zeros`() {
        val c = CameraInfo("0", calibrationArray = Px(4000, 3000))
        assertEquals(Calibration.NONE, calibrationKind(c))
        assertEquals(Calibration.NONE, calibrationKind(c.copy(intrinsics = listOf(0f, 0f, 0f, 0f, 0f))))
        assertEquals(Calibration.NOMINAL, calibrationKind(c.copy(intrinsics = listOf(2600f, 2600f, 2000f, 1500f, 0f))))
        assertEquals(Calibration.MEASURED, calibrationKind(c.copy(intrinsics = listOf(2611f, 2610f, 2013.4f, 1489.2f, 0f))))
    }

    @Test fun `measures the distance between lenses`() {
        val q = listOf(0f, 0f, 0f, 1f)
        val a = CameraInfo("a", poseTranslation = listOf(0f, 0f, 0f), poseRotation = q, poseReference = "primary camera")
        val b = a.copy(id = "b", poseTranslation = listOf(0.012f, -0.016f, 0f))
        assertEquals(20.0, baselineMm(a, b)!!, 0.001)
        assertNull("all zeros say nothing", baselineMm(a, a))
        assertNull("different reference points", baselineMm(a, b.copy(poseReference = "gyroscope")))
        assertNull("undefined reference", baselineMm(a.copy(poseReference = "undefined"), b.copy(poseReference = "undefined")))
    }

    @Test fun `ignores positions copied from the main lens`() {
        val q = listOf(0.7f, -0.7f, 0f, 0f)
        fun CameraInfo.at(y: Float) = copy(poseTranslation = listOf(0f, y, 0f), poseRotation = q, poseReference = "primary camera")
        val cams = cameras.map { if (it.id == "2") it.at(0.018f) else it.at(0f) }
        val p = Probe("Test phone", cams, groupLenses(cams))
        val (wide, main, tele, longTele) = p.rearLenses
        assertEquals(setOf(wide.key, main.key), p.positioned.filter { k -> p.rearLenses.any { it.key == k } }.toSet())
        assertEquals(18.0, p.baseline(wide, main)!!, 0.001)
        assertNull(p.baseline(wide, tele))
        assertNull(p.baseline(tele, longTele))
        assertTrue(reportText(p, "1").contains("placeholder, same as another lens"))
    }

    @Test fun `estimates stereo depth noise from the coarser lens`() {
        val main = rear[1].info
        val wide = rear[0].info
        val s = Px(4000, 3000)
        // f = 6.3 / 9.6 * 4000 = 2625 px: 300^2 * 0.25 / (2625 * 20)
        assertEquals(0.4286, stereoNoiseMm(300.0, 20.0, main, s, main, s)!!, 0.001)
        assertEquals(0.7364, stereoNoiseMm(300.0, 20.0, main, s, wide, s)!!, 0.001)
        assertNull(stereoNoiseMm(300.0, 0.0, main, s, wide, s))
    }

    @Test fun `picks sizes`() {
        assertEquals(Px(1440, 1080), previewSize(listOf(Px(4000, 3000), Px(1920, 1080), Px(1440, 1080), Px(1280, 960))))
        assertEquals(Px(1280, 720), previewSize(listOf(Px(4000, 3000), Px(1280, 720))))
        assertEquals(Px(4000, 3000), previewSize(listOf(Px(4000, 3000), Px(8000, 6000))))
        assertNull(previewSize(emptyList()))
    }

    @Test fun `converts focus distance`() {
        assertEquals(22.2, closestFocusCm(4.5f)!!, 0.1)
        assertNull(closestFocusCm(0f))
        assertNull(closestFocusCm(null))
    }

    @Test fun `measures frame rate and offset`() {
        val a = (0 until 30).map { it * 33_333_333L }
        assertEquals(30.0, fps(a)!!, 0.01)
        assertNull(fps(listOf(5L)))
        val b = a.drop(3).map { it + 400_000L }
        assertEquals(0.4, medianOffsetMs(a, b)!!, 0.001)
        assertNull(medianOffsetMs(a, emptyList()))
    }

    @Test fun `turns the small picture upright`() {
        // 3 x 2 pixels with one byte of padding per row
        val buf = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 0, 4, 5, 6, 0))
        val size = Px(3, 2)
        val t = makeThumb(buf, 4, 1, size, 90)
        assertEquals(2 to 3, t.w to t.h)
        assertArrayEquals(byteArrayOf(4, 1, 5, 2, 6, 3), t.luma)
        assertArrayEquals(byteArrayOf(3, 6, 2, 5, 1, 4), makeThumb(buf, 4, 1, size, 270).luma)
        assertArrayEquals(byteArrayOf(6, 5, 4, 3, 2, 1), makeThumb(buf, 4, 1, size, 180).luma)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), makeThumb(buf, 4, 1, size, 0).luma)
    }

    @Test fun `stays inside the last row, which has no padding`() {
        val size = Px(1440, 1080)
        val stride = 1472
        val t = makeThumb(ByteBuffer.allocate(stride * 1079 + 1440), stride, 1, size, 90)
        assertEquals(216 to 288, t.w to t.h)
    }

    @Test fun `report works before, during and after a test and ignores the phone language`() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            val p = Probe("Test phone", cameras, lenses)
            assertTrue(reportText(p, "1").contains("Live test: not run"))
            assertEquals(Level.UNKNOWN, findings(p).first().level)

            fun stat(l: Lens, r: Route) = StreamStat(l.key, r, Px(1440, 1080), false, 30, 29.97)
            fun good(vararg l: Lens) = StreamOutcome(true, l.map { stat(it, it.routes[0]) }, if (l.size == 2) 0.4 else null, true)
            val lensTests = rear.map { l ->
                LensTest(l.key, if (l == rear[3]) StreamOutcome(false, error = "device error") else good(l))
            }
            val partly = p.copy(lensTests = lensTests)
            assertTrue(reportText(partly, "1").contains("stopped early"))

            val full = partly.copy(
                testsComplete = true,
                pairTests = listOf(
                    PairTest(rear[0].key, rear[1].key, good(rear[0], rear[1])),
                    PairTest(rear[1].key, rear[2].key, StreamOutcome(false, error = "the phone refused this combination")),
                ),
            )
            val text = reportText(full, "1")
            assertTrue(text.contains("works, 1440x1080 at 30.0 fps + 1440x1080 at 30.0 fps, 0.4 ms apart by the phone's own timestamps"))
            assertTrue(text.contains("failed: the phone refused this combination"))
            assertFalse(text.contains("null"))
            val f = findings(full)
            assertEquals(Level.PARTIAL, f[0].level)
            assertTrue(f[0].detail.contains("Nothing from Tele 112 mm"))
            assertEquals("1 of 2 pairs: Ultrawide 13 mm + Main 23 mm.", f[1].detail)
            assertNotNull(f.firstOrNull { it.title == "Factory calibration" && it.level == Level.BAD })
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test fun `copes with a phone that reports nothing`() {
        val bare = listOf(CameraInfo("0"))
        val p = Probe("Bare", bare, groupLenses(bare), testsComplete = true)
        assertEquals("Rear (camera 0)", p.lenses.single().name)
        assertFalse(reportText(p, "1").contains("null"))
    }
}
