@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCategory
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionControl
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionEvent
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.SessionSnapshot
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

/** A session that only records what the coordinator did to it. Read it from any thread. */
@OptIn(ToolkitInternalApi::class)
private class RecorderRecordingControl : AudioSessionControl {
    val calls: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
    val refuseActivate: MutableStateFlow<Boolean> = MutableStateFlow(false)

    fun count(call: String): Int = calls.value.count { it == call }

    private fun record(call: String) {
        calls.update { it + call }
    }

    override fun snapshot(): SessionSnapshot = SessionSnapshot(category = "before", mode = "before", options = 0uL)

    override fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions) {
        record("configure $category $mode")
    }

    override fun activate() {
        record("activate")
        if (refuseActivate.value) {
            throw AudioSessionRefusedException(AudioSessionRefusedException.Stage.ACTIVATE, "fake", 7L, "refused")
        }
    }

    override fun deactivate() {
        record("deactivate")
    }

    override fun restore(snapshot: SessionSnapshot) {
        record("restore")
    }

    override fun setPreferredInput(port: String?) {
        record("input $port")
    }
}

/** A coordinator that only records the needs it was asked for and how many holds were given back. */
private class NeedLog(private val refuse: Boolean = false) : AudioSessionCoordinator {
    val needs: MutableList<AudioSessionNeed> = mutableListOf()
    var released: Int = 0

    override val events: Flow<AudioSessionEvent> = emptyFlow()

    override fun acquire(need: AudioSessionNeed): AudioSessionHold {
        if (refuse) {
            throw AudioSessionRefusedException(AudioSessionRefusedException.Stage.ACTIVATE, "fake", 7L, "refused")
        }
        needs.add(need)
        return object : AudioSessionHold {
            override fun release() {
                released++
            }

            override fun reactivate() = Unit

            override fun setPreferredInput(port: String?) = Unit
        }
    }
}

/** How [AvAudioRecorderEngine] holds the shared audio session, or leaves it to the app. */
class AvAudioRecorderEngineAudioSessionTest {

    // The simulator host has no microphone, so preparing may or may not get as far as writing the file.
    // timing-hygiene-ignore: TH4 create makes the test's own uniquely named directory and deletes it after the test
    private val directory: String = NSTemporaryDirectory() + "kmptoolkit-recorder-session-" + NSUUID().UUIDString

    @BeforeTest
    fun createDirectory() {
        check(NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null))
    }

    @AfterTest
    fun deleteDirectory() {
        NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
    }

    private fun outputPath(): String = "$directory/take.m4a"

    private suspend fun AvAudioRecorderEngine.tryPrepare(): Throwable? =
        runCatching { prepare(outputPath(), AudioRecorderConfig(), null) }.exceptionOrNull()

    @Test
    fun aPrepareTakesAnInputHoldAndReleaseGivesItBackOnce() = runTest {
        val log = NeedLog()
        val engine = AvAudioRecorderEngine(audioSession = log)

        engine.tryPrepare()
        engine.release()
        engine.release()

        assertEquals(listOf(true), log.needs.map { it.input })
        assertEquals(listOf(AudioSessionMode.DEFAULT), log.needs.map { it.mode })
        assertEquals(1, log.released)
    }

    @Test
    fun aRefusedHoldFailsPrepareAndNothingIsGivenBack() = runTest {
        val log = NeedLog(refuse = true)
        val engine = AvAudioRecorderEngine(audioSession = log)

        assertFailsWith<AudioSessionRefusedException> { engine.prepare(outputPath(), AudioRecorderConfig(), null) }
        engine.release()

        assertEquals(0, log.released)
    }

    @Test
    fun aSecondRecorderIsRefusedAndTheFirstKeepsItsHold() = runTest {
        val control = RecorderRecordingControl()
        val coordinator: AudioSessionCoordinator = newAudioSessionCoordinator(control, NSNotificationCenter())
        val first: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "first"),
        )
        val engine = AvAudioRecorderEngine(audioSession = coordinator)

        assertFailsWith<AudioSessionRefusedException> { engine.prepare(outputPath(), AudioRecorderConfig(), null) }
        engine.release()

        assertEquals(0, control.count("deactivate"))
        assertEquals(0, control.count("restore"))
        first.release()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun anAppSessionThatCannotRecordFailsPrepareNamingTheCategory() = runTest {
        val engine = AvAudioRecorderEngine(audioSession = null, sessionCategory = { AVAudioSessionCategoryPlayback })

        val failure: IllegalStateException = assertFailsWith {
            engine.prepare(outputPath(), AudioRecorderConfig(), null)
        }

        assertContains(failure.message.orEmpty(), checkNotNull(AVAudioSessionCategoryPlayback))
    }

    @Test
    fun anAppSessionThatCanRecordPassesTheCheck() = runTest {
        for (category: String? in listOf(AVAudioSessionCategoryPlayAndRecord, AVAudioSessionCategoryRecord)) {
            val engine = AvAudioRecorderEngine(audioSession = null, sessionCategory = { category })

            val failure: Throwable? = engine.tryPrepare()
            engine.release()

            assertFalse(failure?.message.orEmpty().contains("audio session"), "$category was refused: $failure")
        }
    }
}
