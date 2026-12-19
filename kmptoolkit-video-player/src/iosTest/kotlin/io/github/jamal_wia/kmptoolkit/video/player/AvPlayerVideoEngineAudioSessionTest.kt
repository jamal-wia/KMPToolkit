@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.video.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCategory
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionControl
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.SessionSnapshot
import io.github.jamal_wia.kmptoolkit.core.audio.newAudioSessionCoordinator
import kotlin.test.Test
import platform.AVFoundation.currentItem
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import platform.Foundation.NSBundle
import platform.Foundation.NSNotificationCenter

/** A session that only records what the coordinator did to it. Read it from any thread. */
@OptIn(ToolkitInternalApi::class)
private class VideoRecordingControl : AudioSessionControl {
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

    var onDeactivate: () -> Unit = {}

    override fun deactivate() {
        onDeactivate()
        record("deactivate")
    }

    override fun restore(snapshot: SessionSnapshot) {
        record("restore")
    }

    override fun setPreferredInput(port: String?) {
        record("input $port")
    }
}

/** How [AvPlayerVideoEngine] holds the shared audio session: one movie hold from a load until the source is released. */
class AvPlayerVideoEngineAudioSessionTest {

    private val movie: String by lazy { writeTestMovie("kmptoolkit-video-session-test") }
    private val control = VideoRecordingControl()
    private val coordinator: AudioSessionCoordinator =
        newAudioSessionCoordinator(control, NSNotificationCenter())

    private fun engine(managesAudioSession: Boolean = true): AvPlayerVideoEngine =
        AvPlayerVideoEngine(NSBundle.mainBundle, emptyList(), managesAudioSession, coordinator)

    private fun onMain(block: suspend CoroutineScope.() -> Unit) {
        val path: String = movie
        check(path.isNotEmpty())
        runOnMainLoop(block = block)
    }

    @Test
    fun `a load holds movie playback and release gives it back without deactivating`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.load(VideoSource.File(movie))
            assertEquals(listOf("configure PLAYBACK MOVIE_PLAYBACK", "activate"), control.calls.value)
            engine.release()
            engine.release()
        }

        assertEquals(listOf("configure PLAYBACK MOVIE_PLAYBACK", "activate", "restore"), control.calls.value)
    }

    @Test
    fun `two loads leave one hold`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.load(VideoSource.File(movie))
            engine.load(VideoSource.File(movie))
            assertEquals(0, control.count("restore"), "the session was let go between two loads")
            engine.release()
        }

        assertEquals(1, control.count("restore"))
    }

    @Test
    fun `a load that fails gives back the hold of the source before`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.load(VideoSource.File(movie))
            val failure: Throwable? = runCatching { engine.load(VideoSource.Asset("missing.mov")) }.exceptionOrNull()
            assertIs<IllegalArgumentException>(failure)
        }

        assertEquals(1, control.count("restore"))
    }

    @Test
    fun `a cancelled load gives its hold back`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            // Started on Main, so the load has taken its hold and is waiting for the item when async returns.
            val loading: Deferred<Unit> = async(start = CoroutineStart.UNDISPATCHED) {
                engine.load(VideoSource.File(movie))
            }
            assertEquals(1, control.count("activate"))
            loading.cancel()
            assertIs<CancellationException>(runCatching { loading.await() }.exceptionOrNull())
        }

        assertEquals(1, control.count("restore"))
    }

    @Test
    fun `a refused activation fails the load with the refusal`() {
        control.refuseActivate.value = true
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            val failure: Throwable? = runCatching { engine.load(VideoSource.File(movie)) }.exceptionOrNull()
            assertIs<AudioSessionRefusedException>(failure)
        }
    }

    @Test
    fun `a load under a recording leaves the input alone`() {
        val recording: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "recorder"),
        )
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.load(VideoSource.File(movie))
            engine.release()
        }

        assertTrue(control.calls.value.none { it.startsWith("configure PLAYBACK") }, "${control.calls.value}")
        assertEquals(0, control.count("deactivate"))
        recording.release()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `the session is turned off only behind the teardown of the video`() {
        val recording: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "recorder"),
        )
        val engine: AvPlayerVideoEngine = engine()
        var itemAtDeactivation: Any? = "never deactivated"
        control.onDeactivate = { itemAtDeactivation = engine.player.currentItem }

        onMain {
            engine.load(VideoSource.File(movie))
            recording.release()
            assertEquals(0, control.count("deactivate"), "the video still holds the session")
            engine.release()
        }
        onMain {}

        assertEquals(1, control.count("deactivate"))
        assertNull(itemAtDeactivation)
    }

    @Test
    fun `an app that owns the session is left alone`() {
        val engine: AvPlayerVideoEngine = engine(managesAudioSession = false)

        onMain {
            engine.load(VideoSource.File(movie))
            engine.release()
        }

        assertEquals(emptyList(), control.calls.value)
    }
}
