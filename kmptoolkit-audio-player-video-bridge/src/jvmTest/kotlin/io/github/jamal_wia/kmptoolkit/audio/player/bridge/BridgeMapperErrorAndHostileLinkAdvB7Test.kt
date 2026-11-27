package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 7, unit B, character contract-lawyer (both tests were written to kill hand mutants that survived
 * the whole `bridge.*` package: `catch (fault: Exception)` in the forwarder, and a `HashSet` instead of an identity
 * set in `findInterrupt`).
 *
 * Sentences (`videoBackedPlaybackEngine` KDoc): "`mapFailure` ... must not throw (when it does, what it threw is
 * reported instead, through the listener and from `load` alike, so a video type never reaches the audio side)"; "a
 * loader's own InterruptedException becomes the failure it is and goes through the mapper" (source comment of
 * `lookUpAsset`), and the cause walk is "Bounded by identity like Throwable.printStackTrace".
 */
class BridgeMapperErrorAndHostileLinkAdvB7Test {

    /** An interrupt whose equality and hash code cannot be asked: only identity may be used on it. */
    private class UnaskableInterrupt : InterruptedException("loader was interrupted") {
        override fun hashCode(): Int = throw IllegalStateException("hashCode of a cause link was asked")
        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a cause link was asked")
    }

    private class ThrowingInterruptLoader(val interrupt: InterruptedException) : ClassLoader(null) {
        override fun getResource(name: String): URL? = throw interrupt
    }

    @Test
    fun `a mapper that throws an Error is reported through the listener not onto the reporting thread`() {
        val video = ScriptedVideoEngine()
        val broken = AssertionError("mapper broke")
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { _: Throwable -> throw broken })
        val listener = RecordingListener()
        engine.setListener(listener)

        video.current!!.onFailed(IllegalStateException("engine broke"))

        assertEquals(1, listener.failures.size, "the failure was not reported")
        assertSame(broken, listener.failures.single(), "what the mapper threw must be what is reported")
    }

    @Test
    fun `a mapper that throws an Error is what load throws`() {
        val video = ScriptedVideoEngine().also { it.onLoad = { throw IllegalStateException("bad file") } }
        val broken = AssertionError("mapper broke")
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { _: Throwable -> throw broken })

        val thrown: AssertionError = assertFailsWith<AssertionError> {
            runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.File("/tmp/none/a.mp3")) } }
        }
        // kotlinx stack-trace recovery may hand back a copy whose cause is the original
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === broken }, "what the mapper threw is not what load threw: $thrown")
    }

    @Test
    fun `a loader interrupt whose hashCode and equals throw still reaches the mapper as itself`() {
        val interrupt = UnaskableInterrupt()
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = ThrowingInterruptLoader(interrupt))

        val thrown: Mapped = assertFailsWith<Mapped> {
            runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(AudioSource.Asset("a.mp3")) } }
        }
        assertSame(interrupt, thrown.original, "the cause walk asked an unaskable link for its hash code")
        // control: the same loader with an askable interrupt takes the same path and is mapped the same way
        val plain = InterruptedException("plain")
        val control: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = ThrowingInterruptLoader(plain))
        val mapped: Mapped = assertFailsWith<Mapped> {
            runBlocking { withTimeout(HANG_BOUND_MS) { control.load(AudioSource.Asset("a.mp3")) } }
        }
        assertIs<InterruptedException>(mapped.original)
        assertTrue(mapped.original === plain, "control: an interrupt thrown by a loader is mapped as itself")
    }
}
