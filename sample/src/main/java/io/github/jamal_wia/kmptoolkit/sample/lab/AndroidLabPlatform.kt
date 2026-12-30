package io.github.jamal_wia.kmptoolkit.sample.lab

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.FileProvider
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.createLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.deviceAudio
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

/** What only an activity can do: the system dialogs. The visible [AudioLabActivity] is the host. */
internal interface LabHost {
    fun requestPermissions(onResult: (String) -> Unit)

    fun requestScreenCapture()

    fun startMicrophoneService()

    fun stopService()

    fun openIsolatedProcess()
}

/** The Android side of the Audio Lab. One per process, so that a recreated activity keeps the recording (row A15). */
internal class AndroidLabPlatform(private val application: Application) : LabPlatform {

    val host: MutableStateFlow<LabHost?> = MutableStateFlow(null)

    private val directory: File = File(application.filesDir, "audio-lab").also { it.mkdirs() }

    override val description: String =
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
            "process ${processName()}"

    override val dataDirectory: String = directory.absolutePath

    override val files: FileAccess = createFileAccess()

    override val deviceOptions: List<String> = listOf("Media projection (screen capture consent)")

    override fun createRecorder(managesAudioSession: Boolean): AudioRecorder = createAudioRecorder(application, attributionTag = "audioLab")

    override fun createInputs(managesAudioSession: Boolean): AudioInputs = createAudioInputs(application)

    override fun createLivePlayer(config: LivePlaybackConfig, managesAudioSession: Boolean): LiveAudioPlayer =
        createLiveAudioPlayer(application, config)

    override fun createFilePlayer(managesAudioSession: Boolean): AudioPlayer = createAudioPlayer(application)

    override fun deviceSources(option: Int, processId: Long?): AudioSources? =
        LabProjection.current.value?.let { AudioSources.deviceAudio(it) }

    override fun requestPermission(onResult: (String) -> Unit) {
        host.value?.requestPermissions(onResult) ?: onResult("no visible activity to ask from")
    }

    override fun openFile(path: String): String = runCatching {
        val uri = FileProvider.getUriForFile(application, "${application.packageName}.files", File(path))
        // VIEW, not SEND: row A2 is about the system player.
        val view: Intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeType(path))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        application.startActivity(Intent.createChooser(view, path).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        "opened $path"
    }.getOrElse { "cannot open $path: ${it.message}" }

    override fun exportText(text: String): String {
        val clipboard = application.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Audio Lab", text))
        val send: Intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        application.startActivity(Intent.createChooser(send, "Audio Lab").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "copied to the clipboard and shared"
    }

    @Composable
    override fun Extras(controller: LabController) {
        val projection by LabProjection.current.collectAsState()
        Buttons {
            Action("Allow screen capture") { host.value?.requestScreenCapture() }
            Action("Foreground service (mic)") { host.value?.startMicrophoneService() }
            Action("Stop service and capture") { host.value?.stopService() }
            Action("Open in a separate process (A15)") { host.value?.openIsolatedProcess() }
        }
        Text(if (projection == null) "Screen capture: not granted" else "Screen capture: granted")
    }

    private fun mimeType(path: String): String = when (path.substringAfterLast('.')) {
        "wav" -> "audio/wav"
        "m4a", "aac" -> "audio/mp4"
        "flac" -> "audio/flac"
        "opus", "ogg" -> "audio/ogg"
        else -> "*/*"
    }

    private fun processName(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName() else "main"
}

/** The one controller of this process. Touched from the main thread only. */
internal object LabHolder {
    private val instance: MutableStateFlow<Pair<AndroidLabPlatform, LabController>?> = MutableStateFlow(null)

    fun get(context: Context): Pair<AndroidLabPlatform, LabController> = instance.value ?: run {
        val platform = AndroidLabPlatform(context.applicationContext as Application)
        val controller = LabController(platform, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        (platform to controller).also { instance.value = it }
    }

    /** The permissions the lab asks for, by API level. */
    fun permissions(): Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()
}
