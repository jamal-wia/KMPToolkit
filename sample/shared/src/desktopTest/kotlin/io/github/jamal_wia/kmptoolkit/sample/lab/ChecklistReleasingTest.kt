package io.github.jamal_wia.kmptoolkit.sample.lab

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The lab panel and the release document must hold the same device rows, or a row is marked that nobody can read up. */
class ChecklistReleasingTest {
    @Test
    fun thePanelListsTheRowsOfReleasingMdInTheSameOrder() {
        // Desktop only: it reads the repository. The build declares the file as an input of this test task.
        val section: String = File("../../RELEASING.md").readText()
            .substringAfter("## Device checks (audio capture)")
            .substringBefore("\n## ")
        val documented: List<String> = section.lines().mapNotNull { ROW.find(it)?.groupValues?.get(1) }

        assertEquals(documented, Checklist.rows.map { it.id })
    }

    private companion object {
        val ROW: Regex = Regex("""^\| ([AIMWL]\d+[a-z]?) \|""")
    }
}
