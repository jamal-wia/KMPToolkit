package io.github.jamal_wia.kmptoolkit.sample.lab

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.BluetoothCallMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioProcessor
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.FileOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessorOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.RateConversion
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.SplitPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartTrigger
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.files.Durability
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public enum class SourceMode(public val label: String) {
    MICROPHONE("Microphone"),
    DEVICE("Device audio"),
    COMBINED_SEPARATE("Both, separate"),
    COMBINED_MIXED("Both, mixed"),
}

public enum class InputChoice(public val label: String) {
    SYSTEM("System default"),
    BUILT_IN("Built-in"),
    WIRED("Prefer wired"),
    BLUETOOTH("Bluetooth headset"),
    CONNECTED_HEADSET("Connected headset"),
    BUILT_IN_WITH_BLUETOOTH_OUTPUT("Built-in mic, BT output"),
    DEVICE("Picked device"),
}

/** The priority of [InputChoice.CONNECTED_HEADSET]; the phone's microphone is always the last resort. */
public enum class HeadsetOrder(public val label: String, public val priority: List<HeadsetKind>) {
    DEFAULT("Wired, USB, Bluetooth", listOf(HeadsetKind.WIRED, HeadsetKind.USB, HeadsetKind.BLUETOOTH)),
    BLUETOOTH_FIRST("Bluetooth, wired, USB", listOf(HeadsetKind.BLUETOOTH, HeadsetKind.WIRED, HeadsetKind.USB)),
    NO_BLUETOOTH("Wired, USB (no Bluetooth)", listOf(HeadsetKind.WIRED, HeadsetKind.USB)),
}

/** The request form of the screen. Text fields stay text until [toRequest], so a half-typed number is not an error. */
public data class LabSettings(
    public val sampleRate: Int = 16_000,
    public val channels: Int = 1,
    public val sampleFormat: SampleFormat = SampleFormat.INT16,
    public val allowResampler: Boolean = false,
    public val chunkMillis: String = "100",
    public val source: SourceMode = SourceMode.MICROPHONE,
    public val deviceOption: Int = 0,
    public val processId: String = "",
    public val input: InputChoice = InputChoice.SYSTEM,
    public val pickedDevice: String = "",
    public val preferHighQuality: Boolean = true,
    public val stayWithHeadset: Boolean = false,
    public val avoidCallMode: Boolean = false,
    public val inputSignal: InputSignal = InputSignal.AUTO,
    public val silencedGraceMillis: String = "400",
    public val headsetOrder: HeadsetOrder = HeadsetOrder.DEFAULT,
    public val noiseSuppression: Boolean = false,
    public val echoCancellation: Boolean = false,
    public val gainControl: Boolean = false,
    public val voiceIsolation: Boolean = false,
    public val stream: Boolean = true,
    public val wav: Boolean = true,
    public val aac: Boolean = false,
    public val flac: Boolean = false,
    public val opus: Boolean = false,
    public val processor: Boolean = false,
    public val syncedWav: Boolean = false,
    public val continueAfterInterruption: Boolean = false,
    public val stopOnDeviceLoss: Boolean = false,
    public val keepInputOnPause: Boolean = false,
    public val preRollSeconds: String = "0",
    public val startOnSound: Boolean = false,
    public val triggerDbfs: String = "-40",
    public val splitSeconds: String = "",
    public val splitKilobytes: String = "",
    public val monitoring: Boolean = false,
    public val monitorNeedsHeadphones: Boolean = true,
    public val managesAudioSession: Boolean = true,
    /** The built-in output of the playback policy, or null for a request without one. */
    public val builtInOutput: BuiltInOutput? = null,
    /** What other apps' audio does; part of the playback policy, so unused while [builtInOutput] is null. */
    public val otherApps: OtherAppsAudio = OtherAppsAudio.MIX,
    public val privacySensitive: Boolean = false,
    public val noSystemAlerts: Boolean = false,
) {
    private fun callMode(): BluetoothCallMode =
        if (avoidCallMode) BluetoothCallMode.AVOID else BluetoothCallMode.HOLD

    /** The microphone selection the form describes. */
    public fun inputSelection(): InputSelection = when (input) {
        InputChoice.SYSTEM -> InputSelection.SystemDefault
        InputChoice.BUILT_IN -> InputSelection.BuiltIn
        InputChoice.WIRED -> InputSelection.PreferWired
        InputChoice.BLUETOOTH -> InputSelection.BluetoothHeadset(preferHighQuality, callMode())
        InputChoice.CONNECTED_HEADSET -> InputSelection.ConnectedHeadset(
            headsetOrder.priority,
            preferHighQuality,
            if (stayWithHeadset) HeadsetSwitching.STAY_WITH_CURRENT else HeadsetSwitching.TO_PREFERRED,
            callMode(),
        )
        InputChoice.BUILT_IN_WITH_BLUETOOTH_OUTPUT -> InputSelection.BuiltInWithBluetoothOutput
        InputChoice.DEVICE -> {
            require(pickedDevice.isNotBlank()) { "pick a device in the device list first" }
            InputSelection.Device(AudioDeviceId(pickedDevice))
        }
    }

    /**
     * The request the form describes. [device] is the platform's device-audio source, needed by every [source] but
     * the plain microphone; [processor] receives the chunks when the custom processor output is switched on.
     *
     * @throws IllegalArgumentException when a field cannot make a valid request; the message says which.
     */
    public fun toRequest(device: AudioSources?, processor: AudioProcessor): RecordingRequest {
        val sources: AudioSources = when (source) {
            SourceMode.MICROPHONE -> AudioSources.microphone(inputSelection())
            SourceMode.DEVICE -> requireDevice(device)
            SourceMode.COMBINED_SEPARATE, SourceMode.COMBINED_MIXED -> AudioSources.combined(
                microphone = AudioSources.microphone(inputSelection()),
                deviceAudio = requireDevice(device),
                layout = if (source == SourceMode.COMBINED_SEPARATE) {
                    io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout.Separate
                } else {
                    io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout.Mixed()
                },
            )
        }
        val files: List<FileOutput> = buildList {
            if (wav) add(WavOutput(durability = if (syncedWav) Durability.Synced else Durability.Buffered))
            if (aac) add(EncodedOutput(OutputId("aac"), Codec.Aac()))
            if (flac) add(EncodedOutput(OutputId("flac"), Codec.Flac()))
            if (opus) add(EncodedOutput(OutputId("opus"), Codec.Opus()))
        }
        val maxSeconds: Int? = optionalNumber("split seconds", splitSeconds)
        val maxKilobytes: Int? = optionalNumber("split KB", splitKilobytes)
        return RecordingRequest(
            outputs = RecordingOutputs(
                stream = if (stream) StreamOutput() else null,
                files = files,
                processors = if (this.processor) {
                    listOf(ProcessorOutput(OutputId("processor"), processor))
                } else {
                    emptyList()
                },
            ),
            sources = sources,
            format = CaptureFormat(
                sampleRate = sampleRate,
                channelCount = channels,
                sampleFormat = sampleFormat,
                rateConversion = if (allowResampler) {
                    RateConversion.ALLOW_LIBRARY_RESAMPLER
                } else {
                    RateConversion.PLATFORM_ONLY
                },
                chunkDuration = number("chunk ms", chunkMillis).milliseconds,
            ),
            processing = ProcessingRequest(
                noiseSuppression = toggle(noiseSuppression),
                echoCancellation = toggle(echoCancellation),
                gainControl = toggle(gainControl),
                voiceIsolation = toggle(voiceIsolation),
            ),
            interruption = if (continueAfterInterruption) InterruptionPolicy.CONTINUE else InterruptionPolicy.STOP,
            deviceLoss = if (stopOnDeviceLoss) DeviceLossPolicy.STOP else DeviceLossPolicy.FOLLOW_SYSTEM,
            pause = if (keepInputOnPause) PauseBehavior.KEEP_INPUT else PauseBehavior.RELEASE_INPUT,
            preRoll = number("pre-roll seconds", preRollSeconds).seconds,
            trigger = if (startOnSound) {
                StartTrigger.OnSound(thresholdDbfs = number("trigger dBFS", triggerDbfs).toFloat())
            } else {
                StartTrigger.Immediate
            },
            split = if (maxSeconds == null && maxKilobytes == null) {
                null
            } else {
                SplitPolicy(maxDuration = maxSeconds?.seconds, maxBytes = maxKilobytes?.let { it * 1024L })
            },
            monitoring = if (monitoring) Monitoring(requireHeadphones = monitorNeedsHeadphones) else null,
            playback = builtInOutput?.let { PlaybackPolicy(builtInOutput = it, otherApps = otherApps) },
            privacySensitive = privacySensitive,
            preferNoSystemAlertInterruptions = noSystemAlerts,
            inputSignal = inputSignal,
            silencedGrace = number("silence grace ms", silencedGraceMillis).milliseconds,
        )
    }

    private fun requireDevice(device: AudioSources?): AudioSources = requireNotNull(device) {
        "device audio is not available: see the platform buttons (Android: ask for screen capture first)"
    }

    private fun toggle(on: Boolean): Toggle = if (on) Toggle.ON else Toggle.OFF

    private fun number(name: String, text: String): Int =
        requireNotNull(text.trim().toIntOrNull()) { "$name must be a whole number, was '$text'" }

    private fun optionalNumber(name: String, text: String): Int? =
        if (text.isBlank()) null else number(name, text)
}
