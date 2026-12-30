// The iosMain metadata compilation does not take the opt-ins the build script gives the platform compilations.
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.window.ComposeUIViewController
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.createLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastAudioChannel
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastTrack
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.broadcastExtension
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.files.AppRoot
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.createAppDirectories
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.currentRoute
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.ReplayKit.RPSystemBroadcastPickerView
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController

private const val APP_GROUP: String = "group.io.github.jamal-wia.kmptoolkit.sample"

private class IosLabPlatform : LabPlatform {
    override val description: String =
        "${UIDevice.currentDevice.model}, ${UIDevice.currentDevice.systemName} ${UIDevice.currentDevice.systemVersion}"

    override val files: FileAccess = createFileAccess()

    override val dataDirectory: String =
        when (val directory = createAppDirectories(files).directory(AppRoot.Files, "audio-lab")) {
            is FileResult.Success -> directory.value
            is FileResult.Failure -> error("no app directory: ${directory.error}")
        }

    override val deviceOptions: List<String> =
        listOf("This app (tap)", "Broadcast: app audio", "Broadcast: microphone", "Broadcast: mixed")

    /** The app's own engine of row I14c: started by a button, never touched by the library. */
    private val appEngine: MutableStateFlow<AVAudioEngine?> = MutableStateFlow(null)
    private val observing: MutableStateFlow<Boolean> = MutableStateFlow(false)

    override fun createRecorder(managesAudioSession: Boolean): AudioRecorder =
        createAudioRecorder(managesAudioSession = managesAudioSession)

    override fun createInputs(managesAudioSession: Boolean): AudioInputs = createAudioInputs(managesAudioSession)

    override fun createLivePlayer(config: LivePlaybackConfig, managesAudioSession: Boolean): LiveAudioPlayer =
        createLiveAudioPlayer(config, managesAudioSession)

    override fun createFilePlayer(managesAudioSession: Boolean): AudioPlayer =
        createAudioPlayer(managesAudioSession = managesAudioSession)

    override fun deviceSources(option: Int, processId: Long?): AudioSources? {
        if (option == 0) return AudioSources.deviceAudio(DeviceAudioScope.ThisApp)
        val track: BroadcastTrack = when (option) {
            1 -> BroadcastTrack.APP_AUDIO
            2 -> BroadcastTrack.MICROPHONE
            else -> BroadcastTrack.MIXED
        }
        return AudioSources.broadcastExtension(BroadcastAudioChannel(APP_GROUP), track)
    }

    override fun requestPermission(onResult: (String) -> Unit) {
        val session: AVAudioSession = AVAudioSession.sharedInstance()
        when (session.recordPermission) {
            AVAudioSessionRecordPermissionGranted -> onResult("permission: granted")
            AVAudioSessionRecordPermissionDenied -> onResult("permission: denied (change it in Settings)")
            else -> session.requestRecordPermission { granted: Boolean -> onResult("permission granted=$granted") }
        }
    }

    override fun openFile(path: String): String = present(listOf(NSURL.fileURLWithPath(path)))

    override fun exportText(text: String): String = present(listOf(text))

    /** The WAV and FLAC files the broadcast extension wrote on its own, which no recording of this app lists. */
    private fun shareExtensionFiles(): String {
        val manager: NSFileManager = NSFileManager.defaultManager
        val folder: String = manager.containerURLForSecurityApplicationGroupIdentifier(APP_GROUP)?.path
            ?.let { "$it/${BroadcastOutputs().directoryName}" }
            ?: return "no App Group container"
        val urls: List<NSURL> = manager.contentsOfDirectoryAtPath(folder, error = null).orEmpty()
            .map { it.toString() }
            .filter { it.endsWith(".wav") || it.endsWith(".flac") }
            .map { NSURL.fileURLWithPath("$folder/$it") }
        return if (urls.isEmpty()) "the extension has written no files" else present(urls)
    }

    private fun present(items: List<Any>): String {
        var top: UIViewController = UIApplication.sharedApplication.keyWindow?.rootViewController
            ?: return "no window to present from"
        while (true) top = top.presentedViewController ?: break
        val sheet = UIActivityViewController(activityItems = items, applicationActivities = null)
        // Required on iPad, where the sheet is a popover.
        sheet.popoverPresentationController?.let {
            it.sourceView = top.view
            it.sourceRect = CGRectMake(0.0, 0.0, 1.0, 1.0)
        }
        top.presentViewController(sheet, animated = true, completion = null)
        return "share sheet shown"
    }

    @Composable
    override fun Extras(controller: LabController) {
        val settings: LabSettings by controller.settings.collectAsState()
        val engine: AVAudioEngine? by appEngine.collectAsState()
        Buttons {
            Switch("Library manages the audio session", settings.managesAudioSession) { on ->
                controller.change { it.copy(managesAudioSession = on) }
            }
            Switch("App's own AVAudioEngine (I14c)", engine != null) { on -> setAppEngine(on, controller) }
            Action("Log audio notifications (I11)") { observeNotifications(controller) }
            Action("Log route (I12)") { logRoute(controller) }
            Action("Share extension files (I23)") { controller.note(shareExtensionFiles()) }
        }
        Text("Broadcast extension (I17): tap the round button, pick Audio Lab, then record a Broadcast source.")
        UIKitView(
            factory = {
                RPSystemBroadcastPickerView(frame = CGRectMake(0.0, 0.0, 60.0, 60.0)).apply {
                    preferredExtension = "${NSBundle.mainBundle.bundleIdentifier}.broadcast"
                    showsMicrophoneButton = true
                }
            },
            modifier = Modifier.size(60.dp),
        )
    }

    private fun setAppEngine(on: Boolean, controller: LabController) {
        if (on) {
            val engine = AVAudioEngine()
            // Touching the mixer connects it to the output, which an engine needs to start.
            engine.mainMixerNode
            val running: Boolean = engine.startAndReturnError(null)
            appEngine.value = engine
            controller.note("app engine started=$running")
        } else {
            appEngine.value?.stop()
            appEngine.value = null
            controller.note("app engine stopped")
        }
    }

    private fun observeNotifications(controller: LabController) {
        if (!observing.compareAndSet(expect = false, update = true)) return
        val names = listOf(
            AVAudioSessionInterruptionNotification,
            AVAudioSessionRouteChangeNotification,
            AVAudioSessionMediaServicesWereResetNotification,
        )
        for (name in names) {
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = name,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { notification: NSNotification? ->
                controller.note("notification $name, object=${notification?.`object`}, info=${notification?.userInfo}")
            }
        }
        controller.note("observing audio session notifications")
    }

    private fun logRoute(controller: LabController) {
        val route = AVAudioSession.sharedInstance().currentRoute
        val outputs = route.outputs.map { (it as AVAudioSessionPortDescription).portType }
        val inputs = route.inputs.map { (it as AVAudioSessionPortDescription).portType }
        controller.note("route: in=$inputs out=$outputs category=${AVAudioSession.sharedInstance().category}")
    }
}

private val platform: Lazy<IosLabPlatform> = lazy { IosLabPlatform() }

private val controller: Lazy<LabController> = lazy {
    LabController(platform.value, CoroutineScope(SupervisorJob() + Dispatchers.Default))
}

private val permissionChecklist: Lazy<PermissionChecklistStore> = lazy {
    PermissionChecklistStore(
        platform.value.files,
        platform.value.dataDirectory,
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
}

/** What the SwiftUI host shows: the Audio Lab, the permission screen or the alarm screen. */
public fun MainViewController(): UIViewController = ComposeUIViewController {
    MaterialTheme {
        Surface {
            var screen: String by rememberSaveable { mutableStateOf(AUDIO_SCREEN) }
            Column(Modifier.safeDrawingPadding()) {
                Buttons {
                    listOf(AUDIO_SCREEN, PERMISSION_SCREEN, ALARM_SCREEN).forEach { name: String ->
                        Switch(name, screen == name) { screen = name }
                    }
                }
                when (screen) {
                    PERMISSION_SCREEN -> PermissionLabScreen(
                        iosPermissions,
                        platform.value,
                        permissionChecklist.value,
                    )
                    ALARM_SCREEN -> IosAlarmLabScreen()
                    else -> AudioLabScreen(controller.value)
                }
            }
        }
    }
}

private const val AUDIO_SCREEN: String = "Audio Lab"
private const val PERMISSION_SCREEN: String = "Permissions"
private const val ALARM_SCREEN: String = "Alarms"
