package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: a `prepare` that passed its "not released" check, with `release()` completing before it registered its
 * load, and whose caller is cancelled. `PlaybackEngine.dispose`: "Called exactly once, from `AudioPlayer.release()`,
 * after the last [release] ...; nothing is called afterwards". The window is real between threads (found by a thread
 * storm); here it is forced on one thread: the caller's context runs `release()` when `prepare` asks it for its `Job`,
 * which is the step between the check and the registration.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerLateCancelledPrepareAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private class DisposeWatchingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var disposed: Boolean = false
        val afterDispose: MutableList<String> = mutableListOf()

        override fun release() {
            if (disposed) afterDispose += "release"
            inner.release()
        }

        override fun dispose() {
            disposed = true
            inner.dispose()
        }
    }

    private class OnJobLookup(private val action: () -> Unit) : CoroutineContext.Element {
        private object Key : CoroutineContext.Key<OnJobLookup>

        var armed: Boolean = true

        override val key: CoroutineContext.Key<*> get() = Key

        @Suppress("UNCHECKED_CAST")
        override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? {
            if (key == Job && armed) {
                armed = false
                action()
            }
            return if (key == Key) this as E else null
        }
    }

    @Test
    fun `a cancelled prepare that lost the race with release does not touch the disposed engine`() = runTest(timeout = 60.seconds) {
        val engine = DisposeWatchingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        val caller: Job = Job().apply { cancel() }
        val probe = OnJobLookup { player.release() }
        var finished = 0
        suspend { player.prepare(source) }.startCoroutine(Continuation(caller + probe) { finished++ })
        runCurrent()
        assertEquals(false, probe.armed, "control: release ran between the check and the registration")
        assertEquals(true, engine.disposed, "control: the release disposed the engine")
        assertEquals(1, finished, "control: the prepare finished")
        assertEquals(emptyList(), engine.afterDispose, "engine calls after dispose")
    }
}
