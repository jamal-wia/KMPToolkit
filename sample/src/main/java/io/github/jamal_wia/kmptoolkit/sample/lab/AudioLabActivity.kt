package io.github.jamal_wia.kmptoolkit.sample.lab

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import io.github.jamal_wia.kmptoolkit.sample.ui.theme.KMPToolkitTheme
import kotlinx.coroutines.flow.MutableStateFlow

/** The Audio Lab of RELEASING.md's audio device checks. */
open class AudioLabActivity : ComponentActivity(), LabHost {

    /** The foreground service that runs in this activity's process. */
    protected open val serviceClass: Class<out LabCaptureService> get() = LabCaptureService::class.java

    private val permissionResult: MutableStateFlow<((String) -> Unit)?> = MutableStateFlow(null)

    private val permissions: ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            permissionResult.value?.invoke("permissions: $results")
        }

    private val screenCapture: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result: ActivityResult ->
            val data: Intent? = result.data
            val controller: LabController = LabHolder.get(this).second
            if (result.resultCode == RESULT_OK && data != null) {
                startForegroundServiceCompat(LabCaptureService.projectionIntent(this, serviceClass, result.resultCode, data))
            } else {
                controller.note("screen capture refused")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A lab run lasts up to 30 minutes; the screen-off rows switch it off by hand.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val (platform, controller) = LabHolder.get(this)
        platform.host.value = this
        setContent {
            KMPToolkitTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    AudioLabScreen(controller, Modifier.padding(padding))
                }
            }
        }
    }

    override fun onDestroy() {
        // Only if no newer activity took over meanwhile.
        LabHolder.get(this).first.host.compareAndSet(expect = this, update = null)
        super.onDestroy()
    }

    override fun requestPermissions(onResult: (String) -> Unit) {
        permissionResult.value = onResult
        permissions.launch(LabHolder.permissions())
    }

    override fun requestScreenCapture() {
        if (!microphoneGranted()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            LabHolder.get(this).second.note("playback capture needs Android 10 (API 29)")
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        screenCapture.launch(manager.createScreenCaptureIntent())
    }

    override fun startMicrophoneService() {
        if (!microphoneGranted()) return
        startForegroundServiceCompat(LabCaptureService.microphoneIntent(this, serviceClass))
    }

    override fun stopService() {
        stopService(Intent(this, serviceClass))
    }

    override fun openIsolatedProcess() {
        startActivity(Intent(this, IsolatedAudioLabActivity::class.java))
    }

    /** Android 14 refuses a microphone foreground service without the permission, by throwing. */
    private fun microphoneGranted(): Boolean {
        val granted: Boolean =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) LabHolder.get(this).second.note("tap Permission first")
        return granted
    }

    private fun startForegroundServiceCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
    }
}

/** The same screen in the `:capture` process of the manifest (row A15). */
class IsolatedAudioLabActivity : AudioLabActivity() {
    override val serviceClass: Class<out LabCaptureService> get() = IsolatedLabCaptureService::class.java
}
