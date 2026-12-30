package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AndroidRecordFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.ReaderLoops
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.RecordFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.ThreadReaderLoops
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.androidAudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.androidEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.androidMonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.oggOpusContainers
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.CommonEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.DefaultFileSinkFactory
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates an [AudioRecorder] for Android.
 *
 * It captures through `AudioRecord` (the microphone and, with [deviceAudio], other apps' playback), writes WAV and
 * FLAC itself, AAC and Opus through `MediaCodec` (Opus from Android 10), and monitors through an `AudioTrack`. The
 * application declares and requests `RECORD_AUDIO` itself; the library declares no permission.
 *
 * @param context any `Context`; only its application context is retained.
 * @param coroutineContext where the recorder does its work. A `Job` in it is ignored.
 * @param attributionTag which part of the app uses the microphone, as the system's privacy records name it (Android 12,
 *   API 31; ignored before): a tag declared with `<attribution>` in the app's manifest, or null.
 * @throws IllegalArgumentException when [attributionTag] is blank or, from API 31, not declared in the manifest.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    context: Context,
    coroutineContext: CoroutineContext = Dispatchers.Default,
    attributionTag: String? = null,
): AudioRecorder = assembleAndroidRecorder(context, coroutineContext, attributionTag = attributionTag)

/** The production assembly; [records] and [loops] are the platform seams a test scripts. */
@OptIn(ToolkitInternalApi::class)
internal fun assembleAndroidRecorder(
    context: Context,
    coroutineContext: CoroutineContext,
    records: RecordFactory = AndroidRecordFactory(context.applicationContext),
    loops: ReaderLoops = ThreadReaderLoops,
    attributionTag: String? = null,
): AudioRecorder {
    val application: Context = context.applicationContext
    require(attributionTag == null || attributionTag.isNotBlank()) { "attributionTag must not be blank" }
    // Before API 31 the system records no attribution at all.
    require(attributionTag == null || records.sdk < 31 || records.declaresAttribution(attributionTag)) {
        "attributionTag '$attributionTag' is not declared with <attribution> in the manifest"
    }
    val ports = AndroidPorts(application, records, loops, attributionTag)
    val fileSystem = AndroidRecordingFileSystem(application)
    return DefaultAudioRecorder(
        captureClock = System::nanoTime,
        engine = ports.engine,
        encoders = ports.encoders,
        monitor = ports.monitor,
        fileSinks = DefaultFileSinkFactory(createFileAccess(), ports.encoders, fileSystem, coroutineContext),
        fileSystem = fileSystem,
        workerContext = coroutineContext,
        epochClock = EpochClock { System.currentTimeMillis() },
    )
}

/**
 * Creates the [AudioInputs] of Android. The device list is observed while somebody collects it.
 *
 * @param context any `Context`; only its application context is retained.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioInputs(context: Context): AudioInputs =
    DefaultAudioInputs(AndroidPorts(context.applicationContext).engine)

/** The platform ports of one recorder; the engine answers for the very encoders and monitor the recorder uses. */
@OptIn(ToolkitInternalApi::class)
private class AndroidPorts(
    application: Context,
    records: RecordFactory = AndroidRecordFactory(application),
    loops: ReaderLoops = ThreadReaderLoops,
    attributionTag: String? = null,
) {
    val encoders: EncoderPort = CommonEncoderPort(androidEncoderPort(oggOpusContainers))
    val monitor: MonitorPort = androidMonitorPort(application)
    val engine: AudioInputEngine = androidAudioInputEngine(application, encoders, monitor, records, loops, attributionTag)
}
