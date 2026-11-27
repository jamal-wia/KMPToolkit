package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 4 (contract-lawyer), SH3 `Semaphore`. KDoc: "`java.util.concurrent.Semaphore` (a bare `Semaphore` only in a file that
 * imports it; kotlinx.coroutines' one is a high-level tool ...)". Kotlin resolves an EXPLICIT import before a star import,
 * so `import java.util.concurrent.Semaphore` + `import kotlinx.coroutines.sync.*` names the JVM one (kotlinc 2.4.21 (the project's version) accepts
 * the non-suspending `Semaphore(1).acquire()` there); the scanner turns the JVM import off because ANY kotlinx import
 * (star included) is present.
 */
class SyncHygieneScannerAdvS4SuspectS1Test {
    private fun sh3(text: String): List<String> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/Main.kt", text).filter { it.rule == "SH3" }.map { "${it.line}" }

    @Test
    fun `control explicit java import alone is a hit`() {
        assertEquals(listOf("3"), sh3("import java.util.concurrent.Semaphore\n\nval s = Semaphore(1)\n"), "control")
    }

    @Test
    fun `control explicit kotlinx import wins over a java star import`() {
        assertEquals(emptyList(), sh3("import java.util.concurrent.*\nimport kotlinx.coroutines.sync.Semaphore\nval s = Semaphore(1)\n"), "control")
    }

    @Test
    fun `an explicit java Semaphore import beats a kotlinx star import`() {
        assertEquals(
            listOf("3"),
            sh3("import java.util.concurrent.Semaphore\nimport kotlinx.coroutines.sync.*\nval s = Semaphore(1)\n"),
            "explicit import wins over star import in Kotlin, so this Semaphore is java.util.concurrent.Semaphore",
        )
    }
}
