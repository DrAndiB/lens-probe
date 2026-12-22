package lu.andreasbraun.objectscan.ui

import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import lu.andreasbraun.lensprobe.closestFocusCm
import lu.andreasbraun.lensprobe.fmt
import lu.andreasbraun.objectscan.Coverage
import lu.andreasbraun.objectscan.Hint
import lu.andreasbraun.objectscan.Light
import lu.andreasbraun.objectscan.Live
import lu.andreasbraun.objectscan.LockInfo
import lu.andreasbraun.objectscan.Move
import lu.andreasbraun.objectscan.PreviewFrame
import lu.andreasbraun.objectscan.RING_FRACTION
import lu.andreasbraun.objectscan.ScanViewModel
import lu.andreasbraun.objectscan.Stage
import lu.andreasbraun.objectscan.turn
import kotlin.math.roundToInt

internal val Soft = Color(0xFFF2A071)
private val Taken = Color(0xFF7ED492)

@Composable
internal fun CaptureScreen(vm: ScanViewModel) {
    val stage = vm.stage
    val live = vm.live
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(),
    ) {
        Preview(
            vm.preview,
            orientation = vm.setups?.getOrNull(vm.chosen)?.detail?.info?.sensorOrientation ?: 90,
            ring = when {
                stage != Stage.CAPTURING -> Color.White
                live.hint == Hint.TOO_SOFT -> Soft
                live.hint == Hint.TAKING -> Taken
                else -> Color.White
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Dome(live, Modifier.size(124.dp))
            val (title, detail) = words(stage, live, vm.lock)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    title, color = if (live.hint == Hint.TOO_SOFT) Soft else MaterialTheme.colorScheme.onBackground,
                    fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleLarge,
                )
                Dim(detail)
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (stage) {
                Stage.STARTING, Stage.AIMING, Stage.LOCKING -> {
                    Button(onClick = { vm.lockAndStart() }, enabled = stage == Stage.AIMING) { Text("Lock and start") }
                    OutlinedButton(onClick = { vm.finish() }) { Text("Cancel") }
                }
                Stage.CAPTURING -> {
                    Button(onClick = { vm.finish() }) { Text("Finish") }
                    OutlinedButton(onClick = { vm.shootNow() }) { Text("Take picture") }
                }
                Stage.SAVING -> Dim("Saving the last pictures…")
            }
        }
    }
}

private fun words(stage: Stage, live: Live, lock: LockInfo?): Pair<String, String> = when (stage) {
    Stage.STARTING -> "Starting" to "Opening both lenses."
    Stage.AIMING -> "Frame the object" to "Keep it inside the circle, as close as it stays sharp, seen from the side. Then keep this distance for the whole scan."
    Stage.LOCKING -> "Hold still" to "Fixing focus and exposure."
    Stage.SAVING -> "Finishing" to "${live.shots} pictures"
    Stage.CAPTURING -> {
        val count = "${live.shots} pictures, ${live.cells.size} of ${Coverage.DOME.sumOf { it.sectors }} views."
        when (live.hint) {
            Hint.HOLD_STILL -> "Hold still" to count
            Hint.TAKING -> "Taking it" to count
            Hint.TOO_SOFT -> "Not sharp" to "Go back to your starting distance. If this side has no pattern, tap Take picture."
            Hint.COMPLETE -> "All views taken" to "$count Tap Finish."
            Hint.OUT_OF_DOME, Hint.MOVE_ON -> when (live.move) {
                Move.LEFT -> "Walk left"
                Move.RIGHT -> "Walk right"
                Move.UP -> "Go higher"
                else -> "Go lower"
            } to "$count ${lockLine(lock)}"
            null -> "Move around it" to count
        }
    }
}

private fun lockLine(l: LockInfo?): String {
    if (l == null) return ""
    val light = when (l.light) {
        Light.TOO_DARK -> " Too dark, add light."
        Light.LOW -> " More light would help."
        Light.GOOD -> ""
    }
    val focus = closestFocusCm(l.focusDiopters)?.let { " at ${it.fmt(0)} cm" } ?: ""
    val time = l.exposureNs?.let { ", 1/${(1e9 / it).roundToInt()} s" } ?: ""
    return "Focus$focus$time, ISO ${l.iso ?: "?"}.$light"
}

@Composable
private fun Preview(frame: PreviewFrame?, orientation: Int, ring: Color, modifier: Modifier) {
    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val matrix = remember { Matrix() }
    Canvas(modifier) {
        val b = frame?.bitmap ?: return@Canvas
        val quarter = orientation % 180 != 0
        val w = if (quarter) b.height else b.width
        val h = if (quarter) b.width else b.height
        val scale = minOf(size.width / w, size.height / h)
        matrix.reset()
        matrix.postTranslate(-b.width / 2f, -b.height / 2f)
        matrix.postRotate(orientation.toFloat())
        matrix.postScale(scale, scale)
        matrix.postTranslate(center.x, center.y)
        drawIntoCanvas { it.nativeCanvas.drawBitmap(b, matrix, paint) }
        val radius = minOf(w, h) * scale * RING_FRACTION.toFloat() / 2
        drawCircle(Color.Black.copy(alpha = 0.45f), radius, center, style = Stroke(5.dp.toPx()))
        drawCircle(ring, radius, center, style = Stroke(2.5.dp.toPx()))
    }
}

/** The dome of views from above. The phone is always at the bottom, the object in the middle. */
@Composable
private fun Dome(live: Live, modifier: Modifier) {
    val empty = MaterialTheme.colorScheme.outline
    val here = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val full = minOf(size.width, size.height) / 2 - 7.dp.toPx()
        fun radius(elevation: Double) = (full * (1 - elevation.coerceIn(0.0, 90.0) / 90)).toFloat()
        val azimuth = live.view?.azimuth ?: 0.0
        Coverage.DOME.forEachIndexed { r, ring ->
            val outer = radius(ring.low)
            val inner = radius(ring.high)
            if (ring.sectors == 1) {
                drawCircle(if ((r to 0) in live.cells) Taken else empty, outer - 1.5.dp.toPx(), center)
                return@forEachIndexed
            }
            val mid = (outer + inner) / 2
            val width = outer - inner - 2.5.dp.toPx()
            val step = 360f / ring.sectors
            for (s in 0 until ring.sectors) {
                // Walking right moves the phone against the clock when seen from above.
                val start = 90 - turn(azimuth, (s + 1) * step.toDouble()).toFloat()
                drawArc(
                    if ((r to s) in live.cells) Taken else empty, start + 1.5f, step - 3f, useCenter = false,
                    topLeft = Offset(center.x - mid, center.y - mid), size = Size(mid * 2, mid * 2), style = Stroke(width),
                )
            }
        }
        live.view?.let { drawCircle(here, 5.5.dp.toPx(), Offset(center.x, center.y + radius(it.elevation))) }
    }
}
