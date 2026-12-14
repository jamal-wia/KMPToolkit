package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates an [AudioRecorder] for Android.
 *
 * **There is no capture engine yet:** every [AudioRecorder.prepare] fails with a typed error and nothing is opened
 * or written.
 *
 * @param context any `Context`; only its application context is retained.
 * @param coroutineContext where the recorder does its work. A `Job` in it is ignored.
 * @since 8.0.0
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioRecorder(
    context: Context,
    coroutineContext: CoroutineContext = Dispatchers.Default,
): AudioRecorder = DefaultAudioRecorder(
    engine = UnavailableAudioInputEngine(),
    encoders = UnavailableEncoderPort,
    monitor = UnavailableMonitorPort,
    fileSinks = UnavailableFileSinks,
    fileSystem = AndroidRecordingFileSystem(context.applicationContext),
    workerContext = coroutineContext,
    epochClock = EpochClock { System.currentTimeMillis() },
)
