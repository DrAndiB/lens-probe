package lu.andreasbraun.lensprobe

enum class Level { GOOD, PARTIAL, BAD, UNKNOWN }

data class Finding(val level: Level, val title: String, val detail: String)

private fun levelOf(hits: Int, total: Int) = when {
    total == 0 || hits == 0 -> Level.BAD
    hits == total -> Level.GOOD
    else -> Level.PARTIAL
}

private fun names(lenses: List<Lens>) = lenses.joinToString(", ") { it.name }

/** The answers that decide how a 3D scanning app could be built on this phone. */
fun findings(p: Probe): List<Finding> {
    val rear = p.rearLenses
    val out = mutableListOf<Finding>()

    if (p.lensTests.isEmpty()) {
        out += Finding(Level.UNKNOWN, "Lenses an app can use", "${rear.size} rear lenses found. Run the live test to see which ones deliver pictures.")
    } else {
        val works = rear.filter { p.lensTest(it.key)?.yuv?.ok == true }
        val fails = rear - works.toSet()
        out += Finding(
            levelOf(works.size, rear.size), "Lenses an app can use",
            (if (works.isEmpty()) "No rear lens delivered pictures." else "Pictures from ${names(works)}.") +
                if (fails.isEmpty() || works.isEmpty()) "" else " Nothing from ${names(fails)}.",
        )
    }

    val pairsOk = p.pairTests.filter { it.preview.ok }
    fun pairName(t: PairTest) = "${p.lens(t.a)?.name} + ${p.lens(t.b)?.name}"
    out += when {
        p.pairTests.isEmpty() -> Finding(
            Level.UNKNOWN, "Two lenses at once",
            if (p.testsComplete) "Not tested: fewer than two rear lenses work." else "Run the live test to find out.",
        )
        pairsOk.isEmpty() -> Finding(Level.BAD, "Two lenses at once", "None of the ${p.pairTests.size} pairs worked. The app would have to use one lens at a time.")
        else -> Finding(
            levelOf(pairsOk.size, p.pairTests.size), "Two lenses at once",
            "${pairsOk.size} of ${p.pairTests.size} pairs: ${pairsOk.joinToString("; ", transform = ::pairName)}.",
        )
    }

    val measured = rear.filter { calibrationKind(it.info) == Calibration.MEASURED }
    val nominal = rear.filter { calibrationKind(it.info) == Calibration.NOMINAL }
    val posed = rear.filter { it.key in p.positioned }
    out += Finding(
        if (measured.isEmpty() && nominal.isNotEmpty()) Level.PARTIAL else levelOf(measured.size, rear.size),
        "Factory calibration",
        when {
            measured.isNotEmpty() -> "Measured values for ${names(measured)}."
            nominal.isNotEmpty() -> "Only textbook values, not measured ones. The app would calibrate with a printed pattern."
            else -> "None provided. The app would calibrate with a printed pattern."
        } + if (posed.isEmpty()) " No lens positions." else " Lens positions for ${names(posed)}.",
    )

    val rawClaim = rear.filter { it.info.rawSizes.isNotEmpty() }
    val rawWorks = rear.filter { p.lensTest(it.key)?.raw?.ok == true }
    out += if (p.lensTests.isEmpty() && rawClaim.isNotEmpty()) {
        Finding(Level.UNKNOWN, "RAW pictures", "Promised for ${names(rawClaim)}. Not tested yet.")
    } else {
        Finding(
            levelOf(rawWorks.size, rear.size), "RAW pictures",
            if (rawWorks.isEmpty()) "Not available from any rear lens." else "Work with ${names(rawWorks)}.",
        )
    }

    val fixed = rear.filter { it.info.manualSensor && it.info.manualFocus }
    out += Finding(
        if (fixed.isEmpty()) Level.BAD else Level.UNKNOWN, "Focus and exposure can be locked",
        if (fixed.isEmpty()) "Not on any rear lens." else "Promised for ${names(fixed)}. This app doesn't test it.",
    )
    return out
}

fun describe(o: StreamOutcome?): String {
    if (o == null) return "not tried"
    if (!o.ok) return "failed" + (o.error?.let { ": $it" } ?: "")
    val s = o.streams.joinToString(" + ") { st -> "${st.size} at ${st.fps?.fmt(1) ?: "?"} fps" }
    return "works, $s" + (o.offsetMs?.let { ", ${it.fmt(1)} ms apart by the phone's own timestamps" } ?: "")
}

/** Everything as plain text, meant to be shared and read outside the app. */
fun reportText(p: Probe, appVersion: String): String = buildString {
    fun line(label: String, value: Any?) {
        if (value != null) append("  ").append(label).append(": ").append(value).append('\n')
    }
    fun list(v: List<Float>?, d: Int) = v?.joinToString(", ") { it.fmt(d) }

    append("LENS PROBE REPORT\n").append(p.device).append("\nApp ").append(appVersion).append('\n')
    append("Live test: ").append(
        when {
            p.testsComplete -> "complete"
            p.lensTests.isEmpty() -> "not run"
            else -> "stopped early"
        }
    ).append("\n\nSUMMARY\n")
    for (f in findings(p)) append("- [").append(f.level).append("] ").append(f.title).append(": ").append(f.detail).append('\n')

    append("\nLENSES\n")
    for (l in p.lenses) {
        append(l.name).append('\n')
        if (hasPose(l.info) && l.key !in p.positioned) line("position", "placeholder, same as another lens")
        line("ways to reach it", l.routes.joinToString("; ").ifEmpty { "none" })
        val t = p.lensTest(l.key)
        if (t != null) {
            line("pictures", describe(t.yuv))
            line("route used", t.yuv.streams.firstOrNull()?.route?.takeIf { t.yuv.ok })
            line("RAW", describe(t.raw))
            t.yuv.streams.firstOrNull()?.let { s ->
                line("focal length during test", s.focalMm?.let { "${it.fmt(2)} mm" })
                line("focus during test", closestFocusCm(s.focusDiopters)?.let { "${it.fmt(0)} cm" })
                line("rolling shutter", s.rollingShutterMs?.let { "${it.fmt(1)} ms" })
            }
        }
    }

    if (p.pairTests.isNotEmpty()) append("\nPAIRS\n")
    for (t in p.pairTests) {
        val a = p.lens(t.a) ?: continue
        val b = p.lens(t.b) ?: continue
        append(a.name).append(" + ").append(b.name).append('\n')
        line("preview size", describe(t.preview))
        if (t.preview.ok) {
            line("routes", t.preview.streams.joinToString(" + ") { it.route.toString() })
            line("full size", describe(t.full))
            line("RAW", describe(t.raw))
        }
        line("phone claims support", t.preview.declaredSupported)
        p.baseline(a, b)?.let { base ->
            line("distance between lenses", "${base.fmt(1)} mm")
            val (sa, sb) = t.preview.streams.takeIf { it.size == 2 }?.let { it[0].size to it[1].size } ?: return@let
            line("estimated depth noise at 30 cm", stereoNoiseMm(300.0, base, a.info, sa, b.info, sb)?.let { "${it.fmt(2)} mm" })
        }
    }

    append("\nOfficially concurrent camera IDs: ")
    append(p.concurrentIds.joinToString(" ") { it.sorted().toString() }.ifEmpty { "none" }).append('\n')

    for (c in p.cameras) {
        append("\nCAMERA ID ").append(c.id).append(" (").append(lensName(c))
        if (c.isLogical) append(", logical")
        if (!c.listed) append(", unlisted")
        append(")\n")
        line("level", c.hardwareLevel)
        line("capabilities", c.capabilities.joinToString(", "))
        if (c.isLogical) line("contains", c.physicalIds.joinToString(", "))
        line("frame sync", c.syncType)
        line("focal length", c.focalLengths.joinToString(", ") { "${it.fmt(2)} mm" })
        line("aperture", c.apertures.joinToString(", ") { "f/${it.fmt(1)}" })
        val width = c.sensorWidthMm
        val height = c.sensorHeightMm
        if (width != null && height != null) line("sensor", "${width.fmt(2)} x ${height.fmt(2)} mm")
        line("horizontal view", c.horizontalFov()?.let { "${it.fmt(1)} deg" })
        line("pixels", c.pixelArray)
        line("pixels in high-resolution mode", c.maxPixelArray)
        line("closest focus", closestFocusCm(c.minFocusDiopters)?.let { "${it.fmt(1)} cm" } ?: c.minFocusDiopters?.let { "fixed focus" })
        line("focus scale", c.focusScale)
        line("calibration", calibrationKind(c).name.lowercase())
        line("intrinsics fx, fy, cx, cy, s", list(c.intrinsics, 3))
        line("intrinsics grid", c.calibrationArray)
        line("distortion", list(c.distortion, 6))
        line("position (m)", list(c.poseTranslation, 5))
        line("rotation (quaternion)", list(c.poseRotation, 5))
        line("position relative to", c.poseReference)
        line("largest picture", largest(c.yuvSizes))
        line("largest high-resolution picture", largest(c.highResSizes))
        line("RAW sizes", c.rawSizes.joinToString(", ").ifEmpty { "none" })
        line("depth sizes", c.depthSizes.joinToString(", ").ifEmpty { "none" })
        line("exposure", c.exposureNs?.let { "${(it.first / 1000.0).fmt(1)} us to ${(it.second / 1e6).fmt(0)} ms" })
        line("ISO", c.iso?.let { "${it.first} to ${it.second}" })
        line("manual exposure", c.manualSensor)
        line("manual focus", c.manualFocus)
        line("optical stabiliser", if (!c.hasOis) "none" else if (c.oisCanBeOff) "can be switched off" else "always on")
        line("clock shared with motion sensors", c.realtimeClock)
    }
}
