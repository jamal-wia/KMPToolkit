@file:OptIn(ExperimentalForeignApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.SystemMicrophoneMode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioGraph
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioInputNode
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionDataSourceDescription
import platform.AVFAudio.AVAudioSessionPolarPatternStereo
import platform.AVFAudio.AVAudioStereoOrientationPortrait
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortBuiltInMic
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadsetMic
import platform.AVFAudio.AVAudioSessionPortLineIn
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioSessionRecordPermissionUndetermined
import platform.AVFAudio.AVAudioTime
import platform.AVFAudio.availableInputs
import platform.AVFAudio.currentRoute
import platform.AVFAudio.inputAvailable
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureMicrophoneModeStandard
import platform.AVFoundation.AVCaptureMicrophoneModeVoiceIsolation
import platform.AVFoundation.AVCaptureMicrophoneModeWideSpectrum
import platform.AVFoundation.activeMicrophoneMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import platform.AVFoundation.AVCaptureSystemUserInterfaceMicrophoneModes
import platform.AVFoundation.showSystemUserInterface
import platform.Foundation.NSProcessInfo

private const val TAP_FRAMES: UInt = 1024u

/** The system's microphone modes exist from iOS 15. */
private const val MICROPHONE_MODE_IOS: Long = 15

internal object PlatformIosCapture : IosCapturePlatform, IosMixerTapPlatform {

    override fun installMixerTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap {
        val av: AVAudioEngine = engine.engine ?: throw AudioEngineException("The audio engine is gone.")
        val mixer = av.mainMixerNode
        val format = mixer.outputFormatForBus(0u)
        val rate: Int = format.sampleRate.toInt()
        val channels: Int = format.channelCount.toInt()
        if (rate <= 0 || channels <= 0) throw AudioEngineException("The mixer has no usable format.")
        val converter = PcmConverter(format, sampleRate)
        val delivery = TapDelivery(sampleRate, converter.channelCount, rate, onBlock)
        AudioGraph.installTap(mixer, TAP_FRAMES, format = null) { buffer, time ->
            if (buffer == null) return@installTap
            delivery.deliver(buffer.frameLength.toInt(), hostNanos(time)) { converter.convert(buffer) }
        }
        return object : InputTap {
            private var removed = false
            override val deviceSampleRate: Int = rate
            override val deviceChannelCount: Int = channels
            override fun remove() {
                if (removed) return
                removed = true
                val _ = runCatching { AudioGraph.removeTap(mixer) }
            }
        }
    }

    private val session: AVAudioSession get() = AVAudioSession.sharedInstance()

    override fun permission(): PermissionState = when (session.recordPermission) {
        AVAudioSessionRecordPermissionGranted -> PermissionState.GRANTED
        AVAudioSessionRecordPermissionDenied -> PermissionState.DENIED
        AVAudioSessionRecordPermissionUndetermined -> PermissionState.NOT_DETERMINED
        else -> PermissionState.UNKNOWN
    }

    override fun inputs(): List<AudioDeviceInfo> =
        session.availableInputs.orEmpty().map { info(it as AVAudioSessionPortDescription) }

    override fun currentInput(): AudioDeviceInfo? =
        session.currentRoute.inputs.firstOrNull()?.let { info(it as AVAudioSessionPortDescription) }

    override fun currentOutput(): AudioOutputKind? =
        session.currentRoute.outputs.firstOrNull()?.let { iosOutputKind((it as AVAudioSessionPortDescription).portType) }

    override fun categoryAllowsRecording(): Boolean =
        session.category == AVAudioSessionCategoryPlayAndRecord || session.category == AVAudioSessionCategoryRecord

    override fun microphoneMode(): SystemMicrophoneMode? {
        if (majorVersion() < MICROPHONE_MODE_IOS) return null
        return when (AVCaptureDevice.activeMicrophoneMode) {
            AVCaptureMicrophoneModeStandard -> SystemMicrophoneMode.STANDARD
            AVCaptureMicrophoneModeVoiceIsolation -> SystemMicrophoneMode.VOICE_ISOLATION
            AVCaptureMicrophoneModeWideSpectrum -> SystemMicrophoneMode.WIDE_SPECTRUM
            else -> SystemMicrophoneMode.UNKNOWN
        }
    }

    override fun gainControlActive(engine: AudioEngineInstance): Boolean =
        engine.engine?.inputNode?.voiceProcessingAGCEnabled == true

    override fun showMicrophoneModePicker(): Support {
        if (majorVersion() < MICROPHONE_MODE_IOS) {
            return Support.No(Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, MICROPHONE_MODE_IOS.toString()))
        }
        AVCaptureDevice.showSystemUserInterface(AVCaptureSystemUserInterfaceMicrophoneModes)
        return Support.Supported
    }

    override fun setDucking(engine: AudioEngineInstance, strong: Boolean) {
        val av: AVAudioEngine = engine.engine ?: return
        AudioGraph.setVoiceProcessingDucking(av.inputNode, strong)
    }

    private var stereo: StereoChange? = null
    private var channels: ChannelChange? = null

    override fun preferInputChannels(count: Int) {
        val change: ChannelChange = channels ?: ChannelChange(SessionChannelPreferences(session)).also { channels = it }
        change.prefer(count, beyondMaximum = stereo != null)
    }

    override fun resetInputChannels() {
        channels?.undo()
        channels = null
    }

    override fun requestStereo(port: AudioDeviceId): Boolean {
        val input: AVAudioSessionPortDescription = session.availableInputs.orEmpty()
            .filterIsInstance<AVAudioSessionPortDescription>()
            .firstOrNull { it.UID == port.value } ?: return false
        val source: AVAudioSessionDataSourceDescription = input.dataSources.orEmpty()
            .filterIsInstance<AVAudioSessionDataSourceDescription>()
            .firstOrNull { AVAudioSessionPolarPatternStereo in it.supportedPolarPatterns.orEmpty() }
            ?: return false
        // A request that is still in force keeps the values from before it.
        val change: StereoChange = stereo ?: StereoChange(SessionStereoPreferences(session, input, source))
        val applied: Boolean = change.apply(
            stereoPattern = AVAudioSessionPolarPatternStereo,
            source = source,
            portrait = AVAudioStereoOrientationPortrait,
        )
        if (applied) stereo = change
        return applied
    }

    override fun resetStereo() {
        stereo?.undo()
        stereo = null
    }

    private fun majorVersion(): Long =
        NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion }

    override fun installTap(
        engine: AudioEngineInstance,
        sampleRate: Int,
        onBlock: (CaptureBlock) -> Unit,
    ): InputTap {
        val input: AVAudioInputNode = inputNode(engine)
        val format = input.outputFormatForBus(0u)
        val rate: Int = format.sampleRate.toInt()
        val channels: Int = format.channelCount.toInt()
        // A tap on a bus without a usable format raises; refused here so that the reason is readable.
        if (rate <= 0 || channels <= 0 || !session.inputAvailable) {
            throw AudioEngineException("The device has no usable audio input.")
        }
        val converter = PcmConverter(format, sampleRate)
        val delivery = TapDelivery(sampleRate, converter.channelCount, rate, onBlock)
        // Format nil: the tap takes the bus's own format, whatever it is by now.
        AudioGraph.installTap(input, TAP_FRAMES, format = null) { buffer, time ->
            if (buffer == null) return@installTap
            delivery.deliver(buffer.frameLength.toInt(), hostNanos(time)) { converter.convert(buffer) }
        }
        return object : InputTap {
            private var removed = false
            override val deviceSampleRate: Int = rate
            override val deviceChannelCount: Int = channels
            override fun remove() {
                if (removed) return
                removed = true
                val _ = runCatching { AudioGraph.removeTap(input) }
            }
        }
    }

    override fun voiceProcessingActive(engine: AudioEngineInstance): Boolean =
        engine.engine?.inputNode?.voiceProcessingEnabled == true

    override fun setGainControl(engine: AudioEngineInstance, enabled: Boolean) {
        engine.engine?.inputNode?.voiceProcessingAGCEnabled = enabled
    }

    private fun inputNode(engine: AudioEngineInstance): AVAudioInputNode {
        val av: AVAudioEngine = engine.engine ?: throw AudioEngineException("The audio engine is gone.")
        return av.inputNode
    }

    private fun hostNanos(time: AVAudioTime?): Long? =
        time?.takeIf { it.hostTimeValid }?.let { (AVAudioTime.secondsForHostTime(it.hostTime) * 1e9).toLong() }

    private fun info(port: AVAudioSessionPortDescription): AudioDeviceInfo = AudioDeviceInfo(
        id = AudioDeviceId(port.UID),
        kind = when (port.portType) {
            AVAudioSessionPortBuiltInMic -> InputKind.BUILT_IN
            AVAudioSessionPortHeadsetMic -> InputKind.WIRED_HEADSET
            AVAudioSessionPortUSBAudio -> InputKind.USB
            AVAudioSessionPortBluetoothHFP -> InputKind.BLUETOOTH_SCO
            AVAudioSessionPortBluetoothLE -> InputKind.BLUETOOTH_LE
            AVAudioSessionPortLineIn -> InputKind.LINE_IN
            else -> InputKind.OTHER
        },
        name = port.portName,
        isInput = true,
        isOutput = false,
        sampleRates = emptyList(),
        maxChannelCount = port.channels?.size,
    )
}
