package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * The engine conformance suite of PLAN 6.2 against [MediaPlayerEngine] on Robolectric. A load that "never completes" is
 * a `setDataSource` parked on a latch through the open seam; a successful one is the shadow's media.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [ReleaseCountingShadowMediaPlayer::class])
class MediaPlayerEngineConformanceTest : PlaybackEngineContractTest() {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val gates: MutableList<OpenGate> = Collections.synchronizedList(mutableListOf())

    @Before
    fun registerMedia() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    /** Opens every gate so that no parked opener thread outlives its test. */
    @After
    fun openAllGates() {
        gates.forEach { it.open() }
    }

    private class EngineSubject(
        override val engine: MediaPlayerEngine,
        private val opener: ScriptedOpener,
        private val gates: MutableList<OpenGate>,
    ) : Subject {
        override val source: AudioSource = AudioSource.Remote(URL)

        override fun neverCompleteNextLoad() {
            opener.parkNextBefore(OpenGate().also { gates += it })
        }

        override fun failNextLoad() {
            opener.failNext(IOException("scripted open failure"))
        }
    }

    override fun newSubject(): Subject {
        val opener = ScriptedOpener(ContextSourceOpener(context))
        return EngineSubject(MediaPlayerEngine(context, opener), opener, gates)
    }

    override fun assertNothingLoaded(subject: Subject) {
        val engine: MediaPlayerEngine = (subject as EngineSubject).engine
        assertEquals(0L, engine.positionMs(), "the playhead survived the abandoned load")
        assertEquals(0L, engine.durationMs(), "a length survived the abandoned load")
        assertNull(engine.livePlayer, "a handle survived the abandoned load")
    }

    /**
     * The platform answers on the main looper and the open runs on a real thread, so a clause needs a pump beside it
     * and a real-time bound: [runTest] gives the bound, the launched loop gives the looper turns.
     */
    override fun runEngineTest(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = 120.seconds) {
        val pump: Job = launch {
            while (true) {
                shadowOf(Looper.getMainLooper()).idle()
                withContext(Dispatchers.Default) { delay(1L) }
            }
        }
        try {
            body()
        } finally {
            pump.cancel()
        }
    }

    private companion object {
        const val URL: String = "https://example.test/conformance.mp3"
    }
}
