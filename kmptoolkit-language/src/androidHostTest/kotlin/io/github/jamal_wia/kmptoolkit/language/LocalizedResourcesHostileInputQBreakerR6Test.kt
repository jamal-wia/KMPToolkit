package io.github.jamal_wia.kmptoolkit.language

import android.app.Application
import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * LocalizedApplicationResources KDoc: the object is installed from `Application.getResources()`, which the platform calls on
 * every configuration delivery and from every `getString`; AppLanguage KDoc: the code is stored as given and may be any text
 * (see `ApplyLanguageHostileInputTest`). So a code no catalog produced must not make `resourcesOf` or `localizedContext`
 * throw out of `getResources()` (the process cannot start), and must still serve resources that carry a locale.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [24, 28, 35])
class LocalizedResourcesHostileInputQBreakerR6Test {

    private val base: Context get() = ApplicationProvider.getApplicationContext<Application>()

    private val hostile: List<String> = listOf(
        "", " ", "!!!", "x", "und", "zz", "ar_EG", "en_", "_", "-", "--", "en-US-u-ca-gregory", "x-private", "a-b-c-d-e-f-g-h-i",
        "\u0000", "en\u0000", "\n", "‮ru", "😀", "én", "İ", "a".repeat(100_000), "en-" + "x".repeat(10_000),
    )

    private fun describe(code: String): String = "code of ${code.length} chars starting ${code.take(8).map { it.code }}"

    @Test
    fun `resourcesOf serves resources with a locale for every hostile code and a control language`() {
        val control = LocalizedApplicationResources().apply { readLanguageFrom { AppLanguage(code = "fr", isLtr = true) } }
        assertEquals("fr", control.resourcesOf(base).configuration.locales[0].language, "control: a real code is served")

        val holder = LocalizedApplicationResources()
        for (code: String in hostile) {
            holder.readLanguageFrom { AppLanguage(code = code, isLtr = true) }
            val outcome: Result<Resources> = runCatching { holder.resourcesOf(base) }
            assertTrue(outcome.isSuccess, "resourcesOf threw for ${describe(code)}: ${outcome.exceptionOrNull()}")
            assertTrue(!outcome.getOrThrow().configuration.locales.isEmpty, "empty locale list for ${describe(code)}")
        }
    }

    @Test
    fun `localizedContext returns a context with a locale for every hostile code`() {
        assertEquals("fr", localizedContext(base, AppLanguage(code = "fr", isLtr = true)).resources.configuration.locales[0].language, "control")
        for (code: String in hostile) {
            val outcome: Result<Context> = runCatching { localizedContext(base, AppLanguage(code = code, isLtr = true)) }
            assertTrue(outcome.isSuccess, "localizedContext threw for ${describe(code)}: ${outcome.exceptionOrNull()}")
            assertTrue(!outcome.getOrThrow().resources.configuration.locales.isEmpty, "empty locale list for ${describe(code)}")
        }
    }
}
