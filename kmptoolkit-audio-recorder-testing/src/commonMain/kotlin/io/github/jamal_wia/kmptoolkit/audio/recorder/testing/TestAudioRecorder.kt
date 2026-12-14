@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/**
 * The real recorder over a scripted [input]: states, chunks, positions, events and files behave as on a device, and
 * nothing happens unless the test calls [ScriptedAudioInput.play]. Use it where [FakeAudioRecorder], which imitates
 * only the states, is not enough.
 *
 * Pass the dispatcher and time source of the test, for `runTest` `StandardTestDispatcher(testScheduler)` and
 * `testTimeSource`, so that nothing depends on timing. Only FLAC can be encoded; there is no monitoring.
 *
 * @param files where recordings are written; keep a reference to read them back.
 * @since 8.0.0
 */
public fun createTestAudioRecorder(
    input: ScriptedAudioInput,
    timeSource: TimeSource,
    coroutineContext: CoroutineContext,
    files: FileAccess = FakeFileAccess(),
): AudioRecorder = createAudioRecorder(input, files, coroutineContext, timeSource)
