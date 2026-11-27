package io.github.jamal_wia.kmptoolkit.language

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * AppLanguageHolder.setLanguage KDoc: "Concurrent calls are serialized - each one's platform side effect, state update and
 * callback run as one step - so the language in force on the platform, languageFlow and the last value handed to
 * onLanguageChanged always agree: whichever call runs last wins all three." A platform step or a persistence callback that
 * throws is a failure of one step; it must not keep the lock (a later call from another thread still runs) and must not
 * leave the three disagreeing for the calls after it.
 */
class HolderThrowingStepsQBreakerR6Test {

    private val french = AppLanguage(code = "fr", isLtr = true)
    private val german = AppLanguage(code = "de", isLtr = true)
    private val arabic = AppLanguage(code = "ar", isLtr = false)

    // A scope of its own, not a child of runBlocking: a call blocked on a lock that was never released must fail the test
    // at the timeout instead of keeping runBlocking waiting for it.
    private val detached: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun <T> onOtherThread(block: () -> T): T = runBlocking {
        withTimeout(15_000) { detached.async { block() }.await() }
    }

    @Test
    fun `a platform effect that throws once does not keep the lock and the next call agrees with the platform`() {
        val applied: MutableList<AppLanguage> = mutableListOf()
        val persisted: MutableList<AppLanguage> = mutableListOf()
        var failNext = false
        val holder: AppLanguageHolder = createAppLanguageHolder(
            initialLanguage = french,
            onLanguageChanged = { persisted += it },
            applyGlobally = { language: AppLanguage ->
                if (failNext) {
                    failNext = false
                    throw IllegalStateException("the platform refused the locale")
                }
                applied += language
            },
        )
        failNext = true
        val first: Result<Unit> = runCatching { holder.setLanguage(german) }
        assertTrue(first.isFailure, "control: the throwing step was really reached")
        assertEquals(french, holder.language, "a failed step must not publish its language")
        assertTrue(persisted.isEmpty(), "a failed step must not persist its language: $persisted")

        onOtherThread { holder.setLanguage(arabic) }

        assertEquals(arabic, holder.language)
        assertEquals(arabic, applied.last(), "platform and holder disagree after a later call")
        assertEquals(listOf(arabic), persisted)
    }

    @Test
    fun `a persistence callback that throws does not keep the lock and later calls stay in agreement`() {
        val applied: MutableList<AppLanguage> = mutableListOf()
        val persisted: MutableList<AppLanguage> = mutableListOf()
        var failNext = false
        val holder: AppLanguageHolder = createAppLanguageHolder(
            initialLanguage = french,
            onLanguageChanged = { language: AppLanguage ->
                persisted += language
                if (failNext) {
                    failNext = false
                    throw IllegalStateException("disk full")
                }
            },
            applyGlobally = { applied += it },
        )
        failNext = true
        val first: Result<Unit> = runCatching { holder.setLanguage(german) }
        assertTrue(first.isFailure, "control: the throwing callback was really reached")
        assertEquals(german, holder.language, "the language is in force even though persisting it failed")

        onOtherThread { holder.setLanguage(arabic) }

        assertEquals(arabic, holder.language)
        assertEquals(arabic, applied.last())
        assertEquals(arabic, persisted.last(), "the last value handed to onLanguageChanged is not the last call's")
    }
}
