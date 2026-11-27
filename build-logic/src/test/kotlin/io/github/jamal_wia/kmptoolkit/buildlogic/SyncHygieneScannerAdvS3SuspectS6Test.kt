package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc / CONTRIBUTING: a `// low-level-sync:` or `// sync-hygiene-ignore:` marker on the line above covers the hit; the marker regexes use `.`, which does not match U+2028, U+2029 or U+0085, so a reason holding one of them makes the marker invisible (the hit is reported, not even a malformed-marker message). */
class SyncHygieneScannerAdvS3SuspectS6Test {
    private val fake: String = "jvmMain/kotlin/p/Fake.kt"
    private val use: String = "jvmMain/kotlin/p/Use.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFile: String = "class Fake { var clock: Long by stateCell(0L)\n"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    private fun all(vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).map { "${it.file.substringAfterLast('/')}:${it.line}:${it.rule}" }

    private val separators: List<String> = listOf("\u2028", "\u2029", "\u0085")

    @Test
    fun `a low-level-sync marker with a line separator character in its reason still covers`() {
        for (sep in separators) {
            assertEquals(emptyList(), all(main to "// low-level-sync: hot-path - reason${sep}tail\n@Synchronized fun f() {}"), "U+%04x".format(sep[0].code))
        }
    }

    @Test
    fun `a guarded-by marker with a line separator character in its lock name still covers`() {
        for (sep in separators) {
            assertEquals(emptyList(), all(fake to cellFile + "}", use to "fun f(fk: Fake) {\n // sync-hygiene-ignore: SH2 guarded-by lock${sep}x\n fk.clock++\n}"), "U+%04x".format(sep[0].code))
        }
    }

    @Test
    fun `control the same markers without the character cover`() {
        assertEquals(emptyList(), all(main to "// low-level-sync: hot-path - reason tail\n@Synchronized fun f() {}"))
    }
}
