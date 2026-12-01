package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Round 4 (lexer-adversary), cost. Round 3 pinned linear time ("S8") and the KDoc bounds a chain at MAX_CHAIN_SEGMENTS only
 * "in the prefix and self-assignment forms"; the postfix and compound forms read the whole receiver chain backwards for EVERY
 * token that names a registered cell, so a chain `a.clock.clock. ... .clock++` of n segments costs n^2/2 token steps
 * (measured: 50 000 segments 5.4 s, 100 000 25.6 s, 200 000 90.7 s; the output is one hit). A hostile or generated one-line
 * file of a few hundred kB hangs `checkSyncHygiene`.
 */
class SyncHygieneScannerAdvS4SuspectS3Test {
    private val decl: String = "class F { @Volatile var clock = 0 }\n"

    private fun millis(chain: String, segments: Int): Long {
        val use: String = "fun g(a: Any) { a." + chain.repeat(segments) + "clock++ }\n"
        val t0: Long = System.nanoTime()
        SyncHygieneScanner.scanModule(listOf("commonMain/kotlin/p/F.kt" to decl, "commonMain/kotlin/p/U.kt" to use))
        return (System.nanoTime() - t0) / 1_000_000
    }

    private fun assertNearLinear(chain: String, small: Int) {
        millis(chain, 1000) // warm up
        val a: Long = maxOf(1, millis(chain, small))
        val b: Long = millis(chain, small * 4)
        println("PERF chain=[$chain] small=$small ms=$a big ms=$b")
        assertTrue(b < 1500 || b < a * 9, "chain [$chain]: $small segments took $a ms, ${small * 4} took $b ms (ratio ${b.toDouble() / a}, linear is 4)")
    }

    @Test
    fun `control a long chain of unregistered names is near linear`() = assertNearLinear("foo.", 20_000)

    @Test
    fun `a long postfix chain of registered names is near linear`() = assertNearLinear("clock.", 15_000)
}
