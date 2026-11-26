package io.github.jamal_wia.kmptoolkit.smoke.audio

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Breaker tests, review round 1 of grp-h. Plan 5.9 step 5: PASS when every available engine passed, PASS-WITH-SKIP when
 * ONE was unavailable, "and fails otherwise". A run in which no engine played anything proves only that the jars resolved,
 * not that the published engines run, so it must not leave the gate green.
 */
class VerdictBreakerR1Test {
    @Test
    fun noEngineAvailableIsNotAPass() {
        val verdict: Verdict = judge(
            mapOf("javafx" to EngineOutcome.Unavailable, "vlcj" to EngineOutcome.Unavailable),
            required = false,
        )
        assertFalse(verdict.ok, "nothing was played, yet the smoke is green: ${verdict.line}")
        assertTrue(verdict.line.startsWith("SMOKE-RESULT: FAIL"), verdict.line)
    }

    @Test
    fun anEmptyRunIsNotAPass() {
        val verdict: Verdict = judge(emptyMap(), required = false)
        assertFalse(verdict.ok, "no engine was judged at all, yet the smoke is green: ${verdict.line}")
        assertTrue(verdict.line.startsWith("SMOKE-RESULT: FAIL"), verdict.line)
    }

    @Test
    fun aSkipNextToAPassStaysPassWithSkip() {
        // Guard for the fix: the one-engine skip the plan allows must stay green.
        val verdict: Verdict = judge(
            mapOf("javafx" to EngineOutcome.Passed, "vlcj" to EngineOutcome.Unavailable),
            required = false,
        )
        assertTrue(verdict.ok, verdict.line)
        assertTrue(verdict.line == "SMOKE-RESULT: PASS-WITH-SKIP (vlcj)", verdict.line)
    }
}
