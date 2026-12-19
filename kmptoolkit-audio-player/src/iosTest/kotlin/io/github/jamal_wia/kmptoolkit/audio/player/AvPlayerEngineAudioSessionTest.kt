@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player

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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.Foundation.NSBundle
import platform.Foundation.NSNotificationCenter

/** A session that only records what the coordinator did to it. Read it from any thread. */
@OptIn(ToolkitInternalApi::class)
private class RecordingControl : AudioSessionControl {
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

/** How [AvPlayerEngine] holds the shared audio session: one playback hold from a load until the source is released. */
class AvPlayerEngineAudioSessionTest {

    private lateinit var movie: SilentMovieFixture
    private val control = RecordingControl()
    private val coordinator: AudioSessionCoordinator =
        newAudioSessionCoordinator(control, NSNotificationCenter())

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun engine(managesAudioSession: Boolean = true, resumeOtherApps: Boolean = true): AvPlayerEngine =
        AvPlayerEngine(NSBundle.mainBundle, emptyList(), managesAudioSession, coordinator, resumeOtherApps)

    private fun source(): AudioSource = AudioSource.File(movie.path)

    private val missing: AudioSource = AudioSource.Asset("missing.mov")

    @Test
    fun aLoadHoldsPlaybackAndReleaseTellsOtherAppsThatTheyMayGoOn() {
        val engine: AvPlayerEngine = engine()

        runPumped { engine.load(source()) }
        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate"), control.calls.value)

        engine.release()
        engine.release()
        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate", "restore", "deactivate"), control.calls.value)
    }

    @Test
    fun aPlayerToldToLeaveOtherAppsStoppedNeverDeactivates() {
        val engine: AvPlayerEngine = engine(resumeOtherApps = false)

        runPumped { engine.load(source()) }
        engine.release()

        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate", "restore"), control.calls.value)
    }

    @Test
    fun preparingTheNextSourceKeepsTheSessionAndUnloadLetsItGo() {
        val player: AudioPlayer = createAudioPlayer(engine = engine())

        runPumped {
            player.prepare(source())
            player.prepare(source())
        }
        assertEquals(0, control.count("restore"), "the session was let go between two sources")

        player.unload()
        assertEquals(1, control.count("deactivate"))
        player.release()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun whatARecordingInterruptedIsGivenBackWhenThePlayerIsReleasedAfterIt() {
        val recording: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "recorder"),
        )
        val engine: AvPlayerEngine = engine()
        runPumped { engine.load(source()) }

        recording.release()
        assertEquals(0, control.count("deactivate"))
        engine.release()

        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun twoLoadsLeaveOneHold() {
        val engine: AvPlayerEngine = engine()

        runPumped {
            engine.load(source())
            engine.load(source())
        }
        assertEquals(0, control.count("restore"), "the session was let go between two loads")

        engine.release()
        assertEquals(1, control.count("restore"))
    }

    @Test
    fun aLoadThatFailsGivesBackTheHoldOfTheSourceBefore() {
        val engine: AvPlayerEngine = engine()

        val failure: Throwable? = runPumped {
            engine.load(source())
            runCatching { engine.load(missing) }.exceptionOrNull()
        }

        assertIs<IllegalArgumentException>(failure)
        assertEquals(1, control.count("restore"))
    }

    @Test
    fun aCancelledLoadGivesItsHoldBack() {
        val engine: AvPlayerEngine = engine()
        // The item never becomes ready, so the load stays suspended with its hold.
        val waiting: MutableStateFlow<Boolean> = MutableStateFlow(false)
        engine.itemStatusOf = { _: AVPlayerItem ->
            waiting.value = true
            AVPlayerItemStatusUnknown
        }

        runPumped {
            val loading: Deferred<Unit> = async { engine.load(source()) }
            waiting.first { it }
            assertEquals(0, control.count("restore"))
            loading.cancel()
            assertIs<CancellationException>(runCatching { loading.await() }.exceptionOrNull())
            assertEquals(1, control.count("restore"))
        }
    }

    @Test
    fun aReleaseDuringALoadGivesTheHoldBackAtOnce() {
        val engine: AvPlayerEngine = engine()
        val waiting: MutableStateFlow<Boolean> = MutableStateFlow(false)
        engine.itemStatusOf = { _: AVPlayerItem ->
            waiting.value = true
            AVPlayerItemStatusUnknown
        }

        runPumped {
            val loading: Deferred<Throwable?> = async { runCatching { engine.load(source()) }.exceptionOrNull() }
            waiting.first { it }
            engine.release()
            assertIs<IllegalStateException>(loading.await())
            // The hold goes behind the teardown on the main queue; this body runs off it.
            awaitCondition("the hold was not given back") { control.count("restore") == 1 }
        }
        assertEquals(1, control.count("restore"))
    }

    @Test
    fun aRefusedActivationFailsTheLoadWithTheRefusal() {
        control.refuseActivate.value = true
        val player: AudioPlayer = createAudioPlayer(engine = engine())

        val state: PlayerState = runPumped {
            player.prepare(source())
            player.stateFlow.first { it is PlayerState.Error }
        }

        val error: PlayerState.Error = assertIs<PlayerState.Error>(state)
        assertIs<AudioSessionRefusedException>(error.cause)
        player.release()
    }

    @Test
    fun aLoadUnderARecordingLeavesTheInputAlone() {
        val recording: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "recorder"),
        )
        val engine: AvPlayerEngine = engine()

        runPumped { engine.load(source()) }
        engine.release()

        assertTrue(control.calls.value.none { it.startsWith("configure PLAYBACK") }, "${control.calls.value}")
        assertEquals(0, control.count("restore"))
        assertEquals(0, control.count("deactivate"))
        recording.release()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun anAppThatOwnsTheSessionIsLeftAlone() {
        val engine: AvPlayerEngine = engine(managesAudioSession = false)

        runPumped { engine.load(source()) }
        engine.release()

        assertEquals(emptyList(), control.calls.value)
    }
}
