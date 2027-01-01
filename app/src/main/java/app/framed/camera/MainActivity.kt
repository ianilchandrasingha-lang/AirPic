package app.framed.camera

import androidx.core.content.IntentCompat
import android.net.Uri
import android.content.Intent
import androidx.activity.viewModels
import android.view.KeyEvent
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import app.framed.camera.ui.camera.CameraScreen
import app.framed.camera.ui.editor.FilmLabEditorScreen
import app.framed.camera.ui.settings.SettingsScreen
import app.framed.camera.ui.theme.FramedTheme

class MainActivity : ComponentActivity() {

    private val model: FramedViewModel by viewModels()
    private var volumeHeld = false
    private var volumeDown = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isVolume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        val shutter = model.volumeShutter
        if (!isVolume || shutter == null || model.screen.value !is FramedScreen.Camera) {
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) {
                volumeDown = true
                volumeHeld = false
            } else if (volumeDown && !volumeHeld) {
                volumeHeld = true
                shutter.hold()
            }
        } else if (event.action == KeyEvent.ACTION_UP && volumeDown) {
            volumeDown = false
            if (volumeHeld) shutter.release() else if (!event.isCanceled) shutter.click()
        }
        return true
    }

    /** "Edit in AirPic" or "Share to AirPic" from Google Photos and other apps. */
    private fun openFrom(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_EDIT -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        } ?: return
        model.importPhotoFromPicker(uri, fromAnotherApp = true)
    }

    private fun closeEditor(vm: FramedViewModel) {
        if (vm.editingForAnotherApp) finish() else vm.navigateToCamera()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )

        if (savedInstanceState == null) openFrom(intent)

        setContent {
            FramedTheme {
                val vm: FramedViewModel = viewModel()
                val screen by vm.screen.collectAsState()

                var hasCameraPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED,
                    )
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    hasCameraPermission = granted
                }

                val photoPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.PickVisualMedia(),
                ) { uri ->
                    if (uri != null) {
                        vm.importPhotoFromPicker(uri)
                    }
                }

                fun launchPhotoImport() {
                    photoPickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                }

                BackHandler(enabled = screen !is FramedScreen.Camera) {
                    when (screen) {
                        is FramedScreen.Editor -> vm.persistCurrentEditorChanges { closeEditor(vm) }
                        is FramedScreen.Settings -> vm.navigateToCamera()
                        is FramedScreen.Camera -> Unit
                    }
                }

                when (screen) {
                    is FramedScreen.Camera -> CameraScreen(
                        viewModel = vm,
                        hasCameraPermission = hasCameraPermission,
                        onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        onImportPhoto = ::launchPhotoImport,
                    )

                    is FramedScreen.Editor -> FilmLabEditorScreen(
                        viewModel = vm,
                        onBack = { closeEditor(vm) },
                    )

                    is FramedScreen.Settings -> SettingsScreen(
                        viewModel = vm,
                        onBack = { vm.navigateToCamera() },
                    )
                }
            }
        }
    }
}
