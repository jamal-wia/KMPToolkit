package io.github.jamal_wia.kmptoolkit.smoke.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VerdictTest {
    @Test
    fun everyEnginePassedIsPass() {
        val verdict: Verdict = judge(mapOf("javafx" to EngineOutcome.Passed, "vlcj" to EngineOutcome.Passed), required = false)
        assertEquals("SMOKE-RESULT: PASS", verdict.line)
        assertTrue(verdict.ok)
    }

    @Test
    fun anUnavailableEngineIsPassWithSkipNamingIt() {
        val verdict: Verdict = judge(mapOf("javafx" to EngineOutcome.Passed, "vlcj" to EngineOutcome.Unavailable), required = false)
        assertEquals("SMOKE-RESULT: PASS-WITH-SKIP (vlcj)", verdict.line)
        assertTrue(verdict.ok)
    }

    @Test
    fun requiredTurnsASkipIntoAFailure() {
        val verdict: Verdict = judge(mapOf("javafx" to EngineOutcome.Passed, "vlcj" to EngineOutcome.Unavailable), required = true)
        assertTrue(verdict.line.startsWith("SMOKE-RESULT: FAIL"))
        assertFalse(verdict.ok)
    }

    @Test
    fun aFailureWinsOverASkipAndOverPass() {
        val verdict: Verdict = judge(
            mapOf("javafx" to EngineOutcome.Failed("no Completed"), "vlcj" to EngineOutcome.Unavailable),
            required = false,
        )
        assertEquals("SMOKE-RESULT: FAIL javafx: no Completed", verdict.line)
        assertFalse(verdict.ok)
    }
}
