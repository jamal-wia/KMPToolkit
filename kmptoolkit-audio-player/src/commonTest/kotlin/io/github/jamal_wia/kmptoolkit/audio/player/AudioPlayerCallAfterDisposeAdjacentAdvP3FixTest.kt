package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 3 fixer, own tests for the invariant behind P3-DISPOSED-CALL. `PlaybackEngine.dispose`: "Called exactly once,
 * from `AudioPlayer.release()`, after the last [release] ...; nothing is called afterwards." An engine that releases the
 * player from inside any one of its own calls must never be called again by the transition that made the call, whichever
 * transition it is: the sweep arms a release at every engine method in every transition that drives the engine.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerCallAfterDisposeAdjacentAdvP3FixTest {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
    private val other: AudioSource = AudioSource.Remote("https://example.test/b.mp3")

    private class HookedEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var disposed: Boolean = false
        val afterDispose: MutableList<String> = mutableListOf()
        val hooks: MutableMap<String, MutableList<() -> Unit>> = mutableMapOf()
        var throwAfterSetSpeedHook: Boolean = false

        fun arm(name: String, hook: () -> Unit) {
            hooks.getOrPut(name) { mutableListOf() } += hook
        }

        private fun note(name: String) {
            if (disposed) afterDispose += name
        }

        private fun after(name: String) {
            hooks[name]?.takeIf { it.isNotEmpty() }?.removeAt(0)?.invoke()
        }

        override fun start() { note("start"); inner.start(); after("start") }
        override fun pause() { note("pause"); inner.pause(); after("pause") }
        override fun seekTo(positionMs: Long) { note("seekTo"); inner.seekTo(positionMs); after("seekTo") }
        override fun setSpeed(speed: Float) {
            note("setSpeed"); inner.setSpeed(speed); after("setSpeed")
            if (throwAfterSetSpeedHook) throw IllegalStateException("refused setSpeed")
        }
        override fun setVolume(volume: Float) { note("setVolume"); inner.setVolume(volume); after("setVolume") }
        override fun setLooping(looping: Boolean) { note("setLooping"); inner.setLooping(looping); after("setLooping") }
        override fun durationMs(): Long { note("durationMs"); return inner.durationMs().also { after("durationMs") } }
        override fun positionMs(): Long { note("positionMs"); return inner.positionMs().also { after("positionMs") } }
        override fun release() { note("release"); inner.release(); after("release") }
        override fun dispose() { inner.dispose(); disposed = true }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    /** [setup] reaches the state the [action] starts from, with no release armed; the action runs with it armed. */
    private class Scenario(
        val name: String,
        val setup: suspend TestScope.(AudioPlayer, HookedEngine) -> Unit,
        val action: suspend TestScope.(AudioPlayer, HookedEngine) -> Unit,
    )

    private suspend fun playing(player: AudioPlayer) {
        player.prepare(track)
        player.play()
    }

    private val scenarios: List<Scenario> = listOf(
        Scenario("play", { p, _ -> p.prepare(track) }, { p, _ -> p.play(); runCurrent() }),
        Scenario(
            "play from the end",
            { p, e ->
                playing(p)
                e.inner.position = 10_000L
                e.inner.listener?.onCompleted()
                runCurrent()
            },
            { p, _ -> p.play(); runCurrent() },
        ),
        Scenario("pause", { p, _ -> playing(p) }, { p, _ -> p.pause() }),
        Scenario("stop", { p, _ -> playing(p) }, { p, _ -> p.stop() }),
        Scenario("seek", { p, _ -> playing(p) }, { p, _ -> p.seekTo(2_000L); runCurrent() }),
        Scenario("seek forward", { p, _ -> playing(p) }, { p, _ -> p.seekForward(500L); runCurrent() }),
        Scenario("seek backward", { p, _ -> playing(p) }, { p, _ -> p.seekBackward(500L); runCurrent() }),
        Scenario("replay", { p, _ -> playing(p) }, { p, _ -> p.replay(); runCurrent() }),
        Scenario("set speed", { p, _ -> playing(p) }, { p, _ -> p.setPlaybackSpeed(1.5f) }),
        Scenario("set volume", { p, _ -> p.prepare(track) }, { p, _ -> p.setVolume(0.5f) }),
        Scenario("set repeat mode", { p, _ -> p.prepare(track) }, { p, _ -> p.setRepeatMode(RepeatMode.One) }),
        Scenario("completion", { p, _ -> playing(p) }, { _, e -> e.inner.listener?.onCompleted(); runCurrent() }),
        Scenario(
            "completion under repeat one",
            { p, _ -> p.prepare(track); p.setRepeatMode(RepeatMode.One); p.play() },
            { _, e -> e.inner.listener?.onCompleted(); runCurrent() },
        ),
        Scenario(
            "stale completion",
            { p, _ -> playing(p) },
            { p, e ->
                // Reported from inside the seek: stamped before the seek moves the transport epoch, so it is stale.
                e.arm("seekTo") { e.inner.listener?.onCompleted() }
                p.seekTo(2_000L)
                runCurrent()
            },
        ),
        Scenario("poll tick", { p, _ -> playing(p) }, { _, _ -> advanceTimeBy(150L); runCurrent() }),
        Scenario("prepare", { _, _ -> }, { p, _ -> p.prepare(track) }),
        Scenario("prepare over a loaded source", { p, _ -> p.prepare(track) }, { p, _ -> p.prepare(other) }),
        Scenario("unload", { p, _ -> playing(p) }, { p, _ -> p.unload() }),
    )

    private val methods: List<String> =
        listOf("start", "pause", "seekTo", "setSpeed", "setVolume", "setLooping", "durationMs", "positionMs", "release")

    @Test
    fun `no transition calls the engine after an engine call released the player`() = runTest {
        var fired = 0
        for (scenario in scenarios) {
            for (method in methods) {
                val engine = HookedEngine(RecordingPlaybackEngine(duration = 10_000L))
                val player: AudioPlayer = newPlayer(engine)
                var released = false
                try {
                    scenario.setup(this, player, engine)
                    engine.arm(method) { released = true; player.release() }
                    scenario.action(this, player, engine)
                    runCurrent()
                } finally {
                    player.release()
                }
                if (released) {
                    fired++
                    assertEquals(1, engine.inner.disposeCount, "control: ${scenario.name} / $method: the engine's release disposed once")
                    assertEquals(emptyList(), engine.afterDispose, "${scenario.name} / $method: the player called the disposed engine")
                }
            }
        }
        assertTrue(fired > 40, "control: the sweep reached the engine's own calls often enough, fired=$fired")
    }

    @Test
    fun `a setting the engine refuses after releasing the player is not followed by a second release of the source`() = runTest {
        val engine = HookedEngine(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        engine.throwAfterSetSpeedHook = true
        engine.arm("setSpeed") { player.release() }
        player.prepare(track)
        runCurrent()
        assertEquals(1, engine.inner.disposeCount, "control: the engine's re-entrant release ran and disposed")
        assertEquals(emptyList(), engine.afterDispose, "the player called the disposed engine")
    }
}
