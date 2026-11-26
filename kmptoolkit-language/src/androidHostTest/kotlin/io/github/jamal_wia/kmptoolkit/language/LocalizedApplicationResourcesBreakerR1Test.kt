package io.github.jamal_wia.kmptoolkit.language

import android.content.Context
import android.content.res.Resources
import org.robolectric.RuntimeEnvironment
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertSame
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Breaker round 1 of group SYNC-2 (ticket 7.0.0, plan rows LA-1, LA-2): the language source and the resources cache of
 * [LocalizedApplicationResources] moved from `@Volatile` fields to state cells. A cell drops a write `equals` to the
 * value it holds, and two bound callable references to the same receiver (`holder::current`) are equal. Contract (KDoc
 * of [LocalizedApplicationResources.readLanguageFrom] and [LocalizedApplicationResources.resourcesOf]): the resources
 * follow the language the most recently installed source answers NOW; the cache is only an optimisation.
 */
@RunWith(RobolectricTestRunner::class)
class LocalizedApplicationResourcesBreakerR1Test {

    private class Holder(var language: AppLanguage) {
        fun current(): AppLanguage = language
    }

    private val russian: AppLanguage = AppLanguage(code = "ru", isLtr = true)
    private val arabic: AppLanguage = AppLanguage(code = "ar", isLtr = false)
    private val french: AppLanguage = AppLanguage(code = "fr", isLtr = true)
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

    private fun Resources.language(): String = configuration.locales[0].language

    @Test
    fun `re-installing an equal callable reference keeps following its holder`() {
        val holder: Holder = Holder(russian)
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom(holder::current)
        assertEquals("ru", resources.resourcesOf(base).language(), "control: the first source applies")
        resources.readLanguageFrom(holder::current) // equal to the installed one: the cell stores nothing
        holder.language = arabic
        assertEquals("ar", resources.resourcesOf(base).language(), "the resources follow the holder after an equal re-install")
    }

    @Test
    fun `A then B then an A equal to the first wins over B`() {
        val first: Holder = Holder(russian)
        val second: Holder = Holder(arabic)
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom(first::current)
        assertEquals("ru", resources.resourcesOf(base).language())
        resources.readLanguageFrom(second::current)
        assertEquals("ar", resources.resourcesOf(base).language())
        resources.readLanguageFrom(first::current) // equal to the FIRST install, not to the current one
        assertEquals("ru", resources.resourcesOf(base).language(), "the most recent install wins")
        first.language = french
        assertEquals("fr", resources.resourcesOf(base).language(), "and it is read on every call")
    }

    @Test
    fun `the cache serves one resources object per locale and replaces it on every change`() {
        val holder: Holder = Holder(russian)
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom(holder::current)
        val ru: Resources = resources.resourcesOf(base)
        assertSame(ru, resources.resourcesOf(base), "control: the same locale is served from the cache")
        repeat(20) { round: Int ->
            holder.language = if (round % 2 == 0) arabic else russian
            val expected: String = requireNotNull(holder.language.code)
            assertEquals(expected, resources.resourcesOf(base).language(), "round $round")
            val served: Resources = resources.resourcesOf(base)
            assertSame(served, resources.resourcesOf(base), "round $round: the new locale was cached")
        }
    }
}
