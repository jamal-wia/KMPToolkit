package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH1/SH3: the annotations @Volatile and @Synchronized in any spelling; the tokenizer fuses `ident@ident` into one label token, so an annotation glued to the previous token is not seen (all spellings compile). */
class SyncHygieneScannerAdvS3SuspectS1Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    @Test
    fun `volatile glued to another annotation or a modifier is a hit`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@JvmField@Volatile var a = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@Volatile@JvmField var b = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "private@Volatile var c = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@field:JvmField@Volatile var d = 0"))
    }

    @Test
    fun `synchronized glued to a modifier or an annotation is a hit`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "internal@Synchronized fun f() {}"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@A@Synchronized fun h() {}"))
    }

    @Test
    fun `a name declared through a glued volatile annotation is registered`() {
        assertEquals(listOf("Main.kt:2"), rules("SH2", main to "@JvmField@Volatile var count = 0\nfun f() { count++ }"))
    }

    @Test
    fun `control the unglued spellings are hits`() {
        assertEquals(listOf("Main.kt:1", "Main.kt:2"), rules("SH1", main to "@JvmField @Volatile var a = 0\n@[JvmField]@Volatile var b = 0"))
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@JvmName(\"g\")@Synchronized fun g() {}"))
    }
}
