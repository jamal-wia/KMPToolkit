@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.MicrophoneOwners
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileKind
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.WriteOptions
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.testsupport.TestPaths
import kotlin.random.Random
import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import kotlin.test.assertFails
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The real recorder and file outputs over a real file system, with a scripted engine: the promises of the 7.0.0
 * real-stack suites (files integration, playable result, litter, shared paths, storage names, hostile input).
 */
internal abstract class RecorderRealFilesTests {
    protected abstract val files: FileAccess

    /** A new empty directory. */
    protected abstract fun newRoot(): String

    protected abstract fun deleteTree(path: String)

    protected lateinit var root: String
        private set

    @BeforeTest
    fun createRoot() {
        root = newRoot()
    }

    @AfterTest
    fun removeRoot() {
        deleteTree(root)
    }

    protected class Rig(val engine: ScriptedEngine, val recorder: AudioRecorder)

    private val rigs: MutableList<Rig> = mutableListOf()

    /**
     * [runTest] that releases every rig when the body ends, however it ends. A recorder left recording by a
     * failed assertion or a skipped test keeps its free-space watchdog scheduled, and [runTest] would then
     * advance virtual time for ever instead of reporting.
     */
    protected fun recorderTest(body: suspend TestScope.() -> Unit): TestResult = runTest {
        try {
            body()
        } finally {
            rigs.forEach { it.recorder.release() }
            rigs.clear()
        }
    }

    protected fun TestScope.rig(access: FileAccess = files): Rig {
        val engine = ScriptedEngine()
        val dispatcher = StandardTestDispatcher(testScheduler)
        return Rig(engine, createAudioRecorder(engine, access, dispatcher, testTimeSource)).also { rigs += it }
    }

    /**
     * Windows refuses to delete, move or replace a file the recorder holds open, so a test about a file that was
     * taken away or replaced asserts that refusal there instead: what it describes cannot happen.
     */
    protected val openFilesStayPut: Boolean = TestHost.pathSyntax == PathSyntax.WINDOWS

    protected fun request(
        outputs: List<FileOutput> = listOf(WavOutput()),
        directory: String = root,
    ): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(files = outputs),
        storage = RecordingStorage(directoryPath = directory),
    )

    protected fun into(path: String): RecordingRequest = request(listOf(WavOutput(path = path)))

    protected fun listing(directory: String = root): Set<String> =
        files.list(directory).getOrNull().orEmpty().map { TestPaths.join(directory, TestPaths.fileName(it)) }.toSet()

    protected fun TestScope.record(rig: Rig) {
        assertIs<RecorderResult.Success<*>>(rig.recorder.start())
        rig.engine.audio(200)
        testScheduler.runCurrent()
    }

    protected suspend fun TestScope.stopped(rig: Rig): RecordingResult {
        val result = assertIs<RecorderResult.Success<RecordingResult>>(rig.recorder.stop()).value
        testScheduler.runCurrent()
        return result
    }

    protected suspend fun TestScope.prepared(rig: Rig, request: RecordingRequest): List<String> {
        val prepared =
            assertIs<RecorderResult.Success<PreparedRecording>>(rig.recorder.prepare(request)).value
        testScheduler.runCurrent()
        return prepared.files.map { it.path }
    }

    private fun assertPlayable(result: RecordingResult, announced: List<String>) {
        assertEquals(announced, result.files.map { it.path })
        for (file in result.files) {
            assertTrue(file.complete, "$file")
            assertTrue(TestPaths.isInside(root, file.path) && file.path.endsWith(".wav"), file.path)
            val metadata = checkNotNull(files.metadata(file.path))
            assertEquals(FileKind.RegularFile, metadata.kind)
            assertTrue(metadata.sizeBytes > 44)
        }
    }

    @Test
    fun aRecordingLeavesExactlyItsFilesAndACancelledOneNothing() = recorderTest {
        val rig: Rig = rig()
        val outputs = listOf(WavOutput(), EncodedOutput(OutputId("flac"), Codec.Flac()))
        val announced: List<String> = prepared(rig, request(outputs))
        record(rig)
        stopped(rig)
        assertEquals(announced.toSet(), listing())
        prepared(rig, request(outputs))
        record(rig)
        assertIs<RecorderResult.Success<*>>(rig.recorder.cancel())
        testScheduler.runCurrent()
        assertEquals(announced.toSet(), listing())
        rig.recorder.release()
    }

    @Test
    fun everyFinishedFileIsPlayableAndNeverDeletedByTheRecorderItCameFrom() = recorderTest {
        val rig: Rig = rig()
        val kept: MutableList<String> = mutableListOf()

        var announced: List<String> = prepared(rig, request())
        record(rig)
        assertPlayable(stopped(rig), announced)
        kept += announced

        announced = prepared(rig, request())
        record(rig)
        rig.recorder.pause()
        rig.recorder.resume()
        assertPlayable(stopped(rig), announced)
        kept += announced

        announced = prepared(rig, request())
        record(rig)
        rig.engine.event(EngineEvent.Died(1))
        testScheduler.runCurrent()
        assertPlayable(assertIs<RecorderState.Interrupted>(rig.recorder.state.value).result, announced)
        kept += announced

        prepared(rig, request())
        rig.recorder.release()
        rig.recorder.release()
        testScheduler.runCurrent()
        assertEquals(kept.toSet(), listing())
    }

    @Test
    fun aResultTheAppDeletedIsPlainAbsence() = recorderTest {
        val rig: Rig = rig()
        prepared(rig, request())
        record(rig)
        files.delete(stopped(rig).files.single().path)
        rig.recorder.cancel()
        rig.recorder.stop()
        rig.recorder.release()
        testScheduler.runCurrent()
        assertEquals(emptySet(), listing())
    }

    @Test
    fun aDirectoryDeletedBeforeOrDuringARecording() = recorderTest {
        val rig: Rig = rig()
        val directory = TestPaths.join(root, "nested/deeper")
        prepared(rig, request(directory = directory))
        record(rig)
        if (openFilesStayPut) {
            assertFails { deleteTree(TestPaths.join(root, "nested")) }
            assertTrue(stopped(rig).files.single().complete)
            rig.recorder.release()
            return@recorderTest
        }
        deleteTree(TestPaths.join(root, "nested"))
        // The open file has lost its name: whatever stop answers, it does not call that a complete file.
        val outcome: RecorderResult<RecordingResult> = rig.recorder.stop()
        testScheduler.runCurrent()
        if (outcome is RecorderResult.Success) assertTrue(outcome.value.files.none { it.complete })
        rig.recorder.cancel()
        testScheduler.runCurrent()
        val announced: List<String> = prepared(rig, request(directory = directory))
        record(rig)
        assertTrue(stopped(rig).files.single().complete)
        assertEquals(announced.toSet(), listing(directory))
        rig.recorder.release()
    }

    @Test
    fun aFullVolumeMidRecordingKeepsTheFileAndNoLitter() = recorderTest {
        var full = false
        val scarce: FileAccess = object : FileAccess by files {
            override fun freeSpaceBytes(path: String): Long? = if (full) 0L else files.freeSpaceBytes(path)
        }
        val rig: Rig = rig(scarce)
        val announced: List<String> = prepared(rig, request())
        record(rig)
        full = true
        testScheduler.advanceTimeBy(60.seconds)
        testScheduler.runCurrent()
        val result: RecordingResult = stopped(rig)
        assertEquals(listOf<OutputError?>(OutputError.StorageLow), result.files.map { it.error })
        assertEquals(announced.toSet(), listing())
        rig.recorder.release()
    }

    @Test
    fun aParentThatIsAFileIsRefusedBeforeTheInputIsOpened() = recorderTest {
        files.writeAtomically(TestPaths.join(root, "plain"), byteArrayOf(1))
        val rig: Rig = rig()
        val result = rig.recorder.prepare(request(directory = TestPaths.join(root, "plain/inside")))
        assertIs<RecorderError.DirectoryNotWritable>(assertIs<RecorderResult.Failure>(result).error)
        assertTrue("open" !in rig.engine.calls, "${rig.engine.calls}")
        assertEquals(setOf(TestPaths.join(root, "plain")), listing())
    }

    @Test
    fun aPrepareThatFindsNoSpaceLeavesNothingOfItsOwn() = recorderTest {
        files.writeAtomically(TestPaths.join(root, "mine.wav"), byteArrayOf(1, 2, 3))
        val scarce: FileAccess = object : FileAccess by files {
            override fun createWriter(path: String, options: WriteOptions): FileResult<FileWriter> =
                FileResult.Failure(FileError.NoSpace(path))
        }
        val rig: Rig = rig(scarce)
        for (request in listOf(into(TestPaths.join(root, "mine.wav")), request())) {
            assertIs<RecorderResult.Failure>(rig.recorder.prepare(request))
            testScheduler.runCurrent()
        }
        assertEquals(setOf(TestPaths.join(root, "mine.wav")), listing())
        assertEquals(3L, files.metadata(TestPaths.join(root, "mine.wav"))?.sizeBytes)
    }

    @Test
    fun aRecorderThatGaveItsPathAwayNeverDeletesTheNextOnesFile() = recorderTest {
        val path = TestPaths.join(root, "shared.wav")
        val first: Rig = rig()
        val second: Rig = rig()
        prepared(first, into(path))
        if (openFilesStayPut) {
            // The second recorder cannot take the path over while the first one holds it; it can once it is let go.
            val refused: RecorderError =
                assertIs<RecorderResult.Failure>(second.recorder.prepare(into(path))).error
            assertIs<OutputError.File>(assertIs<RecorderError.OutputOpenFailed>(refused, "$refused").error)
            first.recorder.cancel()
            first.recorder.release()
            testScheduler.runCurrent()
            prepared(second, into(path))
        } else {
            prepared(second, into(path))
            first.recorder.cancel()
            first.recorder.release()
        }
        testScheduler.runCurrent()
        assertEquals(setOf(path), listing())
        record(second)
        assertTrue(stopped(second).files.single().complete)
    }

    @Test
    fun eightRecordersPreparingInOneNewDirectoryAtOnceAllComplete() = recorderTest {
        val directory = TestPaths.join(root, "a/b/c")
        val rigs: List<Rig> = List(8) { rig() }
        // The scripted microphones are apart: each recorder of the factory owns its own.
        val results = rigs.mapIndexed { index, rig ->
            async { rig.recorder.prepare(request(listOf(WavOutput(path = TestPaths.join(directory, "$index.wav"))), directory)) }
        }.awaitAll()
        testScheduler.runCurrent()
        assertTrue(results.all { it is RecorderResult.Success })
        for (rig in rigs) {
            record(rig)
            assertTrue(stopped(rig).files.single().complete)
        }
        assertEquals(List(8) { TestPaths.join(directory, "$it.wav") }.toSet(), listing(directory))
    }

    @Test
    fun randomOperationSequencesNeverLeaveLitter() = recorderTest {
        files.createDirectories(TestPaths.join(root, "taken.wav"))
        for (seed in 0 until 12) {
            val random = Random(seed)
            val rig: Rig = rig()
            val kept: MutableSet<String> = listing().filterTo(mutableSetOf()) { it.endsWith(".wav") }
            var session: List<String> = emptyList()
            repeat(40) { step ->
                val state: RecorderState = rig.recorder.state.value
                val active: Boolean = state is RecorderState.Ready || state is RecorderState.Recording ||
                    state is RecorderState.Paused
                when (random.nextInt(8)) {
                    0, 1 -> if (state !is RecorderState.Recording && state !is RecorderState.Paused) {
                        val explicit: Boolean = random.nextBoolean()
                        val wav = WavOutput(path = if (explicit) TestPaths.join(root, "e${random.nextInt(2)}.wav") else null)
                        // A second output whose path is a directory fails the prepare after the first file exists.
                        val failing: Boolean = random.nextInt(4) == 0
                        val outputs: List<FileOutput> =
                            if (failing) listOf(wav, WavOutput(OutputId("x"), path = TestPaths.join(root, "taken.wav"))) else listOf(wav)
                        val result = rig.recorder.prepare(request(outputs))
                        testScheduler.runCurrent()
                        session = if (result is RecorderResult.Success) result.value.files.map { it.path } else emptyList()
                        kept -= session.toSet()
                    }
                    2 -> if (state !is RecorderState.Ready && !active) {
                        rig.engine.openHold = CompletableDeferred()
                        val job = launch { rig.recorder.prepare(request()) }
                        testScheduler.runCurrent()
                        job.cancel()
                        testScheduler.runCurrent()
                        rig.engine.openHold = null
                    }
                    3 -> rig.recorder.start()
                    4 -> rig.recorder.pause()
                    5 -> rig.recorder.resume()
                    6 -> if (state is RecorderState.Recording || state is RecorderState.Paused) {
                        stopped(rig)
                        kept += session
                        session = emptyList()
                    }
                    else -> if (active) {
                        rig.recorder.cancel()
                        session = emptyList()
                    }
                }
                testScheduler.runCurrent()
                val expected: Set<String> = kept + session + TestPaths.join(root, "taken.wav")
                assertEquals(expected, listing(), "seed $seed step $step, state ${rig.recorder.state.value}")
            }
            rig.recorder.cancel()
            rig.recorder.release()
            testScheduler.runCurrent()
        }
    }

    @Test
    fun anOwnerOfASharedPathNeverLosesItsFileToAnotherRecorder() = recorderTest {
        files.createDirectories(TestPaths.join(root, "x"))
        val spellings: List<List<String>> = listOf("a", "b").map {
            // path-hygiene-ignore: PH4 the unnormalised spellings of one path are what the test is about
            listOf(TestPaths.join(root, "$it.wav"), "$root/./$it.wav", "$root/x/../$it.wav")
        }
        for (seed in 0 until 12) {
            val random = Random(seed)
            val rigs: List<Rig> = List(3) { rig() }
            val owner: MutableMap<Int, Int> = mutableMapOf()
            val holds: MutableMap<Int, Int> = mutableMapOf()
            val released: MutableSet<Int> = mutableSetOf()
            val log: MutableList<String> = mutableListOf()
            fun giveUp(index: Int) {
                val key: Int = holds.remove(index) ?: return
                if (owner[key] == index) owner.remove(key)
            }
            repeat(80) { step ->
                val index: Int = random.nextInt(3)
                if (index in released) return@repeat
                val rig: Rig = rigs[index]
                val state: RecorderState = rig.recorder.state.value
                val operation: Int = random.nextInt(9)
                log += "r$index $operation $state"
                when (operation) {
                    0, 1, 2 -> if (state !is RecorderState.Recording && state !is RecorderState.Paused) {
                        val key: Int = random.nextInt(2)
                        if (state is RecorderState.Ready) giveUp(index) else holds.remove(index)
                        val result = withTimeoutOrNull(5.seconds) {
                            rig.recorder.prepare(into(spellings[key][random.nextInt(3)]))
                        }
                        assertTrue(result != null, "seed $seed step $step: prepare hangs after ${log.takeLast(12)}")
                        if (result is RecorderResult.Success) {
                            holds[index] = key
                            owner[key] = index
                        }
                    }
                    3 -> rig.recorder.start()
                    4 -> rig.recorder.pause()
                    5 -> rig.recorder.resume()
                    6 -> rig.recorder.stop()
                    7 -> if (state is RecorderState.Ready || state is RecorderState.Recording ||
                        state is RecorderState.Paused
                    ) {
                        rig.recorder.cancel()
                        giveUp(index)
                    }
                    else -> if (random.nextInt(4) == 0) {
                        rig.recorder.release()
                        released += index
                        if (state is RecorderState.Ready) giveUp(index)
                    }
                }
                testScheduler.runCurrent()
                for ((key, holder) in owner) {
                    assertTrue(
                        files.metadata(spellings[key][0]) != null,
                        "seed $seed step $step: recorder $holder owns ${spellings[key][0]} but the file is gone",
                    )
                }
            }
            rigs.forEach { it.recorder.release() }
            testScheduler.runCurrent()
        }
    }

    @Test
    fun aDirectoryNameThatClimbsOutOfTheBaseIsNotWrittenOutsideIt() = recorderTest {
        val base = TestPaths.join(root, "base")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = ScriptedEngine()
        val fileSystem = FileAccessRecordingFileSystem(files, base)
        val recorder = DefaultAudioRecorder(
            engine = engine,
            encoders = AnyEncoder,
            monitor = FakeMonitor(),
            fileSinks = FakeSinks(FakeRecordingFileSystem()),
            fileSystem = fileSystem,
            workerContext = dispatcher,
            epochClock = EpochClock { 0 },
            timeSource = testTimeSource,
            owners = MicrophoneOwners(),
        )
        val outcome: Result<RecorderResult<PreparedRecording>> = runCatching {
            recorder.prepare(
                RecordingRequest(
                    outputs = RecordingOutputs(files = listOf(WavOutput())),
                    storage = RecordingStorage(directoryName = "../escaped"),
                ),
            )
        }
        testScheduler.runCurrent()
        assertNull(files.metadata(TestPaths.join(root, "escaped")), "$outcome")
        recorder.release()
    }

    @Test
    fun hostileExplicitPathsGiveATypedAnswerAndTheRecorderStaysUsable() = recorderTest {
        files.createDirectories(TestPaths.join(root, "folder.wav"))
        files.writeAtomically(TestPaths.join(root, "folder.wav/keep"), byteArrayOf(7))
        val rig: Rig = rig()
        val hostile: List<RecordingRequest> = listOf(
            into(TestPaths.join(root, "nul\u0000name.wav")),
            into(TestPaths.join(root, "n".repeat(10_000) + ".wav")),
            into(TestPaths.join(root, "folder.wav")),
            request(directory = TestPaths.join(root, "d".repeat(10_000))),
            request(directory = TestPaths.join(root, "nul\u0000dir")),
        )
        for (request in hostile) {
            val result = rig.recorder.prepare(request)
            testScheduler.runCurrent()
            assertIs<RecorderResult.Failure>(result)
            assertTrue(rig.recorder.state.value !is RecorderState.Preparing)
            rig.recorder.cancel()
            testScheduler.runCurrent()
        }
        assertEquals(setOf(TestPaths.join(root, "folder.wav")), listing())
        assertEquals(1L, files.metadata(TestPaths.join(root, "folder.wav/keep"))?.sizeBytes)
        val announced: List<String> = prepared(rig, request())
        record(rig)
        assertPlayable(stopped(rig), announced)
        rig.recorder.release()
    }
}
