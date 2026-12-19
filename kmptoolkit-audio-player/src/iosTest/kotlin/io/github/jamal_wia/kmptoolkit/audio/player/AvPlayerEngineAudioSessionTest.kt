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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

/** How [AvPlayerEngine] holds the shared audio session: one playback hold from the first play until the source is released. */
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

    /** Loads and starts; `start` runs on the main queue, so the claim is awaited. */
    private suspend fun AvPlayerEngine.loadAndStart(source: AudioSource) {
        val before: Int = control.count("activate")
        load(source)
        start()
        awaitCondition("the start did not claim the session") { control.count("activate") > before }
    }

    private suspend fun awaitRestore() {
        awaitCondition("the hold was not given back") { control.count("restore") == 1 }
    }

    @Test
    fun aLoadClaimsNothingAndTheStartDoes() {
        val engine: AvPlayerEngine = engine()

        runPumped { engine.load(source()) }
        assertEquals(emptyList(), control.calls.value)

        runPumped {
            engine.start()
            awaitCondition("the start did not claim the session") { control.count("activate") == 1 }
        }
        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate"), control.calls.value)

        engine.release()
        engine.release()
        runPumped { awaitRestore() }
        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate", "restore", "deactivate"), control.calls.value)
    }

    @Test
    fun aPlayerToldToLeaveOtherAppsStoppedNeverDeactivates() {
        val engine: AvPlayerEngine = engine(resumeOtherApps = false)

        runPumped { engine.loadAndStart(source()) }
        engine.release()
        runPumped { awaitRestore() }

        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate", "restore"), control.calls.value)
    }

    @Test
    fun preparingTheNextSourceKeepsTheSessionAndUnloadLetsItGo() {
        val player: AudioPlayer = createAudioPlayer(engine = engine())

        runPumped {
            player.prepare(source())
            player.play()
            awaitCondition("the play did not claim the session") { control.count("activate") == 1 }
            player.prepare(source())
        }
        assertEquals(0, control.count("restore"), "the session was let go between two sources")

        player.unload()
        runPumped { awaitRestore() }
        player.release()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun aLoadThatFailsGivesBackTheHoldOfTheSourceBefore() {
        val engine: AvPlayerEngine = engine()

        val failure: Throwable? = runPumped {
            engine.loadAndStart(source())
            val thrown: Throwable? = runCatching { engine.load(missing) }.exceptionOrNull()
            awaitRestore()
            thrown
        }

        assertIs<IllegalArgumentException>(failure)
    }

    @Test
    fun aCancelledLoadGivesBackTheHoldOfTheSourceBefore() {
        val engine: AvPlayerEngine = engine()
        val waiting: MutableStateFlow<Boolean> = MutableStateFlow(false)

        runPumped {
            engine.loadAndStart(source())
            // The next item never becomes ready, so its load stays suspended.
            engine.itemStatusOf = { _: AVPlayerItem ->
                waiting.value = true
                AVPlayerItemStatusUnknown
            }
            val loading: Deferred<Unit> = async { engine.load(source()) }
            waiting.first { it }
            assertEquals(0, control.count("restore"))
            loading.cancel()
            assertIs<CancellationException>(runCatching { loading.await() }.exceptionOrNull())
            awaitRestore()
        }
    }

    @Test
    fun aRefusedPlayKeepsTheFileLoadedAndAPlayAfterItWorks() {
        control.refuseActivate.value = true
        val engine: AvPlayerEngine = engine()
        val player: AudioPlayer = createAudioPlayer(engine = engine)

        runPumped {
            player.prepare(source())
            assertIs<PlayerState.Ready>(player.stateFlow.value, "a load asks nothing of the session")
            player.play()
            player.stateFlow.first { it is PlayerState.Paused }
        }
        val refused: PlaybackRefusedException = assertNotNull(player.playRefusalFlow.value)
        assertEquals("fake", refused.domain)
        assertEquals(7L, refused.code)
        assertIs<AudioSessionRefusedException>(refused.cause)
        assertTrue(engine.hasPlayer, "the source was dropped")

        control.refuseActivate.value = false
        runPumped {
            player.play()
            awaitCondition("the retry did not claim the session") { control.count("activate") == 2 }
        }
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        assertNull(player.playRefusalFlow.value)
        player.release()
    }

    @Test
    fun aFileThatCannotBeLoadedIsAnErrorAndNotARefusal() {
        val player: AudioPlayer = createAudioPlayer(engine = engine())

        runPumped { player.prepare(missing) }

        assertIs<PlayerState.Error>(player.stateFlow.value)
        assertNull(player.playRefusalFlow.value)
        player.release()
    }

    @Test
    fun aPlayUnderARecordingLeavesTheInputAloneAndGivesOtherAudioBackAfterBoth() {
        val recording: AudioSessionHold = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "recorder"),
        )
        val engine: AvPlayerEngine = engine()

        runPumped { engine.loadAndStart(source()) }
        assertTrue(control.calls.value.none { it.startsWith("configure PLAYBACK") }, "${control.calls.value}")

        recording.release()
        assertEquals(0, control.count("deactivate"), "the player still holds the session")
        engine.release()
        runPumped { awaitRestore() }

        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun anAppThatOwnsTheSessionIsLeftAlone() {
        val engine: AvPlayerEngine = engine(managesAudioSession = false)

        runPumped {
            engine.load(source())
            engine.start()
        }
        engine.release()

        assertEquals(emptyList(), control.calls.value)
    }
}
