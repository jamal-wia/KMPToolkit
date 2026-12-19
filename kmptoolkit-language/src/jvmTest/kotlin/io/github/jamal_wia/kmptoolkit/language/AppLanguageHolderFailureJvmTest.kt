package io.github.jamal_wia.kmptoolkit.language

import java.util.Locale
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A callback or platform side effect that throws or re-enters, against one holder.
 * All waits are bounded; the default locale is restored afterwards.
 */
class AppLanguageHolderFailureJvmTest {

    private val originalDefault: Locale = Locale.getDefault()

    @AfterTest
    fun restore() {
        Locale.setDefault(originalDefault)
    }

    private val languages: List<AppLanguage> = listOf("en", "de", "fr", "ar", "ja", "ru").map { code ->
        AppLanguage(code = code, isLtr = code != "ar")
    }

    @Test
    fun `a callback that throws leaves the state updated and the lock free for the next caller`() {
        var fail = true
        val holder: AppLanguageHolder = createAppLanguageHolder(
            initialLanguage = languages[0],
            onLanguageChanged = { if (fail) throw IllegalStateException("persist failed") },
        )
        assertFailsWith<IllegalStateException> { holder.setLanguage(languages[1]) }
        assertEquals(languages[1], holder.language)

        fail = false
        var done = false
        val other = thread(isDaemon = true) {
            holder.setLanguage(languages[2])
            done = true
        }
        other.join(10_000)
        assertTrue(done, "the lock was left held after a throwing callback")
        assertEquals(languages[2], holder.language)
    }

    @Test
    fun `a platform side effect that throws changes neither the state nor the persisted choice`() {
        val persisted: MutableList<AppLanguage> = mutableListOf()
        val holder: AppLanguageHolder = createAppLanguageHolder(
            initialLanguage = languages[0],
            onLanguageChanged = { persisted += it },
            applyGlobally = { language -> if (language == languages[3]) throw IllegalStateException("no locale") },
        )

        assertFailsWith<IllegalStateException> { holder.setLanguage(languages[3]) }
        holder.setLanguage(languages[1])

        assertEquals(languages[1], holder.language)
        assertEquals(listOf(languages[1]), persisted)
    }

    @Test
    fun `a callback that selects another language leaves flow platform and the last callback in agreement`() {
        val persisted: MutableList<AppLanguage> = mutableListOf()
        lateinit var holder: AppLanguageHolder
        holder = createAppLanguageHolder(
            initialLanguage = languages[0],
            onLanguageChanged = { language ->
                persisted += language
                if (language == languages[1]) holder.setLanguage(languages[2])
            },
        )

        holder.setLanguage(languages[1])

        assertEquals(languages[2], holder.language)
        assertEquals(languages[2].code, Locale.getDefault().language)
        assertEquals(languages[2], persisted.last())
    }
}
