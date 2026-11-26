package io.github.jamal_wia.kmptoolkit.buildlogic

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Breaker round 2 of group sync-0 (ticket 7.0.0): attacks on the round-1 fixes of [SyncHygieneScanner]
 * (backtick identifiers, the marker projection, the widened SH3 list of decision D-8) and a permanent
 * guard for D-8's "every module with Kotlin sources is scanned". Derived from plans/volatile-replacement.md
 * section 1.2 and 3.3, its rulings and D-8, not from the regexes.
 */
class SyncHygieneScannerBreakerR2Test {

    private val main: String = "commonMain/kotlin/p/A.kt"
    private val ios: String = "iosMain/kotlin/p/A.kt"
    private val test: String = "jvmTest/kotlin/p/A.kt"

    private fun rules(path: String, vararg lines: String): List<String> =
        SyncHygieneScanner.scan(path, lines.joinToString("\n")).map { it.rule }

    // ---- backtick identifiers are names, not code ----

    @Test
    fun `a backtick test name that mentions Volatile is not an annotation`() {
        // The conversion commits of this ticket name tests exactly like this.
        assertEquals(emptyList(), rules(test, "fun `a @Volatile counter becomes a state cell`() {}"))
    }

    @Test
    fun `a backtick test name that spells a read-modify-write is not one`() {
        assertEquals(
            listOf("SH1"),
            rules(test, "@Volatile var n: Int = 0", "fun `n++ from two threads loses an update`() {}"),
        )
    }

    @Test
    fun `a backtick name that mentions a primitive is not a primitive`() {
        assertEquals(emptyList(), rules(main, "fun `guarded by synchronized(lock) before`() {}"))
    }

    // ---- SH3 siblings of the D-8 list ----

    @Test
    fun `SH3 flags the iOS siblings of NSLock and NSCondition`() {
        for (code in listOf(
            "private val l = NSConditionLock(0)",
            "pthread_rwlock_wrlock(rw.ptr)",
            "pthread_cond_wait(cond.ptr, mutex.ptr)",
            "objc_sync_enter(self)",
        )) {
            assertEquals(listOf("SH3"), rules(ios, code), code)
        }
    }

    @Test
    fun `SH3 flags the rest of java util concurrent atomic`() {
        for (type in listOf("AtomicMarkableReference", "AtomicStampedReference", "LongAdder", "LongAccumulator", "DoubleAdder")) {
            assertEquals(listOf("SH3"), rules(main, "private val a = $type()"), type)
        }
    }

    @Test
    fun `SH3 flags a primitive brought in under an import alias`() {
        // A file that needs both Semaphores aliases one of them; the import line itself is skipped.
        assertEquals(
            listOf("SH3"),
            rules(
                main,
                "import java.util.concurrent.Semaphore as JvmSemaphore",
                "import kotlinx.coroutines.sync.Semaphore",
                "private val permits = JvmSemaphore(1)",
            ),
        )
        assertEquals(
            listOf("SH3"),
            rules(main, "import java.util.concurrent.locks.ReentrantLock as Guard", "private val guard = Guard()"),
        )
    }

    @Test
    fun `the coroutines Semaphore stays clean with or without an alias`() {
        assertEquals(emptyList(), rules(main, "import kotlinx.coroutines.sync.Semaphore", "private val s = Semaphore(1)"))
        assertEquals(
            emptyList(),
            rules(main, "import kotlinx.coroutines.sync.Semaphore as Permits", "private val s = Permits(1)"),
        )
    }

    // ---- the marker projection ----

    @Test
    fun `a marker in a line comment inside a string template is not a real comment`() {
        // `"${ x // ... }"` cannot compile across the closing brace; the marker sits in a string after the template.
        assertEquals(
            listOf("SH1"),
            rules(main, "val s: String = \"\${1} // low-level-sync: hot-path - inside the string\"", "@Volatile var x: Int = 0"),
        )
    }

    @Test
    fun `a marker after a backtick name on the same line is still a real comment`() {
        assertEquals(
            emptyList(),
            rules(main, "fun `uses a lock`() {} // low-level-sync: blocking-thread - the caller blocks", "private val l = ReentrantLock()"),
        )
    }

    // ---- every module with Kotlin sources is scanned (D-8) ----

    @Test
    fun `every included project with Kotlin sources applies a plugin that registers checkSyncHygiene`() {
        val root: File = File("..")
        val included: List<String> = Regex("""include\("(:[^"]+)"\)""")
            .findAll(File(root, "settings.gradle.kts").readText()).map { it.groupValues[1] }.toList()
        val ids: Regex = Regex("""id\("kmptoolkit\.(?:library|library\.jvm|synchygiene)"\)""")
        val unscanned: List<String> = included.filter { path ->
            val dir: File = File(root, path.removePrefix(":").replace(':', '/'))
            val hasKotlin: Boolean = File(dir, "src").walkTopDown().any { it.isFile && it.name.endsWith(".kt") }
            val build: File = File(dir, "build.gradle.kts")
            hasKotlin && !(build.isFile && ids.containsMatchIn(build.readText()))
        }
        assertEquals(emptyList(), unscanned, "these projects have Kotlin sources that checkSyncHygiene never reads")
    }
}
