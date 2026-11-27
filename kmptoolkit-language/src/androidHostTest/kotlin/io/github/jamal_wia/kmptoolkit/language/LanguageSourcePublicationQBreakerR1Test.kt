package io.github.jamal_wia.kmptoolkit.language

import android.content.Context
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Unit Q round 1 breaker (publication order, plan rows LA-1 and LA-2). Contract (KDoc of
 * [LocalizedApplicationResources.resourcesOf]): safe from any thread, and the resources follow the most recently
 * installed source. A source installed on one thread must be the one a lookup that starts afterwards on another thread
 * uses, and the per-locale cache must never serve resources of another locale, whichever thread filled it.
 */
@RunWith(RobolectricTestRunner::class)
class LanguageSourcePublicationQBreakerR1Test {

    private val russian: AppLanguage = AppLanguage(code = "ru", isLtr = true)
    private val arabic: AppLanguage = AppLanguage(code = "ar", isLtr = false)
    private val german: AppLanguage = AppLanguage(code = "de", isLtr = true)
    private lateinit var savedLocale: Locale
    private lateinit var base: Context

    @Before
    fun setUp() {
        savedLocale = Locale.getDefault()
        base = RuntimeEnvironment.getApplication().baseContext
    }

    @After
    fun tearDown() {
        Locale.setDefault(savedLocale)
    }

    @Test
    fun aSourceInstalledHereIsTheOneAWorkerThreadReadsNext() {
        val seed: Long = 20_261_127L
        val random: Random = Random(seed)
        val choices: List<AppLanguage> = listOf(russian, arabic, german)
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        val worker = Executors.newSingleThreadExecutor()
        try {
            var previous: String? = null
            repeat(60) { round: Int ->
                val language: AppLanguage = choices[random.nextInt(choices.size)]
                resources.readLanguageFrom { language } // a new lambda each round, never equal to the one before
                val here: String = resources.resourcesOf(base).configuration.locales[0].language
                val there: String = worker.submit(Callable { resources.resourcesOf(base).configuration.locales[0].language })
                    .get(10, TimeUnit.SECONDS)
                assertEquals(language.code, here, "seed=$seed round=$round: the installing thread follows the new source (previous=$previous)")
                assertEquals(language.code, there, "seed=$seed round=$round: the worker thread follows the new source (previous=$previous)")
                previous = language.code
            }
        } finally {
            worker.shutdownNow()
        }
    }
}
