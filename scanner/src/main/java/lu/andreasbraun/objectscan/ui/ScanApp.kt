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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.unit.dp
import lu.andreasbraun.lensprobe.fmt
import lu.andreasbraun.objectscan.LensSetup
import lu.andreasbraun.objectscan.Page
import lu.andreasbraun.objectscan.SavedScan
import lu.andreasbraun.objectscan.ScanViewModel

@Composable
fun ScanApp(vm: ScanViewModel, granted: Boolean, allowLabel: String, onAllow: () -> Unit, onShare: (Uri) -> Unit) {
    BackHandler(enabled = vm.page != Page.HOME) { if (vm.page == Page.CAPTURE) vm.finish() else vm.home() }
    val scan = vm.current
    when {
        vm.page == Page.CAPTURE -> CaptureScreen(vm)
        vm.page == Page.SCAN && scan != null -> ScanScreen(vm, scan, onShare)
        else -> HomeScreen(vm, granted, allowLabel, onAllow)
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
private fun HomeScreen(vm: ScanViewModel, granted: Boolean, allowLabel: String, onAllow: () -> Unit) = Screen {
    Title("Object Scan")
    vm.message?.let { Warning(it) }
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
                if (setups.size > 1) setups.forEachIndexed { i, s -> LensChoice(s, i == 0, vm.chosen == i) { vm.chosen = i } }
                Button(onClick = { vm.startCapture() }) { Text("New scan") }
            }
        }
    }
    if (vm.scans.isNotEmpty()) {
        Heading("Saved scans")
        vm.scans.forEach { s ->
            Panel(Modifier.clickable { vm.openScan(s) }) {
                Body(readable(s.name))
                Dim("${s.pictures} views, ${megabytes(s)}")
            }
        }
    }
}

@Composable
private fun LensChoice(s: LensSetup, first: Boolean, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(end = 12.dp))
        Column {
            Body(s.detail.name)
            Dim(if (first) "For most objects. Start with this one." else "Finer detail on small objects, from further away.")
        }
    }
}

@Composable
private fun ScanScreen(vm: ScanViewModel, s: SavedScan, onShare: (Uri) -> Unit) = Screen {
    var asking by remember { mutableStateOf(false) }
    Title(readable(s.name))
    Dim("${s.pictures} views, ${megabytes(s)}")
    vm.message?.let { Warning(it) }
    Panel {
        val progress = vm.exporting
        if (progress != null) {
            Body("Packing the scan")
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        } else {
            Body("Export packs the scan into ${s.name}.zip in Downloads/ObjectScan and opens the share menu. Choose a folder that also exists on your PC, such as OneDrive.")
            Button(onClick = { vm.export(s, onShare) }) { Text("Export and share") }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { vm.home() }) { Text("Back") }
        OutlinedButton(onClick = { asking = true }, enabled = vm.exporting == null) { Text("Delete scan") }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Delete this scan?") },
            text = { Text("The ${s.pictures} views are removed from the app. A ZIP that you exported stays where it is.") },
            confirmButton = { TextButton(onClick = { asking = false; vm.delete(s) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Keep") } },
        )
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
