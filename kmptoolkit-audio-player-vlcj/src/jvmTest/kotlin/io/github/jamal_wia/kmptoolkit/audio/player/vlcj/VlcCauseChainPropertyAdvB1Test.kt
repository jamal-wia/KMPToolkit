package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Adversarial round 1, unit B, character catalogue. KDoc of `mapVlcFailure`: "no video type reaches a consumer, neither as
 * the error nor anywhere in its cause chain", for any chain (loops included), and a chain without a video type "passes
 * unchanged". Seeded random chains of plain and video links, some looping back to an earlier link.
 */
class VlcCauseChainPropertyAdvB1Test {

    private fun video(index: Int, kind: Int): Throwable =
        if (kind % 2 == 0) VideoPlayerReleasedException() else VlcPlaybackException("v$index")

    private fun chain(random: Random, length: Int, videoShare: Int, loops: Boolean): List<Throwable> {
        val nodes: List<Throwable> = List(length) { index: Int ->
            if (random.nextInt(100) < videoShare) video(index, random.nextInt(2)) else IllegalStateException("p$index")
        }
        for (index in 0 until length - 1) nodes[index].initCause(nodes[index + 1])
        if (loops && length > 1) nodes[length - 1].initCause(nodes[random.nextInt(length - 1)])
        return nodes
    }

    private fun walk(head: Throwable, seed: Long): List<Throwable> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val out: MutableList<Throwable> = mutableListOf()
        var current: Throwable? = head
        while (current != null && seen.add(current)) {
            out += current
            assertTrue(out.size <= 400, "seed=$seed the mapped chain is unbounded")
            current = current.cause
        }
        return out
    }

    @Test
    fun `random chains leave no video type and plain chains pass as the same instance`() {
        val seed = 0xB1CA7L
        val random = Random(seed)
        var changed = 0
        var untouched = 0
        repeat(600) { round: Int ->
            val length: Int = 1 + random.nextInt(40)
            val videoShare: Int = listOf(0, 0, 10, 50, 100)[random.nextInt(5)]
            val loops: Boolean = random.nextBoolean()
            val nodes: List<Throwable> = chain(random, length, videoShare, loops)
            val head: Throwable = nodes[0]
            val hadVideo: Boolean = walk(head, seed).any { it.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video") }
            val mapped: Throwable = mapVlcFailure(head)
            val names: List<String> = walk(mapped, seed).map { it.javaClass.name }
            assertTrue(
                names.none { it.startsWith("io.github.jamal_wia.kmptoolkit.video") },
                "seed=$seed round=$round length=$length share=$videoShare loops=$loops leaked: $names",
            )
            if (!hadVideo) {
                untouched++
                assertTrue(mapped === head, "seed=$seed round=$round a chain without a video type was rewritten")
            } else {
                changed++
            }
        }
        // controls: both populations were exercised, so neither assertion above was vacuous
        assertTrue(changed > 50 && untouched > 50, "seed=$seed changed=$changed untouched=$untouched")
    }
}
