package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/**
 * Creates an [AudioRecorder] for iOS.
 *
 * **There is no capture engine yet:** every [AudioRecorder.prepare] fails with a typed error and nothing is opened
 * or written.
 *
 * @param coroutineContext where the recorder does its work. A `Job` in it is ignored.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    coroutineContext: CoroutineContext = Dispatchers.Default,
    managesAudioSession: Boolean = true,
): AudioRecorder = DefaultAudioRecorder(
    engine = UnavailableAudioInputEngine(),
    encoders = UnavailableEncoderPort,
    monitor = UnavailableMonitorPort,
    fileSinks = UnavailableFileSinks,
    fileSystem = IosRecordingFileSystem(),
    workerContext = coroutineContext,
    epochClock = EpochClock { (NSDate().timeIntervalSince1970 * MILLIS_PER_SECOND).toLong() },
)

private const val MILLIS_PER_SECOND = 1_000
