package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * sync-t4 review, round 1. The scripted video engine is the recorder the bridge tests read: `current` and
 * `lastInstalled` must hold exactly the listener object the code under test passed last, as the `@Volatile` fields did
 * before the conversion. SYNC.md "LISTENER CELLS" (D-9): a listener cell stores a fresh wrapper per set call, so a
 * second listener that is equals() to the first is not dropped.
 */
class ScriptedVideoEngineListenerCellSyncT4BreakerTest {

    /** Equal by [tag] only, as a data-class listener (or a value-equal fake) would be. */
    private class EqualListener(val tag: String) : VideoPlaybackEngineListener {
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()

        override fun onCompleted() {
            events += "completed"
        }

        override fun onFailed(cause: Throwable) {
            events += "failed"
        }

        override fun onBufferingChanged(isBuffering: Boolean) {
            events += "buffering=$isBuffering"
        }

        override fun onVideoSizeChanged(size: io.github.jamal_wia.kmptoolkit.video.player.VideoSize?) {
            events += "size"
        }

        override fun equals(other: Any?): Boolean = other is EqualListener && other.tag == tag

        override fun hashCode(): Int = tag.hashCode()
    }

    @Test
    fun `the scripted engine records the second of two equal but distinct listeners`() {
        val video = ScriptedVideoEngine()
        val first = EqualListener("same")
        val second = EqualListener("same")
        assertEquals(first, second)
        assertNotSame(first, second)

        video.setListener(first)
        video.setListener(second)

        assertSame(second, video.current, "current kept the replaced listener")
        assertSame(second, video.lastInstalled, "lastInstalled kept the replaced listener")
    }

    @Test
    fun `an event sent through the recorded listener reaches only the second of two equal listeners`() {
        val video = ScriptedVideoEngine()
        val first = EqualListener("same")
        val second = EqualListener("same")

        video.setListener(first)
        video.setListener(second)
        video.current!!.onCompleted()

        assertTrue(first.events.isEmpty(), "the replaced listener heard: ${first.events}")
        assertEquals(listOf("completed"), second.events.toList())
    }
}
