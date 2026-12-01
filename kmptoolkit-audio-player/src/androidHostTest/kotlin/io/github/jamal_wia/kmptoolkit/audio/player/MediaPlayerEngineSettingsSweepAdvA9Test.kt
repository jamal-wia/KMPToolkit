package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 9 (contract lawyer): the player's settings and listener changed at every platform call of a
 * load. Contract sources: PlaybackEngine "[setVolume] and [setLooping] apply to the loaded source and to every later one
 * until changed", PlaybackEngine.setListener "Installs the callback sink ... replacing any previous one"; docs 05 "A
 * setVolume or setLooping call that lands while a load is applying the previous value wins".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineSettingsSweepAdvA9Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        override fun onCompleted() { events += "completed" }
        override fun onFailed(cause: Throwable) { events += "failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { events += "buffering $isBuffering" }
    }

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA9ShadowMediaPlayer.reset()
    }

    private suspend fun runLoad(engine: MediaPlayerEngine) {
        coroutineScope {
            val loading = async(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("the load to end", bound = 15.seconds) { loading.isCompleted }
            loading.await()
        }
    }

    /** At call `k` the settings change (twice, ending on [finalVolume] and [finalLooping]) and the listener is replaced. */
    private fun sweep(finalVolume: Float, finalLooping: Boolean) = runBlocking {
        val names: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        AdvA9ShadowMediaPlayer.trace.set { name: String -> names += name }
        val probe = MediaPlayerEngine(context)
        runLoad(probe)
        AdvA9ShadowMediaPlayer.reset()
        probe.release()
        letQueuedFreesRun(probe)
        val calls: List<String> = names.toList()
        assertTrue(calls.size >= 8, "control: $calls")
        val failures: MutableList<String> = mutableListOf()
        for (k: Int in calls.indices) {
            val engine = MediaPlayerEngine(context)
            val old = Recorder()
            val new = Recorder()
            engine.setListener(old)
            val seen = AtomicInteger()
            val fired = AtomicBoolean(false)
            AdvA9ShadowMediaPlayer.trace.set { _: String ->
                if (seen.getAndIncrement() == k && fired.compareAndSet(false, true)) {
                    engine.setVolume(0.75f)
                    engine.setLooping(!finalLooping)
                    engine.setVolume(finalVolume)
                    engine.setLooping(finalLooping)
                    engine.setListener(new)
                }
            }
            repeat(2) { load: Int ->
                runLoad(engine)
                AdvA9ShadowMediaPlayer.reset()
                val player: MediaPlayer = assertNotNull(engine.livePlayer)
                val shadow: AdvA9ShadowMediaPlayer = Shadow.extract(player)
                val volume: Float = Float.fromBits(shadow.leftVolumeBits.get())
                if (volume != finalVolume || player.isLooping != finalLooping) {
                    failures += "call #$k (${calls[k]}) load $load: volume $volume, looping ${player.isLooping}"
                }
                new.events.clear()
                shadow.infos.last().onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                if (new.events.toList() != listOf("buffering true")) failures += "call #$k load $load: new listener got ${new.events}"
            }
            assertTrue(fired.get(), "control: the change was made at call #$k")
            if (old.events.isNotEmpty()) failures += "call #$k: the replaced listener got ${old.events}"
            engine.release()
            letQueuedFreesRun(engine)
        }
        assertEquals(emptyList(), failures, "calls: $calls")
    }

    @Test
    fun `settings changed at any platform call reach this load and the next - quiet and looping`() = sweep(0.25f, true)

    @Test
    fun `settings changed at any platform call reach this load and the next - back to the defaults`() = sweep(1.0f, false)

    private companion object {
        const val URL: String = "https://example.test/settings-sweep-a9.mp3"
    }
}
