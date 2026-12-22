package lu.andreasbraun.lensprobe

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import lu.andreasbraun.lensprobe.ui.ProbeScreen

class MainActivity : ComponentActivity() {

    private val vm: ProbeViewModel by viewModels()
    private var granted by mutableStateOf(false)

    /** Android stops showing its question after two refusals. Then only the settings page helps. */
    private var blocked by mutableStateOf(false)

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        blocked = !ok && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        if (ok) vm.read()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is always dark, so the clock and battery must always be light
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF8CC8FF),
                    onPrimary = Color(0xFF00243D),
                    background = Color(0xFF101418),
                    onBackground = Color(0xFFE6EAEE),
                    surface = Color(0xFF1A2026),
                    onSurface = Color(0xFFE6EAEE),
                    onSurfaceVariant = Color(0xFFA9B4BE),
                    outline = Color(0xFF46525D),
                ),
            ) {
                val testing = vm.progress != null
                LaunchedEffect(testing) {
                    if (testing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                ProbeScreen(
                    vm = vm,
                    granted = granted,
                    onAllow = { if (blocked) openAppSettings() else askPermission.launch(Manifest.permission.CAMERA) },
                    allowLabel = if (blocked) "Open app settings" else "Allow camera",
                    onShare = ::share,
                    onCopy = ::copy,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (granted) vm.read()
    }

    /** Android takes the camera away from apps in the background, which would look like failures. */
    override fun onStop() {
        vm.stopTest()
        super.onStop()
    }

    private fun report() = reportText(vm.probe, BuildConfig.VERSION_NAME)

    private fun share() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Lens Probe report")
            .putExtra(Intent.EXTRA_TEXT, report())
        startActivity(Intent.createChooser(send, "Share report"))
    }

    private fun copy() {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Lens Probe report", report()))
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}
