package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S4: a primitive imported under an alias is not tracked when it is the annotation Volatile or Synchronized, the function synchronized, or the import ends in a semicolon
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS4Test'`
 */
class SyncHygieneScannerAdvS1SuspectS4Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH3/SH1 KDoc: "also a primitive imported under an alias counts every use of the alias". */
    @Test
    fun `volatile annotation under an alias`() {
        assertEquals(listOf("$main:2"), rules("SH1", main to "import kotlin.concurrent.Volatile as Vol\n@Vol var x = 0"))
    }

    @Test
    fun `synchronized function under an alias`() {
        assertEquals(listOf("$main:2"), rules("SH3", main to "import kotlin.synchronized as sync\nval r = sync(lock) { 1 }"))
    }

    @Test
    fun `synchronized annotation under an alias`() {
        assertEquals(listOf("$main:2"), rules("SH3", main to "import kotlin.jvm.Synchronized as Sync\n@Sync fun f() {}"))
    }

    @Test
    fun `alias import ended by a semicolon`() {
        assertEquals(
            listOf("$main:2"),
            rules("SH3", main to "import java.util.concurrent.locks.ReentrantLock as Guard;\nval g = Guard()"),
        )
    }
}
