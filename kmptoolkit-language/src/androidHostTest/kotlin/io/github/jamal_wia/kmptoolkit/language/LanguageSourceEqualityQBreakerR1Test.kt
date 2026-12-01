// SUSPECT file, not committed. Copy to kmptoolkit-language/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/language/LanguageSourceEqualityQBreakerR1Test.kt
// then, from the worktree: ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-language:testAndroidHostTest --tests '*LanguageSourceEqualityQBreakerR1Test' --rerun
package io.github.jamal_wia.kmptoolkit.language

import android.content.Context
import android.content.res.Resources
import java.util.Locale
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Unit Q round 1 breaker, D-9 sweep of [LocalizedApplicationResources.readLanguageFrom] (plan row LA-1).
 * Contract (KDoc of `readLanguageFrom` and `resourcesOf`): the resources follow the language that the most recently
 * installed source answers now. Two bound references to value-equal holders are `equals()` to each other (a bound
 * callable reference compares its receiver with `equals`), so a cell that holds the source itself drops the second one.
 */
@RunWith(RobolectricTestRunner::class)
class LanguageSourceEqualityQBreakerR1Test {

    private data class Holder(var language: AppLanguage) {
        fun current(): AppLanguage = language
    }

    private class EqualSource(val language: AppLanguage) : () -> AppLanguage {
        override fun invoke(): AppLanguage = language

        override fun equals(other: Any?): Boolean = other is EqualSource

        override fun hashCode(): Int = 1
    }

    private class ThrowingEqualsSource(val language: AppLanguage) : () -> AppLanguage {
        override fun invoke(): AppLanguage = language

        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer source")

        override fun hashCode(): Int = 3
    }

    private val russian: AppLanguage = AppLanguage(code = "ru", isLtr = true)
    private val arabic: AppLanguage = AppLanguage(code = "ar", isLtr = false)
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
    fun equalDataClassHoldersFollowTheSecondOne() {
        val first: Holder = Holder(russian)
        val second: Holder = Holder(russian)
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom(first::current)
        assertEquals("ru", resources.resourcesOf(base).language(), "control: the first source applies")

        resources.readLanguageFrom(second::current) // equal to the first (data class receivers), a different holder
        first.language = arabic // the replaced holder changes; the installed one does not
        assertEquals("ru", resources.resourcesOf(base).language(), "the resources follow the second holder, not the replaced one")
        second.language = arabic
        assertEquals("ar", resources.resourcesOf(base).language(), "control: the second holder is the one that is read")
    }

    @Test
    fun equalSourceObjectsLastInstallWins() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom(EqualSource(russian))
        assertEquals("ru", resources.resourcesOf(base).language(), "control: the first source applies")
        resources.readLanguageFrom(EqualSource(arabic))
        assertEquals("ar", resources.resourcesOf(base).language(), "the most recently installed source answers")
    }

    @Test
    fun aSourceWhoseEqualsThrowsCanBeReplaced() {
        val resources: LocalizedApplicationResources = LocalizedApplicationResources()
        resources.readLanguageFrom(ThrowingEqualsSource(russian))
        assertEquals("ru", resources.resourcesOf(base).language(), "control: the first source applies")
        resources.readLanguageFrom(EqualSource(arabic)) // must not call the old source's equals
        assertEquals("ar", resources.resourcesOf(base).language(), "the replacement answers")
    }
}
