@file:OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.sample.lab

import androidx.compose.runtime.Composable
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioFocus
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackState
import io.github.jamal_wia.kmptoolkit.audio.player.testing.FakeLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.testing.FakeAudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.testing.ScriptStep
import io.github.jamal_wia.kmptoolkit.audio.recorder.testing.ScriptedAudioInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.testing.createTestAudioRecorder
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.Paths
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

private const val DATA: String = "/lab"
private val CHECKLIST: String = Paths.join("/lab", "audio-lab-checklist.tsv")
private const val FRAMES: Int = 1_600

/** A 1 kHz tone at 16 kHz, one default chunk long. */
private fun tone(): FloatArray = FloatArray(FRAMES) { (0.5 * sin(2.0 * PI * 1000 * it / 16_000 + 0.1)).toFloat() }

/** The lab's platform over fakes: each recorder is the real one over its own scripted input, writing into [files]. */
private class FakeLabPlatform(
    private val test: TestScope,
    override val files: FakeFileAccess = FakeFileAccess().also { it.createDirectory(DATA) },
    private val script: List<ScriptStep> = listOf(
        ScriptStep.Audio(tone()),
        ScriptStep.Audio(tone()),
        ScriptStep.Audio(tone()),
    ),
) : LabPlatform {
    val inputs: MutableList<ScriptedAudioInput> = mutableListOf()
    val livePlayers: MutableList<Pair<LivePlaybackConfig, FakeLiveAudioPlayer>> = mutableListOf()
    val exported: MutableList<String> = mutableListOf()

    override val description: String = "fake"
    override val dataDirectory: String = DATA
    override val deviceOptions: List<String> = emptyList()

    override fun createRecorder(managesAudioSession: Boolean): AudioRecorder {
        val input = ScriptedAudioInput(script)
        inputs += input
        return createTestAudioRecorder(input, test.testTimeSource, StandardTestDispatcher(test.testScheduler), files)
    }

    override fun createInputs(managesAudioSession: Boolean): AudioInputs = FakeAudioInputs()

    override fun createLivePlayer(config: LivePlaybackConfig, managesAudioSession: Boolean): LiveAudioPlayer =
        FakeLiveAudioPlayer(config, StandardTestDispatcher(test.testScheduler)).also { livePlayers += config to it }

    override fun createFilePlayer(managesAudioSession: Boolean): AudioPlayer? = null

    override fun deviceSources(option: Int, processId: Long?): AudioSources? = null

    override fun requestPermission(onResult: (String) -> Unit) {
        onResult("granted")
    }

    override fun openFile(path: String): String = "opened $path"

    override fun exportText(text: String): String {
        exported += text
        return "exported"
    }

    @Composable
    override fun Extras(controller: LabController) {
    }
}

/**
 * Runs [block] with a controller factory; everything happens on the test's scheduler and ends with the test. The
 * recorders and players are released at the end: a recording left running keeps its storage watchdog ticking, and the
 * scheduler would never become idle.
 */
private fun labTest(block: suspend TestScope.(controller: (FakeLabPlatform) -> LabController) -> Unit) = runTest {
    val job = Job()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val controllers: MutableList<LabController> = mutableListOf()
    try {
        block { platform: FakeLabPlatform ->
            LabController(platform, CoroutineScope(job + dispatcher), dispatcher).also { controllers += it }
        }
    } finally {
        controllers.forEach {
            it.releasePlayers()
            it.recorder.value.release()
        }
        job.cancel()
    }
}

private fun TestScope.record(controller: LabController, input: () -> ScriptedAudioInput) {
    controller.prepare()
    testScheduler.runCurrent()
    controller.start()
    input().play()
    testScheduler.runCurrent()
}

private fun TestScope.stop(controller: LabController) {
    controller.stop()
    testScheduler.runCurrent()
}

private fun TestScope.compare(controller: LabController): String {
    controller.compareStream()
    testScheduler.runCurrent()
    return controller.log.value.last { "stream vs WAV" in it }
}

private fun stored(platform: FakeLabPlatform): Pair<String, Map<String, ChecklistEntry>> {
    val read: FileResult<ByteArray> = platform.files.readBytes(CHECKLIST, 1L shl 20)
    return Checklist.decode(assertIs<FileResult.Success<ByteArray>>(read).value.decodeToString())
}

class LabControllerStreamTest {
    @Test
    fun aRecordedStreamComparesAsSameValuesAndAnAlteredFileAsDifferent() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        val lab: LabController = controller(platform)
        record(lab) { platform.inputs.last() }
        stop(lab)

        assertTrue("SAME VALUES (chunks compared 3, mismatched 0, not in file 0" in compare(lab), compare(lab))

        val path: String = assertNotNull(lab.result.value).files.single().path
        val access: FileAccess = platform.files
        val bytes: ByteArray = assertIs<FileResult.Success<ByteArray>>(access.readBytes(path, 1L shl 20)).value
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        platform.files.createFile(path, bytes)

        assertTrue("DIFFERENT (chunks compared 3, mismatched 1, not in file 0" in compare(lab), compare(lab))
    }

    @Test
    fun aNewRecorderDuringARunCountsTheNextRecordingFromItsFirstChunk() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        val lab: LabController = controller(platform)
        record(lab) { platform.inputs.last() }
        assertEquals(3, lab.stats.value.chunks)

        lab.releaseRecorder()
        testScheduler.runCurrent()
        record(lab) { platform.inputs.last() }

        assertEquals(2, platform.inputs.size)
        assertEquals(3, lab.stats.value.chunks)
        assertEquals(3L * FRAMES, lab.stats.value.position)
        stop(lab)
        assertTrue("SAME VALUES (chunks compared 3," in compare(lab), compare(lab))
    }

    @Test
    fun anInterruptedRecordingIsKeptAsTheResult() = labTest { controller ->
        val platform = FakeLabPlatform(
            this,
            script = listOf(
                ScriptStep.Audio(tone()),
                ScriptStep.Event(EngineEvent.Interrupted(InterruptionReason.InputDeviceLost)),
            ),
        )
        val lab: LabController = controller(platform)

        record(lab) { platform.inputs.last() }

        assertIs<RecorderState.Interrupted>(lab.recorder.value.state.value)
        assertEquals(FRAMES.toLong(), assertNotNull(lab.result.value).frames)
    }
}

class LabControllerChecklistTest {
    @Test
    fun rowsMarkedInTwoProcessesAreAllKept() = labTest { controller ->
        val main = FakeLabPlatform(this)
        val isolated = FakeLabPlatform(this, files = main.files)
        val mainLab: LabController = controller(main)
        val isolatedLab: LabController = controller(isolated)
        testScheduler.runCurrent()

        mainLab.setEntry("A1") { it.copy(verdict = Verdict.PASS) }
        mainLab.setDevice("Pixel")
        testScheduler.runCurrent()
        isolatedLab.setEntry("A15") { it.copy(verdict = Verdict.FAIL) }
        testScheduler.runCurrent()

        val (device, rows) = stored(main)
        assertEquals("Pixel", device)
        assertEquals(Verdict.PASS, rows["A1"]?.verdict)
        assertEquals(Verdict.FAIL, rows["A15"]?.verdict)
        assertEquals(rows, isolatedLab.checklist.value)

        mainLab.exportChecklist()
        testScheduler.runCurrent()
        assertTrue(main.exported.single().lines().any { it.startsWith("A15 | FAIL |") })
    }

    @Test
    fun anEditMadeBeforeTheFileIsReadKeepsTheOtherRows() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        platform.files.createFile(
            CHECKLIST,
            Checklist.encode("Pixel", mapOf("A1" to ChecklistEntry(Verdict.PASS))).encodeToByteArray(),
        )
        val lab: LabController = controller(platform)

        // Nothing has run yet: the load is still queued.
        lab.setEntry("A2") { it.copy(verdict = Verdict.FAIL) }
        testScheduler.runCurrent()

        val expected: Map<String, ChecklistEntry> =
            mapOf("A1" to ChecklistEntry(Verdict.PASS), "A2" to ChecklistEntry(Verdict.FAIL))
        assertEquals("Pixel" to expected, stored(platform))
        assertEquals(expected, lab.checklist.value)
        assertEquals("Pixel", lab.device.value)
    }
}

class LabControllerLivePlayerTest {
    @Test
    fun theLoopAndTheFrequencyKeepTheRecordingsFormatWhenTheFormChanges() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        val lab: LabController = controller(platform)
        lab.prepare()
        testScheduler.runCurrent()
        lab.change { it.copy(sampleRate = 48_000, channels = 2) }

        lab.setFeed(LiveFeed.LOOP)
        lab.start()
        platform.inputs.last().play()
        testScheduler.runCurrent()

        val format = platform.livePlayers.single().first.format
        assertEquals(16_000 to 1, format.sampleRate to format.channelCount)
        val frequency: Float = assertNotNull(lab.stats.value.frequency)
        assertTrue(frequency > 990f && frequency < 1010f, "found $frequency")
    }

    @Test
    fun aChangedRateReleasesTheOpenPlayer() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        val lab: LabController = controller(platform)
        lab.setFeed(LiveFeed.LOOP)

        lab.change { it.copy(sampleRate = 48_000) }

        assertEquals(LiveFeed.OFF, lab.feed.value)
        lab.setFeed(LiveFeed.LOOP)
        assertEquals(listOf(16_000, 48_000), platform.livePlayers.map { it.first.format.sampleRate })
        assertEquals(LivePlaybackState.Released, platform.livePlayers.first().second.state.value)
    }

    @Test
    fun aChangedAudioFocusReleasesTheOpenPlayerAndReachesTheNextOne() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        val lab: LabController = controller(platform)
        lab.setFeed(LiveFeed.LOOP)

        lab.setLiveFocus(LiveAudioFocus.MIX)

        assertEquals(LiveFeed.OFF, lab.feed.value)
        assertEquals(LivePlaybackState.Released, platform.livePlayers.single().second.state.value)
        lab.setFeed(LiveFeed.LOOP)
        assertEquals(
            listOf(LiveAudioFocus.BY_USAGE, LiveAudioFocus.MIX),
            platform.livePlayers.map { it.first.audioFocus },
        )
    }

    @Test
    fun aRecordingPreparedInAnotherFormatReopensTheLoop() = labTest { controller ->
        val platform = FakeLabPlatform(this)
        val lab: LabController = controller(platform)
        lab.prepare()
        testScheduler.runCurrent()
        lab.change { it.copy(sampleRate = 48_000) }
        // Opened for the recording under way, not for the form.
        lab.setFeed(LiveFeed.LOOP)
        lab.cancel()
        testScheduler.runCurrent()

        lab.prepare()
        testScheduler.runCurrent()

        assertEquals(LiveFeed.LOOP, lab.feed.value)
        assertEquals(listOf(16_000, 48_000), platform.livePlayers.map { it.first.format.sampleRate })
    }
}
