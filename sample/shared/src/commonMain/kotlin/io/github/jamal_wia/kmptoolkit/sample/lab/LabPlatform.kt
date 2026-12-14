package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.runtime.Composable
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.files.FileAccess

/** What the Audio Lab needs from the platform it runs on. Each host (Android, iOS, desktop) implements it once. */
public interface LabPlatform {
    /** Shown in the header and in the exported checklist. */
    public val description: String

    /** A writable app-private directory: the checklist results and the exported report live there. */
    public val dataDirectory: String

    public val files: FileAccess

    /** The device-audio choices this platform offers, by label. Empty when it offers none. */
    public val deviceOptions: List<String>

    public fun createRecorder(managesAudioSession: Boolean): AudioRecorder

    public fun createInputs(managesAudioSession: Boolean): AudioInputs

    public fun createLivePlayer(config: LivePlaybackConfig, managesAudioSession: Boolean): LiveAudioPlayer

    /** A file player, or null where the sample has none (desktop, where the engines are optional artifacts). */
    public fun createFilePlayer(managesAudioSession: Boolean): AudioPlayer?

    /**
     * The device-audio source of [deviceOptions]`[option]`, or null when it is not available yet (Android before the
     * screen-capture consent).
     */
    public fun deviceSources(option: Int, processId: Long?): AudioSources?

    /** Asks for the microphone permission; [onResult] receives a line for the log. */
    public fun requestPermission(onResult: (String) -> Unit)

    /** Hands a recorded file to the system to play or share; returns a line for the log. */
    public fun openFile(path: String): String

    /** Copies or shares [text] out of the app; returns a line for the log. */
    public fun exportText(text: String): String

    /** The platform's own buttons: screen-capture consent, broadcast picker, session switches and the like. */
    @Composable
    public fun Extras(controller: LabController)
}
