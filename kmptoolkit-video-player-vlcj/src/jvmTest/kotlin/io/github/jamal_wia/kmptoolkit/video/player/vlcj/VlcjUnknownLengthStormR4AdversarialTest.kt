package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Round 4 on the unknown-length end (D-62 V3): the playhead of a source whose length libvlc never
 * reported never falls while it plays and stays where it ended.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjUnknownLengthStormR4AdversarialTest {

    private val runtime = FakeVlcRuntime()

    @AfterTest
    fun tearDown() {
        runtime.shutdown()
    }

    private fun engineOfUnknownLength(): Pair<VlcjVideoEngine, FakeVlcPlayer> {
        runtime.parsedInfo = VlcParsedInfo(durationMs = 0L, trackCount = 1, videoSize = null)
        val engine = VlcjVideoEngine(vlcArgs = emptyList(), discover = { true }, createRuntime = { runtime })
        runBlocking { withTimeout(5_000L) { engine.load(VideoSource.File(TestClip.file.path)) } }
        engine.start()
        val player: FakeVlcPlayer = runtime.player
        player.fire { playing() }
        runtime.drainTasks()
        return engine to player
    }

    @Test
    fun `the playhead of an unknown length source never falls while it plays and ends`() {
        val (engine, player) = engineOfUnknownLength()
        var last = 0L
        for (time: Long in listOf(100L, 450L, 800L)) {
            player.fire { timeChanged(time) }
            runtime.drainTasks()
            val now: Long = engine.positionMs()
            assertTrue(now >= last, "the playhead fell from $last to $now")
            last = now
        }
        player.fire { finished() }
        runtime.drainTasks()
        assertEquals(800L, engine.positionMs(), "the playhead at the end")
        assertEquals(0L, engine.durationMs())
        engine.dispose()
    }

    @Test
    fun `an unknown length source that ends before any time was reported ends at zero without error`() {
        val (engine, player) = engineOfUnknownLength()
        player.fire { finished() }
        runtime.drainTasks()
        assertEquals(0L, engine.positionMs())
        engine.dispose()
    }

    @Test
    fun `a length learned after the end moves the ended playhead to that length`() {
        val (engine, player) = engineOfUnknownLength()
        player.fire { timeChanged(4_000L) }
        player.fire { finished() }
        assertEquals(4_000L, engine.positionMs())
        player.fire { lengthChanged(4_100L) }
        assertEquals(4_100L, engine.positionMs(), "once the length is known the end is the length")
        engine.dispose()
    }
}
