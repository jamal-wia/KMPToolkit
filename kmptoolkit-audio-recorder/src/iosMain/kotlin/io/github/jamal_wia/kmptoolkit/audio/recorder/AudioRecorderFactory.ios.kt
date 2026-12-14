package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AppAudioCapture
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AvEngineCapture
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AvEngineMonitor
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.BroadcastRingReader
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.IosSystemEncoders
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.IosDeviceAudioEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PlatformIosCapture
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PlatformIosMonitor
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PlatformPlayerAudio
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.ReportingInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.CombinedInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.CommonEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.DefaultFileSinkFactory
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioEngine
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioSession
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/**
 * Creates an [AudioRecorder] for iOS.
 *
 * It captures the microphone through the shared `AVAudioEngine`, device audio from what the app itself plays or from a
 * broadcast extension ([broadcastExtension]), writes WAV and FLAC itself and AAC and Opus through the system, and monitors the
 * microphone into the headphones. The application declares `NSMicrophoneUsageDescription` and asks for the permission
 * itself.
 *
 * Only one recorder of the process can hold the microphone.
 *
 * @param coroutineContext where the recorder does its work. A `Job` in it is ignored.
 * @param managesAudioSession `true` (the default): the suite holds the shared `AVAudioSession` while it is needed, through
 *   the coordinator its players share. `false`: the app owns the session; it is never configured, activated or
 *   deactivated, its category must allow recording, and only [InputSelection.SystemDefault] can be chosen.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    coroutineContext: CoroutineContext = Dispatchers.Default,
    managesAudioSession: Boolean = true,
): AudioRecorder {
    val ports = IosPorts(managesAudioSession)
    val fileSystem = IosRecordingFileSystem()
    return DefaultAudioRecorder(
        captureClock = ::uptimeNanos,
        engine = ports.engine,
        encoders = ports.encoders,
        monitor = ports.monitor,
        fileSinks = DefaultFileSinkFactory(createFileAccess(), ports.encoders, fileSystem, coroutineContext),
        fileSystem = fileSystem,
        workerContext = coroutineContext,
        epochClock = EpochClock { (NSDate().timeIntervalSince1970 * MILLIS_PER_SECOND).toLong() },
    )
}

/**
 * Creates the [AudioInputs] of iOS. Inputs a Bluetooth headset offers are listed only while the session allows them.
 *
 * @param managesAudioSession as for [createAudioRecorder].
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioInputs(managesAudioSession: Boolean = true): AudioInputs {
    val ports = IosPorts(managesAudioSession)
    return DefaultAudioInputs(ports.engine, ports.microphone::showSystemMicrophoneModePicker)
}

/** The platform ports of one recorder. */
@OptIn(ToolkitInternalApi::class)
private class IosPorts(managesAudioSession: Boolean) {
    val encoders: EncoderPort = CommonEncoderPort(IosSystemEncoders)
    val monitor: MonitorPort =
        AvEngineMonitor(SharedAudioSession, SharedAudioEngine, PlatformIosMonitor, managesAudioSession)
    val microphone: AvEngineCapture =
        AvEngineCapture(SharedAudioSession, SharedAudioEngine, PlatformIosCapture, managesAudioSession)
    val engine: AudioInputEngine = ReportingInputEngine(
        CombinedInputEngine(
            microphone = microphone,
            device = IosDeviceAudioEngine(
                appAudio = AppAudioCapture(
                    SharedAudioSession,
                    SharedAudioEngine,
                    PlatformIosCapture,
                    PlatformPlayerAudio,
                    managesAudioSession,
                ),
                broadcast = BroadcastRingReader(::appGroupDirectory),
            ),
        ),
        encoders,
        monitor,
    )
}

private const val MILLIS_PER_SECOND = 1_000
