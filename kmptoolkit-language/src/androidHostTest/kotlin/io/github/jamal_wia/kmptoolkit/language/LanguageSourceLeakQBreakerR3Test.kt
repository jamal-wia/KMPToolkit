package io.github.jamal_wia.kmptoolkit.language

import android.content.Context
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Unit Q round 3 breaker (resource-starvation + lifecycle-chaos) of [LocalizedApplicationResources]. Contracts (KDoc):
 * `readLanguageFrom` tells the object where to read from, the most recent source wins and is asked on every
 * `resourcesOf`; a replaced source must not stay reachable from the object, and an object left behind by an application that
 * was re-created (a new instance per cycle) must not keep the old sources either.
 */
@RunWith(RobolectricTestRunner::class)
class LanguageSourceLeakQBreakerR3Test {

    private lateinit var saved: Locale
    private lateinit var base: Context

    @Before
    fun setUp() {
        saved = Locale.getDefault()
        base = RuntimeEnvironment.getApplication().baseContext
    }

    @After
    fun tearDown() {
        Locale.setDefault(saved)
    }

    private class Source(val answer: AppLanguage, val asked: AtomicInteger) : () -> AppLanguage {
        val ballast: ByteArray = ByteArray(8192)
        override fun invoke(): AppLanguage = answer.also { asked.incrementAndGet() }
        override fun equals(other: Any?): Boolean = other is Source
        override fun hashCode(): Int = 1
    }

    private val languages: List<AppLanguage> = listOf(
        AppLanguage(code = "ru", isLtr = true),
        AppLanguage(code = "ar", isLtr = false),
        AppLanguage(code = "de", isLtr = true),
    )

    private fun gcUntil(condition: () -> Boolean): Boolean {
        val pressure: MutableList<ByteArray> = ArrayList()
        repeat(600) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    private fun swapMany(target: LocalizedApplicationResources, count: Int, asked: AtomicInteger, refs: MutableList<WeakReference<Source>>) {
        repeat(count) { i: Int ->
            val language: AppLanguage = languages[i % languages.size]
            val source = Source(language, asked)
            refs += WeakReference(source)
            target.readLanguageFrom(source)
            val resources = target.resourcesOf(base)
            assertEquals(language.code, resources.configuration.locales[0].language, "swap $i: the newest source answers")
        }
    }

    @Test
    fun replacedSourcesAreCollectedAndTheInstalledOneIsHeld() {
        val target = LocalizedApplicationResources()
        val asked = AtomicInteger()
        val refs: MutableList<WeakReference<Source>> = ArrayList()
        swapMany(target, languages.size, asked, refs)
        assertTrue(asked.get() >= languages.size, "control: sources were really asked (${asked.get()})")
        assertTrue(gcUntil { refs.dropLast(1).all { it.get() == null } }, "replaced sources retained: ${refs.dropLast(1).count { it.get() != null }} of ${refs.size - 1}")
        assertNotNull(refs.last().get(), "control: the installed source is reachable through the object")
        val before: Int = asked.get()
        target.resourcesOf(base)
        assertEquals(before + 1, asked.get(), "the installed source is asked once per lookup")
    }

    /** Its own frame, so no local keeps the abandoned instance reachable while the test collects. */
    private fun abandonOneInstance(
        objects: MutableList<WeakReference<LocalizedApplicationResources>>,
        refs: MutableList<WeakReference<Source>>,
    ) {
        val target = LocalizedApplicationResources()
        objects += WeakReference(target)
        swapMany(target, 1, AtomicInteger(), refs)
        target.resourcesOf(base)
    }

    @Test
    fun anAbandonedInstanceAndItsSourcesAreCollected() {
        val refs: MutableList<WeakReference<Source>> = ArrayList()
        val objects: MutableList<WeakReference<LocalizedApplicationResources>> = ArrayList()
        abandonOneInstance(objects, refs)
        assertTrue(gcUntil { objects.all { it.get() == null } }, "abandoned instances retained: ${objects.count { it.get() != null }} of ${objects.size}")
        assertTrue(gcUntil { refs.all { it.get() == null } }, "sources of abandoned instances retained: ${refs.count { it.get() != null }}")
    }
}
