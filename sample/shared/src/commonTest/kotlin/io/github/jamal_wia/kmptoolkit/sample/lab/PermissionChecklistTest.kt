package io.github.jamal_wia.kmptoolkit.sample.lab

import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private const val DIRECTORY: String = "/lab"

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionChecklistTest {

    private fun TestScope.store(files: FakeFileAccess): PermissionChecklistStore =
        PermissionChecklistStore(files, DIRECTORY, backgroundScope, StandardTestDispatcher(testScheduler))

    @Test
    fun resultsSurviveANewStore() = runTest {
        val files: FakeFileAccess = FakeFileAccess().also { it.createDirectory(DIRECTORY) }
        val first: PermissionChecklistStore = store(files)
        runCurrent()
        first.setDevice("Pixel")
        first.setEntry("P1") { it.copy(verdict = Verdict.PASS, note = "ok") }
        first.setEntry("P3") { it.copy(verdict = Verdict.FAIL) }
        runCurrent()

        val second: PermissionChecklistStore = store(files)
        runCurrent()

        val results: PermissionResults? = second.results.value
        assertEquals("Pixel", results?.device)
        assertEquals(Verdict.PASS, results?.entries?.get("P1")?.verdict)
        assertEquals("ok", results?.entries?.get("P1")?.note)
        assertEquals(Verdict.FAIL, results?.entries?.get("P3")?.verdict)
    }

    @Test
    fun theReportListsEveryRowOnce() {
        val ids: List<String> = PermissionChecklist.rows.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val report: String = PermissionChecklist.report("test", PermissionResults())
        ids.forEach { id -> assertTrue(report.lineSequence().any { it.startsWith("$id | - |") }, id) }
    }
}
