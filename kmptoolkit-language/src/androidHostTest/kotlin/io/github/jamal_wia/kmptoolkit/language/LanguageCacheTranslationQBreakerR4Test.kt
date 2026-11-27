package io.github.jamal_wia.kmptoolkit.language

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Unit Q round 4 breaker (translation-equivalence, plan rows LA-1 and LA-2), written to run unchanged against the
 * pre-7.0.0 `@Volatile` fields (57be4132) and the 7.0.0 cells. Contract (KDoc of
 * [LocalizedApplicationResources.resourcesOf]): the resources follow the language the installed source reports; two
 * lookups under one locale serve one set of resources, and a lookup under another locale builds its own. The cache
 * remembers the last locale only, and it is keyed by the locale, never by the identity or the equality of the source.
 */
@RunWith(RobolectricTestRunner::class)
class LanguageCacheTranslationQBreakerR4Test {

    private val russian: AppLanguage = AppLanguage(code = "ru", isLtr = true)
    private val german: AppLanguage = AppLanguage(code = "de", isLtr = true)
    private lateinit var savedLocale: Locale
    private lateinit var counting: CountingContext

    private class CountingContext(base: Context) : ContextWrapper(base) {
        val built: AtomicInteger = AtomicInteger(0)

        override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
            built.incrementAndGet()
            return super.createConfigurationContext(overrideConfiguration)
        }
    }

    @Before
    fun setUp() {
        savedLocale = Locale.getDefault()
        counting = CountingContext(RuntimeEnvironment.getApplication().baseContext)
    }

    @After
    fun tearDown() {
        Locale.setDefault(savedLocale)
    }

    @Test
    fun theCacheServesOneResourcesObjectPerLocaleAndRemembersTheLastLocaleOnly() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom { russian }
        val first: android.content.res.Resources = resources.resourcesOf(counting)
        assertEquals(1, counting.built.get(), "first lookup builds once")
        assertSame(first, resources.resourcesOf(counting), "same locale, same resources object")
        assertEquals(1, counting.built.get(), "a hit builds nothing")

        resources.readLanguageFrom { german }
        val other: android.content.res.Resources = resources.resourcesOf(counting)
        assertNotSame(first, other, "another locale builds its own resources")
        assertEquals("de", other.configuration.locales[0].language)
        assertEquals(2, counting.built.get())

        resources.readLanguageFrom { russian }
        val back: android.content.res.Resources = resources.resourcesOf(counting)
        assertNotSame(first, back, "the cache keeps the last locale only: going back builds again")
        assertEquals("ru", back.configuration.locales[0].language)
        assertEquals(3, counting.built.get())
    }

    @Test
    fun replacingTheSourceWithAnotherOneForTheSameLanguageKeepsTheCache() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom { russian }
        val first: android.content.res.Resources = resources.resourcesOf(counting)
        repeat(20) {
            resources.readLanguageFrom { russian } // a new source object each time
            assertSame(first, resources.resourcesOf(counting), "the cache is keyed by locale, not by the source")
        }
        assertEquals(1, counting.built.get(), "no rebuild for a source swap that keeps the locale")
    }

    @Test
    fun noSourceServesTheBaseResourcesUntouchedAndBuildsNothing() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        assertSame(counting.resources, resources.resourcesOf(counting))
        assertEquals(0, counting.built.get())
    }
}
