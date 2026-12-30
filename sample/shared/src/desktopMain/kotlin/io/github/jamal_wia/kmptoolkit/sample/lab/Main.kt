package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.createLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioBackend
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.opus.OpusEncoding
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The desktop Audio Lab. `-Paudiolab.backend=AUTO|NATIVE|JAVA_SOUND` on the Gradle `run` picks the recorder backend; the live player
 * follows its own default. Rows M1/W1/L1 want `-Paudiolab.jdk=21`, where only Java Sound exists.
 */
private class DesktopLabPlatform : LabPlatform {
    private val backend: DesktopAudioBackend = DesktopAudioBackend.entries.firstOrNull {
        it.name.equals(System.getProperty("audiolab.backend"), ignoreCase = true)
    } ?: DesktopAudioBackend.AUTO

    private val directory: File = File(System.getProperty("user.home"), "AudioLab").also { it.mkdirs() }

    override val description: String =
        "${System.getProperty("os.name")} ${System.getProperty("os.version")}, JDK ${System.getProperty("java.version")}, " +
            "recorder backend $backend, pid ${ProcessHandle.current().pid()}"

    override val dataDirectory: String = directory.absolutePath

    override val files: FileAccess = createFileAccess()

    override val deviceOptions: List<String> = listOf("Whole system", "This app", "Process id")

    override fun createRecorder(managesAudioSession: Boolean): AudioRecorder = createAudioRecorder(backend = backend, encoders = listOf(OpusEncoding))

    override fun createInputs(managesAudioSession: Boolean): AudioInputs = createAudioInputs(backend, encoders = listOf(OpusEncoding))

    override fun createLivePlayer(config: LivePlaybackConfig, managesAudioSession: Boolean): LiveAudioPlayer =
        createLiveAudioPlayer(config)

    override fun createFilePlayer(managesAudioSession: Boolean): AudioPlayer? = null

    override fun deviceSources(option: Int, processId: Long?): AudioSources? = when (option) {
        0 -> AudioSources.deviceAudio(DeviceAudioScope.System)
        1 -> AudioSources.deviceAudio(DeviceAudioScope.ThisApp)
        else -> processId?.takeIf { it > 0 }?.let { AudioSources.deviceAudio(DeviceAudioScope.Process(it)) }
    }

    override fun requestPermission(onResult: (String) -> Unit) {
        onResult("desktop: the system asks on the first recording (macOS: allow the terminal or the app)")
    }

    override fun openFile(path: String): String = runCatching { Desktop.getDesktop().open(File(path)) }
        .fold({ "opened $path" }, { "cannot open $path: ${it.message}" })

    override fun exportText(text: String): String {
        val target = File(directory, "audio-lab-export-${System.currentTimeMillis()}.txt")
        target.writeText(text)
        val _ = runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
        return "written to ${target.absolutePath} and copied"
    }

    @Composable
    override fun Extras(controller: LabController) {
        Text("Backend $backend: restart with -Paudiolab.backend=... to change it.")
    }
}

public fun main() {
    val controller = LabController(DesktopLabPlatform(), CoroutineScope(SupervisorJob() + Dispatchers.Default))
    application {
        Window(onCloseRequest = ::exitApplication, title = "Audio Lab") {
            MaterialTheme {
                Surface { AudioLabScreen(controller) }
            }
        }
    }
}
