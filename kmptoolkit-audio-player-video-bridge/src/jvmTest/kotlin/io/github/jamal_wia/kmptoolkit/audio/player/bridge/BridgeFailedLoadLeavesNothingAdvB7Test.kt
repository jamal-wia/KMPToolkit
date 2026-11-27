// Command: cd /Users/admin/Projects/KMPToolkit/.claude/worktrees/adv-b-r7 && cp /Users/admin/Projects/KMPToolkit/.claude/specs/release-7-0-0/adversarial/B/suspects/r7-S1.kt kmptoolkit-audio-player-video-bridge/src/jvmTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/player/bridge/BridgeFailedLoadLeavesNothingAdvB7Test.kt && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-player-video-bridge:jvmTest --rerun --tests '*BridgeFailedLoadLeavesNothingAdvB7Test'
// Observed on adv-b-r7 (base 99001e571): 3 of 3 tests fail, 3 of 3 runs, deterministic. Remove the copied file afterwards (never commit it).
package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 7, unit B, character contract-lawyer: the engine-level load promises for a load that never reaches
 * the video engine (a refused blank path, a failing or cancelled asset lookup) while an earlier source is loaded.
 *
 * Contract sentences (PlaybackEngine KDoc): "Loads source and suspends until it is ready to play, discarding anything
 * loaded before."; "load reports failure by throwing, and must leave nothing playable behind when it does."; "Cancelled,
 * it leaves nothing loaded."
 */
class BridgeFailedLoadLeavesNothingAdvB7Test {

    private class ThrowingLoader : ClassLoader(null) {
        override fun getResource(name: String): URL? = throw IllegalStateException("loader failed")
    }

    private class ParkedLoader(val entered: CountDownLatch, val gate: CountDownLatch) : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            entered.countDown()
            gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            return null
        }
    }

    private fun loadedEngine(classLoader: ClassLoader): Pair<PlaybackEngine, ScriptedVideoEngine> {
        val video = ScriptedVideoEngine()
        video.onLoad = { _ -> }
        val engine: PlaybackEngine = bridgeOver(video, classLoader = classLoader)
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.File("/tmp/none/first.mp3")) } }
        // control: the first source really is held, so the assertions below can fail
        assertTrue(video.holdsSource, "control: the first load must leave a source in the video engine")
        return engine to video
    }

    @Test
    fun `a refused blank asset path leaves nothing playable behind`() {
        val (engine: PlaybackEngine, video: ScriptedVideoEngine) = loadedEngine(ClassLoader.getSystemClassLoader())
        assertFailsWith<Exception> { runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("/ ")) } } }
        assertFalse(video.holdsSource, "a failed load left the earlier source playable")
        assertEquals(1, video.loaded.size, "control: the refused load never reached the video engine")
    }

    @Test
    fun `a failing asset lookup leaves nothing playable behind`() {
        val (engine: PlaybackEngine, video: ScriptedVideoEngine) = loadedEngine(ThrowingLoader())
        assertFailsWith<Exception> { runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("a.mp3")) } } }
        assertFalse(video.holdsSource, "a failed load left the earlier source playable")
        assertEquals(1, video.loaded.size, "control: the failed load never reached the video engine")
    }

    @Test
    fun `a cancelled asset lookup leaves nothing loaded`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val (engine: PlaybackEngine, video: ScriptedVideoEngine) = loadedEngine(ParkedLoader(entered, gate))
        try {
            runBlocking {
                withTimeout(HANG_BOUND_MS) {
                    val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset("parked.mp3")) }
                    assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
                    job.cancel()
                    job.join()
                    assertTrue(job.isCancelled, "control: the load was cancelled")
                }
            }
        } finally {
            gate.countDown()
        }
        assertFalse(video.holdsSource, "a cancelled load left the earlier source loaded")
        assertEquals(1, video.loaded.size, "control: the cancelled load never reached the video engine")
    }
}
