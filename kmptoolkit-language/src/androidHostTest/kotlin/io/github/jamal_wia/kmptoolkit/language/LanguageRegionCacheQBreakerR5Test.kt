package io.github.jamal_wia.kmptoolkit.language

import android.content.res.Resources
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Unit Q round 5 breaker (catalogue, plan rows LA-1 and LA-2). Contract ([LocalizedApplicationResources.resourcesOf]
 * KDoc): the resources are "resolved under the chosen in-app language". Two languages that differ only by region or script
 * are two chosen languages: the resources of the first must not be served for the second. The cache is keyed by the whole
 * locale. Found as a surviving hand mutant (a cache keyed by the language subtag alone passed every earlier test, which only
 * switched between unrelated languages).
 */
@RunWith(RobolectricTestRunner::class)
class LanguageRegionCacheQBreakerR5Test {

    private fun localeOf(resources: Resources): Locale = resources.configuration.locales[0]

    @Test
    fun aRegionOfTheSameLanguageIsServedItsOwnResources() {
        val holder = LocalizedApplicationResources()
        val base = RuntimeEnvironment.getApplication().baseContext
        var chosen: AppLanguage = AppLanguage(code = "pt-BR", isLtr = true)
        holder.readLanguageFrom { chosen }

        val brazil: Resources = holder.resourcesOf(base)
        assertEquals(Locale.forLanguageTag("pt-BR"), localeOf(brazil), "control: the first lookup serves the chosen region")
        assertSame(brazil, holder.resourcesOf(base), "control: the same language is served from the cache")

        chosen = AppLanguage(code = "pt-PT", isLtr = true)
        val portugal: Resources = holder.resourcesOf(base)
        assertEquals(Locale.forLanguageTag("pt-PT"), localeOf(portugal), "the region changed and the old region's resources were served")
        assertNotSame(brazil, portugal)
    }

    @Test
    fun aScriptOfTheSameLanguageIsServedItsOwnResources() {
        val holder = LocalizedApplicationResources()
        val base = RuntimeEnvironment.getApplication().baseContext
        var chosen: AppLanguage = AppLanguage(code = "zh-Hans", isLtr = true)
        holder.readLanguageFrom { chosen }

        val simplified: Resources = holder.resourcesOf(base)
        assertEquals("Hans", localeOf(simplified).script, "control: the first lookup serves the chosen script")

        chosen = AppLanguage(code = "zh-Hant", isLtr = true)
        assertEquals("Hant", localeOf(holder.resourcesOf(base)).script, "the script changed and the old script's resources were served")
    }
}
