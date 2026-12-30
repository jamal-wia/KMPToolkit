package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * A stuck platform open blocks exactly one thread, and only until the platform returns: a released engine holds nothing
 * (`PlaybackEngine.release` and the platform notes).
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

    /** Worker threads that are inside a parked platform open right now (an `OpenGate.park` frame on their stack; the name of an internal function carries a module suffix, so it is matched by prefix). */
    private fun blockedInPlatform(): Int = Thread.getAllStackTraces().count { (thread: Thread, stack: Array<StackTraceElement>) ->
        thread.name.startsWith("DefaultDispatcher-worker") &&
            stack.any { it.className == OpenGate::class.java.name && it.methodName.startsWith("park") }
    }

    @Test
    fun `a stuck open blocks one thread only until the platform returns`() = runBlocking {
        val gate = OpenGate()
        val scripted = ScriptedOpener(ContextSourceOpener(context))
        scripted.parkNextBefore(gate)
        val engine = MediaPlayerEngine(context, scripted)
        val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("the open parked") { scripted.opens.get() == 1 }
        pumpLooperUntil("the stuck open is visible as one thread blocked in the platform") { blockedInPlatform() == 1 }
        job.cancelAndJoin()
        engine.release()
        engine.dispose()
        gate.open()
        pumpLooperUntil("the orphan freed its handle") {
            created.isNotEmpty() && created.all { p: MediaPlayer -> Shadow.extract<AdvA4ShadowMediaPlayer>(p).releases.get() == 1 }
        }
        pumpLooperUntil("no thread still blocked in the platform") { blockedInPlatform() == 0 }
        letQueuedFreesRun(engine)
        assertEquals(0, created.count { p -> Shadow.extract<AdvA4ShadowMediaPlayer>(p).releases.get() != 1 })
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a4-threads.mp3"
    }
}
