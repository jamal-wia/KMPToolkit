@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioBackend
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.FakeDesktopAudioHost
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.SILENCE_HEURISTIC_SECONDS
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopRecorderTest {

    @Test
    fun `sound of the host reaches the stream of the desktop recorder`() = runTest {
        val host = FakeDesktopAudioHost()
        val recorder = createDesktopRecorder(host, FakeRecordingFileSystem(), StandardTestDispatcher(testScheduler))
        val chunks = mutableListOf<AudioChunk>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.audio.collect { chunks += it } }

        assertIs<RecorderResult.Success<*>>(recorder.prepare(request(files = emptyList())))
        assertIs<RecorderResult.Success<*>>(recorder.start())
        host.captures.single().deliver(0.5f, -0.5f)
        runCurrent()
        assertIs<RecorderResult.Success<*>>(recorder.stop())
        runCurrent()

        assertContentEquals(listOf(0.5f, -0.5f), chunks.flatMap { it.samples.toList() })
        assertTrue(host.captures.single().closed)
    }

    @Test
    fun `an input of exact zeros is reported and does not end the recording`() = runTest {
        val host = FakeDesktopAudioHost()
        val recorder = createDesktopRecorder(host, FakeRecordingFileSystem(), StandardTestDispatcher(testScheduler))
        val events = mutableListOf<RecordingEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.events.collect { events += it } }
        val request = request(files = emptyList(), interruption = InterruptionPolicy.STOP)
        assertIs<RecorderResult.Success<*>>(recorder.prepare(request))
        assertIs<RecorderResult.Success<*>>(recorder.start())

        host.captures.single().zeros(16_000 * SILENCE_HEURISTIC_SECONDS)
        // Runs every timer the report could have started.
        advanceUntilIdle()

        assertEquals(listOf(true), events.filterIsInstance<RecordingEvent.InputSilenced>().map { it.silenced })
        assertTrue(events.none { it is RecordingEvent.Interrupted })
        assertIs<RecorderState.Recording>(recorder.state.value)
        assertIs<RecorderResult.Success<*>>(recorder.stop())
    }

    @Test
    fun `the desktop recorder writes its files`() = runTest {
        val root: File = Files.createTempDirectory("desktop-recording").toFile()
        try {
            val host = FakeDesktopAudioHost()
            val recorder =
                createDesktopRecorder(host, DesktopRecordingFileSystem(), StandardTestDispatcher(testScheduler))
            val outputs = listOf(
                WavOutput(path = File(root, "take.wav").path),
                EncodedOutput(OutputId("flac"), Codec.Flac(), path = File(root, "take.flac").path),
            )

            assertIs<RecorderResult.Success<*>>(recorder.prepare(RecordingRequest(RecordingOutputs(files = outputs))))
            assertIs<RecorderResult.Success<*>>(recorder.start())
            host.captures.single().deliver(*FloatArray(160) { 0.25f })
            runCurrent()
            val result = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value

            assertEquals(160L, result.frames)
            assertTrue(result.files.all { it.complete && File(it.path).length() > 0 })
            assertEquals(2, result.files.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `the native backend without a native host answers everything as unsupported`() = runTest {
        val javaSound = FakeDesktopAudioHost()
        assertNull(desktopHost(DesktopAudioBackend.NATIVE) { javaSound })
        assertNotNull(desktopHost(DesktopAudioBackend.AUTO) { javaSound })
        val native = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_LINUX)
        assertEquals<Any?>(native, desktopHost(DesktopAudioBackend.NATIVE) { native })
        val asked = mutableListOf<Boolean>()
        desktopHost(DesktopAudioBackend.JAVA_SOUND) { asked += it; javaSound }
        desktopHost(DesktopAudioBackend.AUTO) { asked += it; javaSound }
        assertEquals(listOf(false, true), asked)

        val recorder = createDesktopRecorder(null, FakeRecordingFileSystem(), StandardTestDispatcher(testScheduler))
        val result = assertIs<RecorderResult.Failure>(recorder.prepare(request(files = emptyList())))

        assertEquals<Any?>(
            RecorderError.UnsupportedFormat(
                request(files = emptyList()).format,
                Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME),
            ),
            result.error,
        )
    }

    private fun fileSystem(
        os: String,
        home: String,
        command: String = "com.example.MainKt",
        environment: Map<String, String> = emptyMap(),
    ) = DesktopRecordingFileSystem(
        property = { mapOf("os.name" to os, "user.home" to home, "sun.java.command" to command)[it] },
        environment = environment::get,
    )

    @Test
    fun `the default directory follows the operating system`() {
        val home = File("home").absolutePath
        val data = File("data").absolutePath
        fun path(vararg parts: String) = parts.fold(File(home)) { file, part -> File(file, part) }.path

        assertEquals(path("Library", "Application Support"), fileSystem("Mac OS X", home).appPrivateDirectory())
        assertEquals(path("AppData", "Local"), fileSystem("Windows 11", home).appPrivateDirectory())
        assertEquals(
            data,
            fileSystem("Windows 11", home, environment = mapOf("LOCALAPPDATA" to data)).appPrivateDirectory(),
        )
        // The roaming profile is not used.
        assertEquals(
            path("AppData", "Local"),
            fileSystem("Windows 11", home, environment = mapOf("APPDATA" to data)).appPrivateDirectory(),
        )
        assertEquals(path(".local", "share"), fileSystem("Linux", home).appPrivateDirectory())
        assertEquals(
            path(".local", "share"),
            fileSystem("Linux", home, environment = mapOf("XDG_DATA_HOME" to "relative")).appPrivateDirectory(),
        )
        assertEquals(
            data,
            fileSystem("Linux", home, environment = mapOf("XDG_DATA_HOME" to data)).appPrivateDirectory(),
        )
    }

    @Test
    fun `the application is named by its main class or jar`() {
        val expected = mapOf(
            "com.example.MainKt --port 1" to "com.example.MainKt",
            "/opt/my apps/player-1.2.jar --x" to "player-1.2",
            "C:\\apps\\player.jar" to "player",
            "" to "recordings",
            ".." to "recordings",
            "a:b" to "a_b",
        )
        for ((command, name) in expected) {
            assertEquals(name, fileSystem("Linux", "/h", command).applicationIdentifier(), command)
        }
    }

    @Test
    fun `directories are made, and space of a missing path is unknown`() {
        val root: File = Files.createTempDirectory("desktop-files").toFile()
        try {
            val files = DesktopRecordingFileSystem()
            val nested = files.resolve(root.path, "a")
            assertEquals(-1L, files.freeSpaceBytes(nested))
            assertTrue(files.ensureWritableDirectory(nested))
            assertTrue(files.exists(nested))
            assertFalse(files.isRegularFile(nested))
            val file = File(nested, "f").apply { writeText("x") }
            assertFalse(files.ensureWritableDirectory(file.path))
            files.delete(file.path)
            files.delete(file.path)
            assertFalse(files.exists(file.path))
        } finally {
            root.deleteRecursively()
        }
    }
}
