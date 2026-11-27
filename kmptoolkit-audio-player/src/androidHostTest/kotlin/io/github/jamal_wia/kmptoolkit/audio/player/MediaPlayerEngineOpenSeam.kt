package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import android.os.Looper
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer

/** A `MediaPlayer` shadow that counts how often each instance was released. */
@Implements(MediaPlayer::class)
class ReleaseCountingShadowMediaPlayer : ShadowMediaPlayer() {
    val releases: AtomicInteger = AtomicInteger()

    @Implementation(methodName = "release")
    override fun _release() {
        releases.incrementAndGet()
        super._release()
    }
}

/** How many times [this] player was released; the test must run with [ReleaseCountingShadowMediaPlayer]. */
internal fun MediaPlayer.releaseCount(): Int = (shadowOf(this) as ReleaseCountingShadowMediaPlayer).releases.get()

/** A two-latch handshake: the opener says it arrived ([entered]), the test lets it go on ([open]). */
internal class OpenGate {
    val entered: CountDownLatch = CountDownLatch(1)
    private val go: CountDownLatch = CountDownLatch(1)

    /** Lets the parked opener return. */
    fun open() = go.countDown()

    internal fun park() {
        entered.countDown()
        // A hard bound, so a test that fails before it opens the gate cannot leave a thread parked for good.
        check(go.await(PARK_BOUND_SECONDS, TimeUnit.SECONDS)) { "the open gate was never opened" }
    }

    private companion object {
        const val PARK_BOUND_SECONDS: Long = 30L
    }
}

/**
 * A scripted [SourceOpener] standing in for a `setDataSource` that blocks. Each `open` takes the next step; with no
 * step left it does the real open of [real].
 */
internal class ScriptedOpener(private val real: SourceOpener) : SourceOpener {
    private sealed interface Step {
        class ParkBefore(val gate: OpenGate) : Step
        class ParkAfter(val gate: OpenGate) : Step
        class Fail(val failure: Throwable) : Step
    }

    private val steps: ConcurrentLinkedQueue<Step> = ConcurrentLinkedQueue()
    val opens: AtomicInteger = AtomicInteger()

    /** The next open blocks on [gate] before it touches the platform, as a `setDataSource` that never returns. */
    fun parkNextBefore(gate: OpenGate) { steps += Step.ParkBefore(gate) }

    /** The next open does the real open, then blocks on [gate]: the window between `setDataSource` and the publish. */
    fun parkNextAfter(gate: OpenGate) { steps += Step.ParkAfter(gate) }

    /** The next open throws [failure]. */
    fun failNext(failure: Throwable) { steps += Step.Fail(failure) }

    override fun open(player: MediaPlayer, source: AudioSource) {
        opens.incrementAndGet()
        when (val step: Step? = steps.poll()) {
            null -> real.open(player, source)
            is Step.ParkBefore -> {
                step.gate.park()
                real.open(player, source)
            }
            is Step.ParkAfter -> {
                real.open(player, source)
                step.gate.park()
            }
            is Step.Fail -> throw step.failure
        }
    }
}

/**
 * Idles the main looper and yields real time until [condition] holds; fails after [bound]. For tests whose engine
 * answers from real threads.
 */
internal suspend fun pumpLooperUntil(what: String, bound: Duration = 20.seconds, condition: () -> Boolean) {
    // timing-hygiene-ignore: TH2 bound hang deadline of a wait for real threads and the platform looper, never asserted as a time
    val deadline = TimeSource.Monotonic.markNow() + bound
    while (true) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        if (deadline.hasPassedNow()) fail("timed out waiting for: $what")
        withContext(Dispatchers.Default) { delay(1L) }
    }
}

/**
 * Lets a free that the engine queued on its own IO view run before a test asserts that a handle was NOT freed, so the
 * check cannot pass only because the deferred free had not started yet. Bounded: a fixed number of looper turns with
 * real yields in between.
 */
internal suspend fun letQueuedFreesRun() {
    repeat(SETTLE_TURNS) {
        shadowOf(Looper.getMainLooper()).idle()
        // timing-hygiene-ignore: TH1 inject yields real time to the engine's IO threads, bounded by SETTLE_TURNS
        withContext(Dispatchers.Default) { delay(1L) }
    }
}

private const val SETTLE_TURNS: Int = 50
