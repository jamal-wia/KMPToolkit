package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith

/**
 * Android half of the path parity table. The iOS half is red on this table (suspect R10-01, withheld from the
 * repository until the lead rules whether iOS or the documented sentence changes).
 */
@RunWith(AndroidJUnit4::class)
class AndroidRecordingFileSystemPathParityR10Test {

    @Test
    fun `resolve parentOf and isAbsolute answer the shared table`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        // The table is written with "/"; the contract says "resolve" joins with the platform separator, and a
        // host test on Windows runs java.io.File with "\\". No input of the table holds a backslash.
        val observed: List<String> = RecordingFileSystemPathParityR10.observe(AndroidRecordingFileSystem(context))
            // path-hygiene-ignore: PH1 turns the answers of the host's java.io.File back into the table's logical form
            .map { line -> line.replace(File.separatorChar, '/') }

        // On a Windows host a path without a drive is not absolute, and two leading separators start a network name.
        // path-hygiene-ignore: PH1 a host fact: which extra lines of the table this host answers differently
        val hostLines: List<String> = if (File.separatorChar == '/') {
            emptyList()
        } else {
            listOf("resolve(//|c.m4a)" to ("//c.m4a" to "/c.m4a"), "isAbsolute(/a)" to ("false" to "true"),
                "isAbsolute(/)" to ("false" to "true"), "isAbsolute(//a)" to ("false" to "true"))
                .map { (call, values) -> "observed [$call=${values.first}] expected [$call=${values.second}]" }
        }
        assertEquals(hostLines, RecordingFileSystemPathParityR10.mismatches(observed), "Android differs from the contract table")
    }
}
