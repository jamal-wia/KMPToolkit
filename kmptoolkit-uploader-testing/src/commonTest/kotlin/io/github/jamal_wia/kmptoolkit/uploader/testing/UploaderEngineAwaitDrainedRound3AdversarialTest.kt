package io.github.jamal_wia.kmptoolkit.uploader.testing

import io.github.jamal_wia.kmptoolkit.uploader.AttemptContext
import io.github.jamal_wia.kmptoolkit.uploader.AttemptResult
import io.github.jamal_wia.kmptoolkit.uploader.GiveUpPolicy
import io.github.jamal_wia.kmptoolkit.uploader.RetryPolicy
import io.github.jamal_wia.kmptoolkit.uploader.UploaderEngine
import io.github.jamal_wia.kmptoolkit.uploader.UploaderHandler
import io.github.jamal_wia.kmptoolkit.uploader.createUploaderEngine
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Round 3 (concurrency), real threads, real engine over [InMemoryUploaderStore]: an awaitDrained caller of an engine
 * closed mid-wait.
 *
 * The test is bounded by a real-time timeout and closes every engine in a finally.
 */
class UploaderEngineAwaitDrainedRound3AdversarialTest {

    private object QuickPolicy : RetryPolicy {
        override val maxDelayMillis: Long = 50L
        override val giveUp: GiveUpPolicy = GiveUpPolicy.Never
        override fun backoffMillis(attempts: Int): Long = 20L
    }

    private class SlowHandler(
        private val behave: suspend (AttemptContext, String) -> AttemptResult = { _, _ -> AttemptResult.Success },
    ) : UploaderHandler<String> {
        override val type: String = "adv.awaitdrained"
        override val retryPolicy: RetryPolicy = QuickPolicy
        val executed: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        override fun encodePayload(payload: String): String = payload
        override fun decodePayload(raw: String): String = raw
        override suspend fun execute(context: AttemptContext, payload: String): AttemptResult {
            val outcome: AttemptResult = behave(context, payload)
            if (outcome !is AttemptResult.Retry) executed.update { it + payload }
            yield()
            return outcome
        }
    }

    private fun scopeOf(job: Job): CoroutineScope = CoroutineScope(Dispatchers.Default + job)

    private fun realTest(seconds: Int = 90, body: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = (seconds + 10).seconds) { withContext(Dispatchers.Default) { withTimeout(seconds.seconds) { body() } } }

    @Test
    fun `an awaitDrained caller of an engine closed mid-wait is released at its timeout and sees a successor drain`() = realTest {
        val store = InMemoryUploaderStore()
        val gate = CompletableDeferred<Unit>()
        val handler = SlowHandler(behave = { _, p -> if (p == "slow") gate.await(); AttemptResult.Success })
        val jobA = Job()
        val jobB = Job()
        val a: UploaderEngine = createUploaderEngine(store, listOf(handler), scopeOf(jobA))
        try {
            a.start()
            a.enqueue(handler, "slow")
            val waiter: Deferred<Boolean> = async { a.awaitDrained(20.seconds) }
            delay(50)
            a.close() // the slow handler is cancelled with the engine
            val b: UploaderEngine = createUploaderEngine(store, listOf(handler), scopeOf(jobB))
            try {
                gate.complete(Unit)
                b.start()
                assertTrue(waiter.await(), "the old engine's waiter must see the successor drain the shared store")
            } finally {
                b.close()
            }
        } finally {
            a.close()
            jobA.cancel()
            jobB.cancel()
        }
    }
}
