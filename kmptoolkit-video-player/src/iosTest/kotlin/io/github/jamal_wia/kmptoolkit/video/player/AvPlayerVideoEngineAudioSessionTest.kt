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
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.currentItem
import platform.AVFoundation.rate
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import platform.Foundation.NSBundle
import platform.Foundation.NSNotificationCenter
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.usleep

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
        onActivate?.let {
            onActivate = null
            it()
        }
        if (refuseActivate.value) {
            throw AudioSessionRefusedException(AudioSessionRefusedException.Stage.ACTIVATE, "fake", 7L, "refused")
        }
    }

    var onActivate: (() -> Unit)? = null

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

/** How [AvPlayerVideoEngine] holds the shared audio session: one movie hold from the first play until the source is released. */
class AvPlayerVideoEngineAudioSessionTest {

    private val movie: String by lazy { writeTestMovie("kmptoolkit-video-session-test") }
    private val control = VideoRecordingControl()
    private val coordinator: AudioSessionCoordinator =
        newAudioSessionCoordinator(control, NSNotificationCenter())

    private fun engine(
        managesAudioSession: Boolean = true,
        resumeOtherApps: Boolean = true,
    ): AvPlayerVideoEngine =
        AvPlayerVideoEngine(NSBundle.mainBundle, emptyList(), managesAudioSession, coordinator, resumeOtherApps)

    private fun source(): VideoSource = VideoSource.File(movie)

    private fun onMain(block: suspend CoroutineScope.() -> Unit) {
        val path: String = movie
        check(path.isNotEmpty())
        runOnMainLoop(block = block)
    }

    /** Loads and starts; `start` runs on the main queue, so the claim is awaited. */
    private suspend fun AvPlayerVideoEngine.loadAndStart() {
        val before: Int = control.count("activate")
        load(source())
        start()
        assertTrue(awaitCondition(WAIT_MS) { control.count("activate") > before }, "the start did not claim")
    }

    /** Whatever was posted to the main queue before this has run. */
    private suspend fun onNextMainTurn() {
        val turned: CompletableDeferred<Unit> = CompletableDeferred()
        dispatch_async(dispatch_get_main_queue()) { turned.complete(Unit) }
        turned.await()
    }

    private suspend fun awaitRestore() {
        assertTrue(awaitCondition(WAIT_MS) { control.count("restore") == 1 }, "the hold was not given back")
    }

    @Test
    fun `a load claims nothing and the start does`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.load(source())
            assertEquals(emptyList(), control.calls.value)
            engine.start()
            assertEquals(listOf("configure PLAYBACK MOVIE_PLAYBACK", "activate"), control.calls.value)
            engine.release()
            engine.release()
            awaitRestore()
        }

        assertEquals(
            listOf("configure PLAYBACK MOVIE_PLAYBACK", "activate", "restore", "deactivate"),
            control.calls.value,
        )
    }

    @Test
    fun `a player told to leave other apps stopped never deactivates`() {
        val engine: AvPlayerVideoEngine = engine(resumeOtherApps = false)

        onMain {
            engine.loadAndStart()
            engine.release()
            awaitRestore()
        }

        assertEquals(listOf("configure PLAYBACK MOVIE_PLAYBACK", "activate", "restore"), control.calls.value)
    }

    @Test
    fun `a prepare keeps the hold of the source before and unload gives it back`() {
        val engine: AvPlayerVideoEngine = engine()
        val player: VideoPlayer = createVideoPlayer(engine = engine)

        onMain {
            player.prepare(source())
            player.play()
            assertTrue(awaitCondition(WAIT_MS) { control.count("activate") == 1 }, "the play did not claim")
            player.prepare(source())
            assertEquals(0, control.count("restore"), "the session was let go between two sources")
            player.unload()
            awaitRestore()
            player.release()
        }

        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `a load that fails gives back the hold of the source before`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.loadAndStart()
            val failure: Throwable? = runCatching { engine.load(VideoSource.Asset("missing.mov")) }.exceptionOrNull()
            assertIs<IllegalArgumentException>(failure)
            awaitRestore()
        }
    }

    @Test
    fun `a cancelled load keeps the hold of the source before until a release`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.loadAndStart()
            // Started on Main, so the load is waiting for its item when async returns.
            val loading: Deferred<Unit> = async(start = CoroutineStart.UNDISPATCHED) { engine.load(source()) }
            assertTrue(loading.isActive, "premise: the load is under way")
            loading.cancel()
            assertIs<CancellationException>(runCatching { loading.await() }.exceptionOrNull())
            onNextMainTurn()
            assertEquals(0, control.count("restore"), "a load that may have been replaced let the session go")
            engine.release()
            awaitRestore()
        }
    }

    @Test
    fun `a prepare that replaces a prepare still loading keeps the session`() {
        val player: VideoPlayer = createVideoPlayer(engine = engine())

        onMain {
            player.prepare(source())
            player.play()
            assertTrue(awaitCondition(WAIT_MS) { control.count("activate") == 1 }, "the play did not claim")
            val replaced: Deferred<Unit> = async(start = CoroutineStart.UNDISPATCHED) { player.prepare(source()) }
            assertIs<VideoPlayerState.Preparing>(player.stateFlow.value)
            assertTrue(replaced.isActive, "premise: the first load is under way")
            player.prepare(source())
            replaced.await()
            onNextMainTurn()
            assertEquals(0, control.count("restore"), "the session was let go between two sources")
            player.unload()
            awaitRestore()
            player.release()
        }
    }

    @Test
    fun `a prepare its caller cancels gives the session back`() {
        val player: VideoPlayer = createVideoPlayer(engine = engine())

        onMain {
            player.prepare(source())
            player.play()
            assertTrue(awaitCondition(WAIT_MS) { control.count("activate") == 1 }, "the play did not claim")
            val loading: Deferred<Unit> = async(start = CoroutineStart.UNDISPATCHED) { player.prepare(source()) }
            assertTrue(loading.isActive, "premise: the load is under way")
            loading.cancel()
            runCatching { loading.await() }
            awaitRestore()
            assertIs<VideoPlayerState.Idle>(player.stateFlow.value)
            player.release()
        }
    }

    /** Runs [work] off the main thread and keeps the main thread in the claim until it is done. */
    private fun duringTheClaim(work: suspend () -> Unit) {
        control.onActivate = {
            val done = AtomicInt(0)
            CoroutineScope(Dispatchers.Default).launch { runCatching { work() } }
                .invokeOnCompletion { done.value = 1 }
            var waitedUs = 0L
            // A bound that only turns a hang into a failure.
            while (done.value == 0 && waitedUs < HANG_BOUND_US) {
                usleep(1_000u)
                waitedUs += 1_000L
            }
            assertEquals(1, done.value, "hang: the call off main did not return")
        }
    }

    @Test
    fun `a load that fails during the claim of the source before leaves no hold`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain { engine.load(source()) }
        duringTheClaim { engine.load(VideoSource.Asset("missing.mov")) }

        onMain {
            engine.start()
            awaitRestore()
        }
    }

    @Test
    fun `a refused play keeps the video loaded and a play after it works`() {
        control.refuseActivate.value = true
        val engine: AvPlayerVideoEngine = engine()
        val player: VideoPlayer = createVideoPlayer(engine = engine)

        onMain {
            player.prepare(source())
            assertIs<VideoPlayerState.Ready>(player.stateFlow.value, "a load asks nothing of the session")
            player.play()
            player.stateFlow.first { it is VideoPlayerState.Paused }
            val refused: PlaybackRefusedException = assertNotNull(player.playRefusalFlow.value)
            assertEquals("fake", refused.domain)
            assertEquals(7L, refused.code)
            assertIs<AudioSessionRefusedException>(refused.cause)
            assertNotNull(engine.player.currentItem, "the source was dropped")
            assertEquals(0f, engine.player.rate, "a refused play moves")

            control.refuseActivate.value = false
            player.play()
            assertTrue(awaitCondition(WAIT_MS) { control.count("activate") == 2 }, "the retry did not claim")
            assertIs<VideoPlayerState.Playing>(player.stateFlow.value)
            assertNull(player.playRefusalFlow.value)
            player.release()
        }
    }

    @Test
    fun `a looping source that was never started is not set playing by an end`() {
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.setLooping(true)
            engine.load(source())
            NSNotificationCenter.defaultCenter.postNotificationName(
                AVPlayerItemDidPlayToEndTimeNotification!!,
                `object` = engine.player.currentItem,
            )
            assertEquals(0f, engine.player.rate)
            assertEquals(emptyList(), control.calls.value)
            engine.release()
        }
    }

    @Test
    fun `a video that cannot be loaded is an error and not a refusal`() {
        val player: VideoPlayer = createVideoPlayer(engine = engine())

        onMain {
            player.prepare(VideoSource.Asset("missing.mov"))
            assertIs<VideoPlayerState.Error>(player.stateFlow.value)
            assertNull(player.playRefusalFlow.value)
            player.release()
        }
    }

    @Test
    fun `a play under a recording leaves the input alone and gives other audio back after both`() {
        val recording: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "recorder"),
        )
        val engine: AvPlayerVideoEngine = engine()

        onMain {
            engine.loadAndStart()
            assertTrue(control.calls.value.none { it.startsWith("configure PLAYBACK") }, "${control.calls.value}")
            recording.release()
            assertEquals(0, control.count("deactivate"), "the video still holds the session")
            engine.release()
            awaitRestore()
        }

        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `the session is turned off only behind the teardown of the video`() {
        val engine: AvPlayerVideoEngine = engine()
        var itemAtDeactivation: Any? = "never deactivated"
        control.onDeactivate = { itemAtDeactivation = engine.player.currentItem }

        onMain {
            engine.loadAndStart()
            engine.release()
            awaitRestore()
        }
        onMain {}

        assertEquals(1, control.count("deactivate"))
        assertNull(itemAtDeactivation)
    }

    @Test
    fun `an app that owns the session is left alone`() {
        val engine: AvPlayerVideoEngine = engine(managesAudioSession = false)

        onMain {
            engine.load(source())
            engine.start()
            engine.release()
        }

        assertEquals(emptyList(), control.calls.value)
    }

    private companion object {
        const val WAIT_MS: Long = 5_000L
        const val HANG_BOUND_US: Long = 30_000_000L
    }
}
