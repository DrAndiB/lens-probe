package lu.andreasbraun.lensprobe.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import lu.andreasbraun.lensprobe.Calibration
import lu.andreasbraun.lensprobe.Finding
import lu.andreasbraun.lensprobe.Lens
import lu.andreasbraun.lensprobe.LensTest
import lu.andreasbraun.lensprobe.Level
import lu.andreasbraun.lensprobe.PairTest
import lu.andreasbraun.lensprobe.Probe
import lu.andreasbraun.lensprobe.ProbeViewModel
import lu.andreasbraun.lensprobe.StreamOutcome
import lu.andreasbraun.lensprobe.Thumb
import lu.andreasbraun.lensprobe.baselineMm
import lu.andreasbraun.lensprobe.calibrationKind
import lu.andreasbraun.lensprobe.closestFocusCm
import lu.andreasbraun.lensprobe.findings
import lu.andreasbraun.lensprobe.fmt
import lu.andreasbraun.lensprobe.hasPose
import lu.andreasbraun.lensprobe.largest

private val Good = Color(0xFF7ED492)
private val Partial = Color(0xFFF2C063)
private val Bad = Color(0xFFF28B82)

@Composable
fun ProbeScreen(
    vm: ProbeViewModel,
    granted: Boolean,
    onAllow: () -> Unit,
    allowLabel: String,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    val probe = vm.probe
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text("Lens Probe", color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.headlineMedium)
            Dim(probe.device)
        }

        val readError = vm.readError
        when {
            !granted -> Panel {
                Body("Lens Probe needs the camera to read the calibration and to test the lenses. It saves no pictures and has no internet access.")
                Button(onClick = onAllow) { Text(allowLabel) }
            }

            readError != null -> Panel {
                Body("The cameras could not be read: $readError")
                Button(onClick = { vm.read() }) { Text("Try again") }
            }

            probe.cameras.isEmpty() -> Dim("Reading the cameras…")
            else -> Results(vm, probe, onShare, onCopy)
        }
    }
}

@Composable
private fun Results(vm: ProbeViewModel, probe: Probe, onShare: () -> Unit, onCopy: () -> Unit) {
    val progress = vm.progress
    if (progress != null) {
        Panel {
            Body("Testing ${progress.label}")
            LinearProgressIndicator(
                progress = { progress.done.toFloat() / maxOf(1, progress.total) },
                modifier = Modifier.fillMaxWidth(),
            )
            Dim("${progress.done} of ${progress.total} done. Keep the app open.")
            OutlinedButton(onClick = { vm.stopTest() }) { Text("Stop") }
        }
    } else {
        if (probe.lensTests.isEmpty()) {
            Body("The live test opens each rear lens, then every pair of lenses together. It takes a minute or two. Point the phone at something bright with some detail.")
        } else if (!probe.testsComplete) {
            Body("The test was stopped early, so some results are missing.")
        }
        if (probe.testsComplete) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onShare) { Text("Share report") }
                OutlinedButton(onClick = onCopy) { Text("Copy report") }
            }
            OutlinedButton(onClick = { vm.startTest() }) { Text("Run the test again") }
        } else {
            Button(onClick = { vm.startTest() }) { Text("Run live test") }
            OutlinedButton(onClick = onShare) { Text("Share report so far") }
        }
    }

    Panel {
        Heading("For a 3D scanner")
        findings(probe).forEach { FindingRow(it) }
    }

    Heading("Rear lenses")
    probe.rearLenses.forEach { LensCard(it, probe.lensTest(it.key), vm.thumbs[it.key]) }

    if (probe.pairTests.isNotEmpty()) {
        Heading("Two lenses at once")
        probe.pairTests.forEach { PairCard(it, probe) }
    }
}

@Composable
private fun FindingRow(f: Finding) {
    val (word, color) = when (f.level) {
        Level.GOOD -> "Yes" to Good
        Level.PARTIAL -> "Partly" to Partial
        Level.BAD -> "No" to Bad
        Level.UNKNOWN -> "Open" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row {
        Text(word, Modifier.width(62.dp), color = color, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
        Column(Modifier.weight(1f)) {
            Body(f.title)
            Dim(f.detail)
        }
    }
}

@Composable
private fun LensCard(lens: Lens, test: LensTest?, thumb: Thumb?) {
    var open by remember(lens.key) { mutableStateOf(false) }
    val i = lens.info
    Panel(Modifier.clickable { open = !open }) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Heading(lens.name)
                Dim("Closest focus: " + (closestFocusCm(i.minFocusDiopters)?.let { "${it.fmt(0)} cm" } ?: "not given"))
                Dim("Largest picture: " + (largest(i.yuvSizes) ?: "not given"))
                Dim(
                    "Calibration: " + when (calibrationKind(i)) {
                        Calibration.MEASURED -> "measured"
                        Calibration.NOMINAL -> "textbook values only"
                        Calibration.NONE -> "none"
                    }
                )
                if (test == null) {
                    Dim("RAW: " + if (i.rawSizes.isEmpty()) "no" else "promised")
                } else {
                    Outcome("Pictures", test.yuv)
                    if (i.rawSizes.isEmpty()) Dim("RAW: no") else Outcome("RAW", test.raw)
                }
            }
            if (thumb != null) ThumbImage(thumb)
        }
        if (open) {
            Dim("Reached through: " + lens.routes.joinToString("; ").ifEmpty { "nothing an app can open" })
            Dim("Aperture: " + i.apertures.joinToString(", ") { "f/${it.fmt(1)}" }.ifEmpty { "not given" })
            Dim("Manual exposure: ${yes(i.manualSensor)}. Manual focus: ${yes(i.manualFocus)}.")
            Dim("Stabiliser: " + if (!i.hasOis) "none" else if (i.oisCanBeOff) "can be switched off" else "always on")
            Dim("Lens position: " + if (hasPose(i)) "given" else "not given")
            Dim("Clock shared with motion sensors: ${yes(i.realtimeClock)}")
        }
        Text(
            if (open) "Show less" else "Show more",
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun PairCard(t: PairTest, probe: Probe) {
    val a = probe.lens(t.a) ?: return
    val b = probe.lens(t.b) ?: return
    Panel {
        Body("${a.name} + ${b.name}")
        Outcome("Preview size", t.preview)
        if (t.preview.ok) {
            Outcome("Full size", t.full)
            Outcome("RAW", t.raw)
            t.preview.offsetMs?.let { Dim("Pictures ${it.fmt(1)} ms apart") }
        }
        baselineMm(a.info, b.info)?.let { Dim("Lenses ${it.fmt(1)} mm apart") }
    }
}

@Composable
private fun Outcome(label: String, o: StreamOutcome?) {
    val text = when {
        o == null -> "not available"
        o.ok -> "works" + (o.streams.mapNotNull { it.fps }.minOrNull()?.let { ", ${it.fmt(0)} per second" } ?: "")
        else -> "failed, ${o.error ?: "no reason given"}"
    }
    Text(
        "$label: $text",
        color = when {
            o == null -> MaterialTheme.colorScheme.onSurfaceVariant
            o.ok -> Good
            else -> Bad
        },
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun ThumbImage(t: Thumb) {
    val image = remember(t) {
        val px = IntArray(t.luma.size) { val v = t.luma[it].toInt() and 0xFF; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        Bitmap.createBitmap(px, t.w, t.h, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Image(
        bitmap = image,
        contentDescription = "Test picture from this lens",
        modifier = Modifier.width(96.dp).clip(RoundedCornerShape(8.dp)),
        contentScale = ContentScale.FillWidth,
    )
}

@Composable
private fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .then(modifier)
            .padding(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun Heading(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Body(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)

@Composable
private fun Dim(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

private fun yes(b: Boolean) = if (b) "yes" else "no"
