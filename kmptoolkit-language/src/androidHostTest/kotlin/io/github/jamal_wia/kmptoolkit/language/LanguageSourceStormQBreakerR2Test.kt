package io.github.jamal_wia.kmptoolkit.language

import android.content.Context
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Unit Q round 2 breaker (contract-lawyer + concurrency-storm) against the round 1 holder fix of
 * [LocalizedApplicationResources.readLanguageFrom]. Contracts (KDoc): the source "is asked again on every
 * [LocalizedApplicationResources.resourcesOf] call"; "Safe to call from any thread"; the resources follow the most
 * recently installed source.
 */
@RunWith(RobolectricTestRunner::class)
class LanguageSourceStormQBreakerR2Test {

    private val languages: List<AppLanguage> = listOf(
        AppLanguage(code = "ru", isLtr = true),
        AppLanguage(code = "ar", isLtr = false),
        AppLanguage(code = "de", isLtr = true),
    )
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

    /** Every instance equals every other and nothing else about it is safe to ask. */
    private class HostileSource(private val answer: AppLanguage, private val calls: AtomicInteger) : () -> AppLanguage {
        override fun invoke(): AppLanguage {
            calls.incrementAndGet()
            return answer
        }
        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer source")
        override fun hashCode(): Int = throw IllegalStateException("hashCode of a consumer source")
        override fun toString(): String = throw IllegalStateException("toString of a consumer source")
    }

    @Test
    fun everyCallReturnsResourcesOfTheLanguageItsOwnSourceReadAnsweredWhileSourcesAreReplacedUnderneath() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        val answeredHere: ThreadLocal<String> = ThreadLocal.withInitial { "" }
        val stop: AtomicBoolean = AtomicBoolean(false)
        val checked: AtomicInteger = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            // Each installed source answers one language per call, remembered for the calling thread.
            fun source(language: AppLanguage): () -> AppLanguage = {
                answeredHere.set(language.code)
                language
            }
            resources.readLanguageFrom(source(languages[0]))
            // The replacements start only once every reader is calling: on a busy machine a short loop of replacements
            // could end before a reader thread had even started.
            val calling = CountDownLatch(4)
            val readers: List<Future<String?>> = List(4) {
                pool.submit(Callable<String?> {
                    var problem: String? = null
                    var first = true
                    while (!stop.get() && problem == null) {
                        val locale: String = resources.resourcesOf(base).configuration.locales[0].language
                        val asked: String = answeredHere.get()
                        if (locale != asked) problem = "the source answered '$asked' in this call, the resources served are '$locale'"
                        checked.incrementAndGet()
                        if (first) calling.countDown()
                        first = false
                    }
                    problem
                })
            }
            assertTrue(calling.await(60, TimeUnit.SECONDS), "control: every reader made a call")
            repeat(300) { round: Int ->
                resources.readLanguageFrom(source(languages[round % languages.size]))
            }
            stop.set(true)
            readers.forEach { reader: Future<String?> -> assertNull(reader.get(60, TimeUnit.SECONDS), "per-call consistency of the locale cache") }
            assertTrue(checked.get() > 0, "control: the readers made calls")
        } finally {
            stop.set(true)
            pool.shutdownNow()
        }
    }

    @Test
    fun aSourceWhoseEqualsHashCodeAndToStringThrowIsReadReplacedAndNeverAsked() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        val calls: AtomicInteger = AtomicInteger(0)
        val hostile: () -> AppLanguage = HostileSource(languages[1], calls)
        resources.readLanguageFrom(hostile)
        assertEquals("ar", resources.resourcesOf(base).configuration.locales[0].language, "control: the hostile source is read")
        assertEquals(1, calls.get(), "control: asked once per lookup")
        resources.readLanguageFrom(hostile) // the very same object: a real install, not a no-op
        resources.resourcesOf(base)
        assertEquals(2, calls.get(), "the same source installed again is still asked on every lookup")
        resources.readLanguageFrom { languages[0] }
        assertEquals("ru", resources.resourcesOf(base).configuration.locales[0].language, "a hostile source is replaced")
        assertEquals(2, calls.get(), "the replaced hostile source is never asked again")
    }

    @Test
    fun aSourceThatThrewFromItsReadCanBeReplacedAndTheNextLookupFollowsTheReplacement() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom { languages[0] }
        assertEquals("ru", resources.resourcesOf(base).configuration.locales[0].language, "control")
        resources.readLanguageFrom { throw IllegalStateException("the persisted language cannot be read yet") }
        val failure: Throwable? = runCatching { resources.resourcesOf(base) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException, "a throwing source surfaces its failure")
        resources.readLanguageFrom { languages[2] }
        assertEquals("de", resources.resourcesOf(base).configuration.locales[0].language, "the replacement is read after a failed read")
    }
}
