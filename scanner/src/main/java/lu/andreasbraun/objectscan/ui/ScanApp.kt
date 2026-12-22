package lu.andreasbraun.objectscan.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import lu.andreasbraun.lensprobe.fmt
import lu.andreasbraun.objectscan.LensSetup
import lu.andreasbraun.objectscan.ModelInfo
import lu.andreasbraun.objectscan.ModelMesh
import lu.andreasbraun.objectscan.Page
import lu.andreasbraun.objectscan.SavedScan
import lu.andreasbraun.objectscan.ScanViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ScanApp(vm: ScanViewModel, granted: Boolean, allowLabel: String, onAllow: () -> Unit, onShare: (Uri) -> Unit, onReport: (copy: Boolean) -> Unit) {
    BackHandler(enabled = vm.page != Page.HOME) { if (vm.page == Page.CAPTURE) vm.finish() else vm.home() }
    val scan = vm.current
    when {
        vm.page == Page.CAPTURE -> CaptureScreen(vm)
        vm.page == Page.SCAN && scan != null -> ScanScreen(vm, scan, onShare)
        else -> HomeScreen(vm, granted, allowLabel, onAllow, onReport)
    }
}

@Composable
private fun Screen(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) { content() }
}

@Composable
private fun HomeScreen(vm: ScanViewModel, granted: Boolean, allowLabel: String, onAllow: () -> Unit, onReport: (copy: Boolean) -> Unit) = Screen {
    Title("Object Scan")
    vm.message?.let { Warning(it) }
    vm.closed?.let { c ->
        Panel {
            Warning("The app closed unexpectedly on ${SimpleDateFormat("dd.MM. 'at' HH:mm", Locale.ROOT).format(Date(c.time))}.")
            Body(c.plain + " Your scans are still here.")
            Dim("The report says what happened. It holds technical details about the phone and the scans, but no pictures.")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { onReport(false) }) { Text("Share report") }
                OutlinedButton(onClick = { onReport(true) }) { Text("Copy report") }
            }
            TextButton(onClick = { vm.forgetClosed() }) { Text("Dismiss") }
        }
    }
    val setups = vm.setups
    when {
        !granted -> Panel {
            Body("Object Scan needs the camera to take the pictures. It has no internet access.")
            Button(onClick = onAllow) { Text(allowLabel) }
        }

        setups == null -> Dim("Looking for the lenses…")
        setups.isEmpty() -> Warning("This phone doesn't let an app run a main lens and the ultrawide together.")
        else -> {
            Panel {
                Body("Put the object on a printed page or a newspaper, in bright, even light. Leave room to walk around it.")
                if (setups.size > 1) setups.forEachIndexed { i, s -> LensChoice(s, i == 0, vm.knowsSize(s), vm.chosen == i) { vm.chosen = i } }
                Button(onClick = { vm.startCapture() }, enabled = vm.making == null) { Text("New scan") }
                if (vm.making != null) Dim("A model is being made. Wait for it or stop it first.")
            }
        }
    }
    if (granted) Panel { SoundSwitch(vm.soundOn, vm::switchSound) }
    if (vm.scans.isNotEmpty()) {
        Heading("Saved scans")
        vm.scans.forEach { s ->
            Panel(Modifier.clickable { vm.openScan(s) }) {
                Body(readable(s.name))
                val making = vm.making?.takeIf { it.scan == s.name }
                Dim("${s.pictures} views, ${megabytes(s)}" + if (s.hasModel) ", with model" else "")
                if (making != null) LinearProgressIndicator(progress = { making.part }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    if (vm.closed == null) TextButton(onClick = { onReport(false) }) { Text("Share a problem report") }
}

@Composable
private fun SoundSwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Body("Shutter sound")
            Dim(if (on) "Each picture clicks and vibrates." else "Each picture only vibrates.")
        }
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun LensChoice(s: LensSetup, first: Boolean, knowsSize: Boolean, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(end = 12.dp))
        Column {
            Body(s.detail.name)
            Dim(
                (if (first) "For most objects. Start with this one." else "Finer detail on small objects, from further away.") +
                    if (knowsSize) "" else " Gives the shape, but not the real size.",
            )
        }
    }
}

@Composable
private fun ScanScreen(vm: ScanViewModel, s: SavedScan, onShare: (Uri) -> Unit) = Screen {
    var asking by remember { mutableStateOf(false) }
    val making = vm.making
    val here = making?.scan == s.name
    Title(readable(s.name))
    Dim("${s.pictures} views, ${megabytes(s)}")
    vm.message?.let { Warning(it) }

    val model = vm.model
    if (making != null && here) {
        Panel {
            Body(making.label)
            LinearProgressIndicator(progress = { making.part }, modifier = Modifier.fillMaxWidth())
            Dim("Keep the app open. The work pauses when you switch to another app.")
            OutlinedButton(onClick = { vm.stopModel() }) { Text("Stop") }
        }
    } else if (model != null) {
        ModelPanel(model.first, model.second, { vm.shareModel(s, it, onShare) })
    }
    if (!here) {
        Panel {
            if (model == null) {
                Body("Make the 3D model on this phone. That is a few minutes of hard work for it, so expect it to get warm.")
                Button(onClick = { vm.makeModel(s) }, enabled = making == null) { Text("Make the model") }
            } else {
                OutlinedButton(onClick = { vm.makeModel(s) }, enabled = making == null) { Text("Make it again") }
            }
            if (making != null) Dim("Another model is being made right now.")
        }
    }

    Panel {
        val progress = vm.exporting
        if (progress != null) {
            Body("Packing the pictures")
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        } else {
            Body("Or make it on a PC. This packs all pictures into ${s.name}.zip in Downloads/ObjectScan and opens the share menu.")
            OutlinedButton(onClick = { vm.export(s, onShare) }) { Text("Export pictures") }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { vm.home() }) { Text("Back") }
        OutlinedButton(onClick = { asking = true }, enabled = vm.exporting == null && !here) { Text("Delete scan") }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Delete this scan?") },
            text = { Text("The ${s.pictures} views and the model are removed from the app. Files that you exported stay where they are.") },
            confirmButton = { TextButton(onClick = { asking = false; vm.delete(s) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun ModelPanel(info: ModelInfo, mesh: ModelMesh, onShare: (String) -> Unit) {
    var coloured by remember { mutableStateOf(true) }
    var details by remember { mutableStateOf(false) }
    AndroidView(
        factory = { ModelView(it) },
        update = { it.show(mesh, coloured) },
        modifier = Modifier.fillMaxWidth().height(380.dp),
    )
    Panel {
        if (info.realSize) {
            Body("${info.length.fmt(1)} × ${info.width.fmt(1)} × ${info.height.fmt(1)} mm")
            Dim("Length, width and height. Check one of them with a ruler the first time.")
        } else {
            Warning("The real size is not known.")
        }
        if (info.patchy) Warning("Large parts had too little pattern to measure. A matt spray, some chalk dust or more light helps.")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { onShare("stl") }) { Text("Share for printing") }
            OutlinedButton(onClick = { coloured = !coloured }) { Text(if (coloured) "Shape only" else "Colours") }
        }
        OutlinedButton(onClick = { onShare("ply") }) { Text("Share with colours") }
        Dim("The printing file (STL) is closed: parts that no picture shows are filled in. The coloured file (PLY) keeps the gaps.")
        if (details) {
            Dim("Made in ${info.seconds / 60}:${"%02d".format(Locale.ROOT, info.seconds % 60)} minutes. ${info.triangles} triangles, ${info.cubeMm.fmt(2)} mm grid.")
            info.notes.forEach { Dim(it) }
        }
        TextButton(onClick = { details = !details }) { Text(if (details) "Hide details" else "Details") }
    }
}

/** scan-20261222-134501 becomes 22.12.2026, 13:45 */
private fun readable(name: String): String =
    Regex("""scan-(\d{4})(\d\d)(\d\d)-(\d\d)(\d\d)\d\d""").matchEntire(name)?.destructured
        ?.let { (y, mo, d, h, mi) -> "$d.$mo.$y, $h:$mi" } ?: name

private fun megabytes(s: SavedScan) = "${(s.bytes / 1e6).fmt(0)} MB"

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .then(modifier)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

@Composable
private fun Title(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.headlineMedium)

@Composable
private fun Heading(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)

@Composable
internal fun Body(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)

@Composable
internal fun Dim(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
internal fun Warning(text: String) =
    Text(text, color = Soft, style = MaterialTheme.typography.bodyLarge)
