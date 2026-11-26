package io.github.jamal_wia.kmptoolkit.smoke.audio

/** What one engine did in the smoke: it played a generated file to `Completed`, it was unavailable, or it failed. */
internal sealed interface EngineOutcome {
    object Passed : EngineOutcome
    object Unavailable : EngineOutcome
    class Failed(val reason: String) : EngineOutcome
}

/** The line the smoke prints and whether the process must fail. */
internal class Verdict(val line: String, val ok: Boolean)

/**
 * The verdict rules (plan 5.9): PASS when every engine passed; PASS-WITH-SKIP (<engines>) when some were unavailable and none
 * failed; FAIL on any failure; and, when [required] is set, a skip is a failure too.
 */
internal fun judge(outcomes: Map<String, EngineOutcome>, required: Boolean): Verdict {
    val failures: List<String> = outcomes.mapNotNull { (name: String, outcome: EngineOutcome) ->
        (outcome as? EngineOutcome.Failed)?.let { "$name: ${it.reason}" }
    }
    if (failures.isNotEmpty()) return Verdict("SMOKE-RESULT: FAIL ${failures.joinToString("; ")}", ok = false)
    val skipped: List<String> = outcomes.filterValues { it is EngineOutcome.Unavailable }.keys.toList()
    if (skipped.isEmpty()) return Verdict("SMOKE-RESULT: PASS", ok = true)
    if (required) {
        return Verdict("SMOKE-RESULT: FAIL required engines unavailable (${skipped.joinToString()})", ok = false)
    }
    return Verdict("SMOKE-RESULT: PASS-WITH-SKIP (${skipped.joinToString()})", ok = true)
}
