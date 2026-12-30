package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.files.internal.noShareDelete
import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import io.github.jamal_wia.kmptoolkit.testsupport.TestPaths
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Windows: an open writer holds the file without delete sharing, so the name cannot be replaced or removed. */
class WriterWindowsTest {

    @Test
    fun `with a writer open the path cannot be replaced moved or deleted and the writer keeps working`() {
        if (TestHost.pathSyntax != PathSyntax.WINDOWS) return
        val root: File = Files.createTempDirectory("kmptoolkit-writer").toFile()
        try {
            assertNotNull(noShareDelete, "without NOSHARE_DELETE the writer would share delete access")
            val files: FileAccess = createFileAccess()
            val path: String = TestPaths.join(root.path, "f")
            assertTrue(files.writeAtomically(path, byteArrayOf(1)).isSuccess)
            val writer: FileWriter = (files.openWriter(path) as FileResult.Success).value
            try {
                val refused: List<FileError?> = listOf(
                    files.writeAtomically(path, byteArrayOf(9)).errorOrNull(),
                    files.move(path, TestPaths.join(root.path, "g")).errorOrNull(),
                    files.delete(path).errorOrNull(),
                )
                // The replace reports the refused rename; move and delete get a sharing violation, which the JDK has no
                // exception type for and whose text is localised, so they are Io.
                assertEquals(
                    listOf("AccessDenied", "Io", "Io"),
                    refused.map { it?.javaClass?.simpleName },
                    "replace, move, delete of an open file: $refused",
                )
                assertEquals(FileResult.Success(2L), writer.append(byteArrayOf(2)))
                assertEquals(listOf(1.toByte(), 2.toByte()), files.readBytes(path, 10).getOrNull()?.toList())
                assertEquals(listOf("f"), files.list(root.path).getOrNull(), "no temporary file is left")
            } finally {
                writer.close()
            }
            assertTrue(files.writeAtomically(path, byteArrayOf(9)).isSuccess)
        } finally {
            root.deleteRecursively()
        }
    }
}
