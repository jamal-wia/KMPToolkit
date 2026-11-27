package io.github.jamal_wia.kmptoolkit.audio.player

import java.lang.ref.WeakReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit P round 4, `resource-starvation`, SUSPECT P4-CANCELLED-CALLER.
 *
 * Sentence: `AudioPlayer.prepare` "If the calling coroutine is cancelled mid-load, the partially loaded source is discarded, the
 * state returns to Idle ... so a LaunchedEffect or a scoped launch that goes away leaves no half-open native handle behind", and
 * the `unload` KDoc for a player "meant to outlive the screens that use it": a player that outlives its callers must not keep
 * them alive. Needs `TrackedEngineAdvP4` of AudioPlayerReachabilityAdvP4Test (same package, jvmTest).
 */
class AudioPlayerCancelledCallerRetainedSuspectsAdvP4Test {

    private class CallerMarker : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<CallerMarker>
    }

    private fun cancelledCaller(player: AudioPlayer): WeakReference<CallerMarker> = runBlocking {
        val marker = CallerMarker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + marker)
        val job: Job = scope.launch { player.prepare(AudioSource.File("/m/hang")) }
        withTimeout(10.seconds) { while (player.stateFlow.value != PlayerState.Preparing) yield() }
        job.cancel()
        job.join()
        scope.coroutineContext[Job]?.cancel()
        WeakReference(marker)
    }

    private fun collected(ref: WeakReference<*>): Boolean {
        // timing-hygiene-ignore: TH2 bound the garbage-collection loops with a hang bound that fails with its own message
        val started = TimeSource.Monotonic.markNow()
        while (ref.get() != null && started.elapsedNow() < 10.seconds) System.gc()
        return ref.get() == null
    }

    @Test
    fun `a player that outlives a cancelled caller does not keep that caller reachable`() {
        val engine = TrackedEngineAdvP4()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = 60.seconds), Dispatchers.Default)
        val marker: WeakReference<CallerMarker> = cancelledCaller(player)
        assertEquals(PlayerState.Idle, player.stateFlow.value, "control: the cancelled prepare left Idle")
        val retained: Boolean = !collected(marker)
        // Control: the very same caller IS collectable once the player drops its last load (unload), so the check can pass.
        player.unload()
        assertTrue(collected(marker), "control: after unload the caller must be collectable")
        player.release()
        assertTrue(!retained, "the player kept the cancelled caller's coroutine (and its whole context) reachable until the next unload or prepare")
    }
}
