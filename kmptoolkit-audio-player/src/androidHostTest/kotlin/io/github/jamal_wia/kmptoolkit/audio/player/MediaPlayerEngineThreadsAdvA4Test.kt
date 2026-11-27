package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 4, process-wide thread count across many engines: the engine's open scope is a view of the shared IO pool, so an
 * engine owns no threads of its own. Claim checked ("a released engine holds nothing", PlaybackEngine release / platform
 * notes): idle engines cost no threads, and a stuck open costs exactly one thread until the platform returns, whatever
 * the number of engines that were created and released before.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA4ShadowMediaPlayer::class])
class MediaPlayerEngineThreadsAdvA4Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA4ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.addIfAbsent(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA4ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun workers(): Int = Thread.getAllStackTraces().keys.count { it.name.startsWith("DefaultDispatcher-worker") }

    private suspend fun stuckWave(engines: Int): Int {
        val gate = OpenGate()
        val jobs: MutableList<Job> = mutableListOf()
        val all: MutableList<MediaPlayerEngine> = mutableListOf()
        val openers: MutableList<ScriptedOpener> = mutableListOf()
        val peak: Int = kotlinx.coroutines.coroutineScope {
            repeat(engines) {
                val scripted = ScriptedOpener(ContextSourceOpener(context))
                scripted.parkNextBefore(gate)
                val engine = MediaPlayerEngine(context, scripted)
                all += engine
                openers += scripted
                jobs += launch(Dispatchers.Default, start = CoroutineStart.DEFAULT) { engine.load(AudioSource.Remote(URL)) }
            }
            pumpLooperUntil("all $engines opens parked") { openers.all { it.opens.get() == 1 } }
            val seen: Int = workers()
            jobs.forEach { it.cancelAndJoin() }
            all.forEach { it.release(); it.dispose() }
            gate.open()
            pumpLooperUntil("orphans freed their handles") { created.isNotEmpty() && created.all { p: MediaPlayer -> (org.robolectric.shadow.api.Shadow.extract<AdvA4ShadowMediaPlayer>(p)).releases.get() == 1 } }
            seen
        }
        return peak
    }

    @Test
    fun `many engines cost threads only while an open is stuck and reuse them afterwards`() = runBlocking {
        val baseline: Int = workers()
        // idle churn: 600 engines, each loaded and released, must not pile up threads
        repeat(600) {
            val engine = MediaPlayerEngine(context)
            val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("churn load") { job.isCompleted }
            engine.release()
            engine.dispose()
        }
        val afterChurn: Int = workers()
        assertTrue(afterChurn - baseline <= CHURN_SLACK, "idle churn grew the worker threads from $baseline to $afterChurn")

        created.clear()
        val firstPeak: Int = stuckWave(WAVE)
        assertTrue(firstPeak - afterChurn >= WAVE / 2, "control: $WAVE stuck opens must be visible as threads ($afterChurn -> $firstPeak)")
        created.clear()
        val secondPeak: Int = stuckWave(WAVE)
        assertTrue(
            secondPeak <= firstPeak + CHURN_SLACK,
            "a second wave of $WAVE stuck opens on fresh engines must reuse the threads the first wave left: $firstPeak -> $secondPeak",
        )
        assertEquals(0, created.count { p -> org.robolectric.shadow.api.Shadow.extract<AdvA4ShadowMediaPlayer>(p).releases.get() != 1 })
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a4-threads.mp3"
        const val WAVE: Int = 60
        const val CHURN_SLACK: Int = 12
    }
}
