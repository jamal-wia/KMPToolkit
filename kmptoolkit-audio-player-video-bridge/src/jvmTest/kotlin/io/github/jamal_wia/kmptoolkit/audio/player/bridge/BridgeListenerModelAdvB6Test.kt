package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import java.util.IdentityHashMap
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 6, unit B, character translation-equivalence: a seeded model of the listener cell. The old field held
 * "the listener of the latest call"; the cell and its forwarders must agree with that model for any sequence of installs
 * and detaches, equal-but-distinct listeners, the same instance twice, a listener whose `equals` and `hashCode` throw,
 * and a video engine whose `setListener` sometimes throws (before or after it stored the listener).
 *
 * Sentences checked: PlaybackEngine.setListener "replacing any previous one. Passing null detaches"; bridge
 * docs/01-overview.md "a callback that arrives late from a detached or replaced listener is dropped, also when the video
 * engine threw from the call"; D-9 "equals is never consulted".
 *
 * Model: an event reported through a forwarder (including one captured long ago) reaches a listener only if that forwarder
 * belongs to the latest `setListener` call and the latest call was not a detach; it then reaches exactly that call's
 * listener, once.
 *
 * Round 7 (R7-S3) refined the model: a `setListener` call that threw (the video engine may have stored the forwarder
 * first) leaves its forwarder dead, per the bridge KDoc "the engine holds no live forwarder until a later call installs
 * one". Such a forwarder delivers nothing, and since it is the latest call's, no earlier forwarder delivers either.
 */
class BridgeListenerModelAdvB6Test {

    private class Tagged(val id: String, val log: CopyOnWriteArrayList<String>) : PlaybackEngineListener {
        override fun onCompleted() { log += "$id:completed" }
        override fun onFailed(cause: Throwable) { log += "$id:failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { log += "$id:buffering" }
    }

    /** equals() is true for every Twin, so a cell that compared listeners would merge distinct ones. */
    private class Twin(val id: String, val log: CopyOnWriteArrayList<String>) : PlaybackEngineListener {
        override fun onCompleted() { log += "$id:completed" }
        override fun onFailed(cause: Throwable) { log += "$id:failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { log += "$id:buffering" }
        override fun equals(other: Any?): Boolean = other is Twin
        override fun hashCode(): Int = 7
    }

    private class Hostile(val id: String, val log: CopyOnWriteArrayList<String>) : PlaybackEngineListener {
        override fun onCompleted() { log += "$id:completed" }
        override fun onFailed(cause: Throwable) { log += "$id:failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { log += "$id:buffering" }
        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals consulted")
        override fun hashCode(): Int = throw IllegalStateException("hashCode consulted")
    }

    /** A video engine whose setListener fails on a schedule: [mode] 0 = fine, 1 = throws before storing, 2 = stores then throws. */
    private class Flaky(val inner: ScriptedVideoEngine) : VideoPlaybackEngine by inner {
        var mode: Int = 0
        override fun setListener(listener: VideoPlaybackEngineListener?) {
            when (mode) {
                1 -> throw IllegalStateException("refused")
                2 -> { inner.setListener(listener); throw IllegalStateException("stored then refused") }
                else -> inner.setListener(listener)
            }
        }
    }

    @Test
    fun `sixty seeds of installs and detaches match the latest-call model`() {
        var emissions = 0
        var deliveries = 0
        for (seed in 1..SEEDS) {
            val log = CopyOnWriteArrayList<String>()
            val scripted = ScriptedVideoEngine()
            val flaky = Flaky(scripted)
            val engine: PlaybackEngine = bridgeOver(flaky)
            val pool: List<PlaybackEngineListener?> = listOf(
                Tagged("a", log), Tagged("b", log), Twin("t1", log), Twin("t2", log), Hostile("h", log), null,
            )
            val random = Random(seed.toLong())
            val origin = IdentityHashMap<VideoPlaybackEngineListener, Int>()
            var latestStep = -1
            var latestListener: PlaybackEngineListener? = null
            var latestId: String? = null
            var latestThrew = false

            for (step in 0 until STEPS) {
                if (random.nextInt(3) < 2) {
                    val picked: PlaybackEngineListener? = pool[random.nextInt(pool.size)]
                    flaky.mode = if (random.nextInt(6) == 0) 1 + random.nextInt(2) else 0
                    latestThrew = false
                    try {
                        engine.setListener(picked)
                    } catch (expected: IllegalStateException) {
                        assertTrue(flaky.mode != 0, "seed $seed step $step: an unexpected exception from setListener")
                        latestThrew = true
                    }
                    latestStep = step
                    latestListener = picked
                    latestId = when (picked) { is Tagged -> picked.id; is Twin -> picked.id; is Hostile -> picked.id; else -> null }
                    val stored: VideoPlaybackEngineListener? = scripted.current
                    if (stored != null && !origin.containsKey(stored)) origin[stored] = step
                } else if (origin.isNotEmpty()) {
                    val forwarders: List<VideoPlaybackEngineListener> = origin.keys.toList()
                    val chosen: VideoPlaybackEngineListener = forwarders[random.nextInt(forwarders.size)]
                    val before: Int = log.size
                    chosen.onCompleted()
                    emissions++
                    val expectedDelivery: Boolean = origin[chosen] == latestStep && latestListener != null && !latestThrew
                    val got: List<String> = log.toList().drop(before)
                    if (expectedDelivery) {
                        deliveries++
                        assertEquals(listOf("$latestId:completed"), got, "seed $seed step $step: delivered to the wrong listener")
                    } else {
                        assertEquals(emptyList(), got, "seed $seed step $step: a stale or detached forwarder delivered")
                    }
                }
            }
        }
        assertTrue(emissions > SEEDS, "control: events were emitted ($emissions)")
        assertTrue(deliveries > SEEDS / 2, "control: deliveries happened ($deliveries), so a wrong drop would show")
    }

    private companion object {
        const val SEEDS: Int = 60
        const val STEPS: Int = 80
    }
}
