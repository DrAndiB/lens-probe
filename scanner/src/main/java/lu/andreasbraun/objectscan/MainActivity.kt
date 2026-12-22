package lu.andreasbraun.objectscan

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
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
import lu.andreasbraun.objectscan.ui.ScanApp

class MainActivity : ComponentActivity() {

    private val vm: ScanViewModel by viewModels()
    private val sound = MediaActionSound()
    private var granted by mutableStateOf(false)

    /** Android stops showing its question after two refusals. Then only the settings page helps. */
    private var blocked by mutableStateOf(false)

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        blocked = !ok && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        if (ok) vm.findLenses()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is always dark, so the clock and battery must always be light
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        sound.load(MediaActionSound.SHUTTER_CLICK)
        // While walking around, eyes are on the object: each picture can be felt and, unless switched off, heard.
        vm.onTaken = {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            if (vm.soundOn) sound.play(MediaActionSound.SHUTTER_CLICK)
        }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFFFC46B),
                    onPrimary = Color(0xFF2B1B00),
                    background = Color(0xFF101418),
                    onBackground = Color(0xFFECEAE6),
                    surface = Color(0xFF1C2024),
                    onSurface = Color(0xFFECEAE6),
                    onSurfaceVariant = Color(0xFFB2B0AA),
                    outline = Color(0xFF55524C),
                ),
            ) {
                val busy = vm.page == Page.CAPTURE || vm.making != null
                LaunchedEffect(busy) {
                    if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                ScanApp(
                    vm = vm,
                    granted = granted,
                    allowLabel = if (blocked) "Open app settings" else "Allow camera",
                    onAllow = { if (blocked) openAppSettings() else askPermission.launch(Manifest.permission.CAMERA) },
                    onShare = ::share,
                    onReport = { copy -> vm.report { text, file -> if (copy) copy(text) else share(file) } },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (granted) vm.findLenses()
    }

    override fun onStop() {
        vm.finish()
        super.onStop()
    }

    override fun onDestroy() {
        vm.onTaken = null
        sound.release()
        super.onDestroy()
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).setType(contentResolver.getType(uri) ?: "application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        startActivity(Intent.createChooser(send, "Send the scan"))
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Object Scan report", text))
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}
