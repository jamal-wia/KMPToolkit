package io.github.jamal_wia.kmptoolkit.audio.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import platform.Foundation.NSDate
import platform.Foundation.NSTimeInterval
import platform.Foundation.timeIntervalSince1970

// Unit I round 3 helpers: a pumped run with a longer hang bound, for tests that cycle hundreds of real loads.

/** The hang bound of a long cycling test; every wait inside it is bounded by the smaller IOS_TEST_BOUND_SECONDS. */
internal const val LONG_BOUND_SECONDS: Double = 240.0

/** The wall clock, read only to enforce a hang bound; no assertion depends on how long anything took. */
private fun nowSecondsI3(): NSTimeInterval =
    // timing-hygiene-ignore: TH2 bound the only use of real time in these helpers is the hang bound of a bounded wait
    NSDate().timeIntervalSince1970

/** Like `runPumped`, with [boundSeconds] as the hang bound. Main (test) thread only. */
internal fun <T> runPumpedLong(boundSeconds: Double = LONG_BOUND_SECONDS, body: suspend CoroutineScope.() -> T): T {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val running: Deferred<T> = scope.async(block = body)
        val deadline: NSTimeInterval = nowSecondsI3() + boundSeconds
        while (!running.isCompleted && nowSecondsI3() < deadline) pumpMainOnce()
        check(running.isCompleted) { "The test body did not finish within $boundSeconds s" }
        return running.getCompleted()
    } finally {
        scope.cancel()
    }
}
