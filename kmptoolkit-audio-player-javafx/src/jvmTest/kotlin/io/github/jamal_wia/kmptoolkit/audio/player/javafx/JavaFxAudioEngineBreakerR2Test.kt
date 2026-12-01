package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import java.io.FileNotFoundException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * Breaker round 2 of group grp-f (`kmptoolkit-audio-player-javafx`, ticket 7.0.0): attacks the round-1 fix of F-1, the
 * cause-chain cleaner `withoutVideoTypes` behind `mapJavaFxFailure`. The contract (plan 3.7 and 6.3) is absolute: no
 * throwable whose class lies under `io.github.jamal_wia.kmptoolkit.video` anywhere in the chain of a mapped failure.
 * The cleaner's own KDoc promises that a "longer or cyclic chain is cut" at its depth cap, so a video type beyond the
 * cap, or one reached again through a cycle, must not survive the cut.
 */
class JavaFxAudioEngineBreakerR2Test {

    private fun fxThreadUnresponsive(): Throwable =
        Class.forName("$VIDEO_JAVAFX.FxThreadUnresponsiveException")
            .getDeclaredConstructor(String::class.java)
            .newInstance("The JavaFX application thread did not respond within 10 s") as Throwable

    private fun videoRuntimeUnavailable(cause: Throwable): JavaFxVideoPlayerException.RuntimeUnavailable =
        JavaFxVideoPlayerException.RuntimeUnavailable::class.java
            .getDeclaredConstructor(Throwable::class.java)
            .newInstance(cause)

    /** Every video class in the chain, cycle-safe (identity), with no depth limit of its own. */
    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            val name: String = current.javaClass.name
            if (name.startsWith(VIDEO_ROOT)) leaked += name
            current = current.cause
        }
        return leaked
    }

    /**
     * Defect class: the depth cap returns a non-video throwable unchanged, together with its untouched cause chain.
     * Seventeen plain wrappers over a video cause put the video type one link past the cap (16), so it survives.
     * Red while the cap keeps a non-video link's original cause.
     */
    @Test
    fun `a video type below the depth cap is still removed from the chain`() {
        var chain: Throwable = fxThreadUnresponsive()
        repeat(WRAPPERS) { index: Int -> chain = IllegalStateException("wrapper $index", chain) }
        assertEquals(1, videoTypesInChain(chain).size, "control: the input carries one video type")
        val mapped: Throwable = mapJavaFxFailure(chain)
        assertEquals(emptyList(), videoTypesInChain(mapped), "video types left in the chain of $mapped")
    }

    /**
     * Defect class: a cyclic cause chain. A plain throwable whose cause is a video exception whose cause is that plain
     * throwable again: the cleaner alternates down to its cap, returns the plain link there unchanged, and with it the
     * cycle back into the original video exception.
     */
    @Test
    fun `a cyclic cause chain through a video type is cut without the video type`() {
        val plain = IllegalStateException("outer")
        val video: Throwable = videoRuntimeUnavailable(plain)
        plain.initCause(video)
        assertEquals(1, videoTypesInChain(plain).size, "control: the cycle holds one video type")
        val mapped: Throwable = mapJavaFxFailure(plain)
        assertEquals(emptyList(), videoTypesInChain(mapped), "video types left in the chain of $mapped")
    }

    /**
     * The other direction of the same rule: the cleaner must not touch what has no video type in it. A typed
     * platform failure (`FileNotFoundException`) with a long non-video chain passes as the same instance, so the consumer
     * still sees the documented type.
     */
    @Test
    fun `a long chain without a video type passes as the same instance`() {
        var cause: Throwable = IllegalArgumentException("root")
        repeat(WRAPPERS + 4) { index: Int -> cause = IllegalStateException("link $index", cause) }
        val missing = FileNotFoundException("no such file")
        missing.initCause(cause)
        assertSame(missing, mapJavaFxFailure(missing))
    }

    /** The audio typed error survives a video cause one level down: the type the docs promise is kept. */
    @Test
    fun `a runtime failure whose cause wraps a video type stays the audio RuntimeUnavailable`() {
        val mapped: Throwable =
            mapJavaFxFailure(videoRuntimeUnavailable(IllegalStateException("start failed", fxThreadUnresponsive())))
        assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(mapped)
        assertEquals(emptyList(), videoTypesInChain(mapped), "video types left in the chain of $mapped")
    }

    private companion object {
        const val WRAPPERS: Int = 17
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
        const val VIDEO_JAVAFX: String = "io.github.jamal_wia.kmptoolkit.video.player.javafx"
    }
}
