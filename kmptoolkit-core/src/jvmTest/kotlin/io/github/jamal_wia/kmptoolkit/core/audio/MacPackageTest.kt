@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MacPackageTest {

    private val root: File = Files.createTempDirectory("kmptoolkit").toFile()

    @AfterTest
    fun remove() {
        root.deleteRecursively()
    }

    /** The java.home of an application packaged with [list] as its `Info.plist`. */
    private fun packaged(list: String?): String {
        val contents = File(root, "Notes.app/Contents").apply { mkdirs() }
        list?.let { File(contents, "Info.plist").writeText(it) }
        return File(contents, "runtime").resolve("Contents").resolve("Home").invariantSeparatorsPath
    }

    @Test
    fun aPackagedApplicationWithoutTheKeyLacksIt() {
        assertTrue(isPackagedWithoutMicrophoneDescription(packaged("<plist><dict></dict></plist>")))
        assertFalse(
            isPackagedWithoutMicrophoneDescription(
                packaged("<plist><dict><key>NSMicrophoneUsageDescription</key></dict></plist>"),
            ),
        )
    }

    @Test
    fun whatCannotBeToldIsNotRefused() {
        assertFalse(isPackagedWithoutMicrophoneDescription(packaged("bplist00")))
        assertFalse(isPackagedWithoutMicrophoneDescription(packaged(list = null)))
        assertFalse(isPackagedWithoutMicrophoneDescription("/usr/lib/jvm/jdk-21"))
        assertFalse(isPackagedWithoutMicrophoneDescription("/opt/jdk/Contents/runtime/Contents/Home"))
    }

    @Test
    fun javaSoundOpensNoInputOfAnApplicationWithoutTheKey() = runTest {
        val catalog = FakeLineCatalog()
        val host = JavaSoundHost(catalog, backgroundScope, javaHome = packaged("<plist/>"))
        val request = DesktopStreamRequest(DesktopStreamFormat(16_000, 1, DesktopSampleFormat.INT16))
        val sink = object : DesktopCaptureSink {
            override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) =
                Unit

            override fun onError(error: DesktopAudioException) = Unit
        }

        val error = assertFailsWith<DesktopAudioException> { host.openCapture(request, sink) }

        assertEquals(DesktopAudioError.PERMISSION_DENIED, error.error)
    }
}
