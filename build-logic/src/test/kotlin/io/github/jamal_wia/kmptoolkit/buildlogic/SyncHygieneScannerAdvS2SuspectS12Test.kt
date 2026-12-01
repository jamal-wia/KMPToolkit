package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S12: an import alias of `stateCell` hides the delegate (aliases of Volatile and the primitives are followed since round 1 S4)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS12Test'`
 */
class SyncHygieneScannerAdvS2SuspectS12Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** KDoc: names declared "`by stateCell(`"; an alias import is the same function (consistency with the S4 alias repair for `Volatile` and the SH3 primitives). */
    @Test
    fun `aliased stateCell delegate registers the name`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "import io.x.stateCell as cellOf\nvar clock by cellOf(0)", use to "f.clock++"))
    }
}
