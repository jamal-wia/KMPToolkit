package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.AVFoundation.volume

/**
 * Unit I, round 5 (catalogue, attack list item 5): looping and volume applied after load and kept, also when set from a
 * background thread during a load. Sentences: `PlaybackEngine` "[setVolume] and [setLooping] apply to the loaded source and
 * to every later one until changed", "Any method may be called from any thread".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineSettingsDuringLoadAdvI5Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /** The load is parked on its status poll (session published); volume and looping are set from another thread meanwhile. */
    @Test
    fun aVolumeAndLoopingSetFromAnotherThreadDuringTheLoadAreHeldByTheLoadedSourceAndTheNextOne() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val parked = AtomicInt(1)
        engine.itemStatusOf = { item: AVPlayerItem -> if (parked.value == 1) AVPlayerItemStatusUnknown else item.status }
        val load: Deferred<Unit> = async { engine.load(AudioSource.File(movie.path)) }
        awaitCondition("the load to publish its session") { engine.hasPlayer }
        withContext(Dispatchers.Default) {
            engine.setVolume(0.25f)
            engine.setLooping(true)
        }
        parked.value = 0
        load.await()
        val player: AVPlayer = withContext(Dispatchers.Main) { checkNotNull(engine.loadedPlayer) }
        awaitCondition("the volume set during the load to reach the player") {
            runCatching { player.volume == 0.25f }.getOrDefault(false)
        }
        assertEquals(0.25f, withContext(Dispatchers.Main) { player.volume }, "the volume set during the load was lost")
        val item: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        postPlayedToEnd(item)
        awaitCondition("the end to be handled") { engine.positionMs() < 500L }
        assertEquals(emptyList(), log.outcomes, "looping set during the load was lost: the end completed")
        // The next load keeps both.
        engine.load(AudioSource.File(movie.path))
        val next: AVPlayer = withContext(Dispatchers.Main) { checkNotNull(engine.loadedPlayer) }
        assertEquals(0.25f, withContext(Dispatchers.Main) { next.volume }, "the next load forgot the volume")
        postPlayedToEnd(withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) })
        awaitCondition("the second end to be handled") { engine.positionMs() < 500L }
        assertEquals(emptyList(), log.outcomes, "the next load forgot looping")
        // Control: with looping off the same end completes.
        engine.setLooping(false)
        postPlayedToEnd(withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) })
        awaitCondition("the completion with looping off") { log.outcomes.isNotEmpty() }
        assertTrue(log.outcomes == listOf("completed"), "control: ${log.outcomes}")
        engine.release()
    }
}
