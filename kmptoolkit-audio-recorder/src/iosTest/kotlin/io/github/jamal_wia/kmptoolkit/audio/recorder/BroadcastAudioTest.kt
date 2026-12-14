@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.BroadcastRingReader
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.Durability
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.WriteOptions
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

class BroadcastAudioTest {

    // timing-hygiene-ignore: TH4 create a directory with a random name that only this test instance uses and deletes
    private val directory: String = NSTemporaryDirectory() + NSUUID().UUIDString

    private val channel = BroadcastAudioChannel("group.test")
    private val path: String = "$directory/kmptoolkit-audio-app.ring"

    private val delivered: MutableList<Float> = mutableListOf()
    private val gaps: MutableList<Long> = mutableListOf()
    private val events: MutableList<EngineEvent> = mutableListOf()

    private val sink = object : EngineSink {
        override fun onAudio(
            generation: Long,
            track: Int,
            buffer: FloatArray,
            offset: Int,
            frames: Int,
            channelCount: Int,
            precision: CapturePrecision,
            captureTimeNanos: Long?,
            platformGapFrames: Long,
        ) {
            delivered += buffer.copyOfRange(offset, offset + frames * channelCount).toList()
            gaps += platformGapFrames
        }

        override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
            events += event
        }
    }

    init {
        NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
    }

    @AfterTest
    fun delete() {
        NSFileManager.defaultManager.removeItemAtPath(directory, null)
    }

    /** A forwarder whose heartbeat runs on the test's virtual time. */
    private fun TestScope.forwarder(of: BroadcastAudioChannel = channel) = BroadcastAudioForwarder(
        of,
        BroadcastOutputs(),
        { directory },
        StandardTestDispatcher(testScheduler),
        { testScheduler.currentTime * 1_000_000 },
    )

    private fun TestScope.reader() = BroadcastRingReader(
        { directory },
        StandardTestDispatcher(testScheduler),
        { testScheduler.currentTime * 1_000_000 },
    )

    private fun request(track: BroadcastTrack) = RecordingRequest(
        outputs = RecordingOutputs(files = listOf(WavOutput(path = "$directory/a.wav"))),
        sources = AudioSources.broadcastExtension(channel, track),
    )

    private fun exists(file: String): Boolean = NSFileManager.defaultManager.fileExistsAtPath(file)

    @Test
    fun ring_dropsWhatAWriteInProgressIsReplacing() {
        val writer = checkNotNull(BroadcastRingWriter.create(path, 48_000, 1, capacityFrames = 4, sessionId = 1))
        writer.write(floatArrayOf(1f, 2f, 3f, 4f), 4)
        writer.announce(6)

        val read = checkNotNull(readRing(path, position = 0))

        assertContentEquals(floatArrayOf(3f, 4f), read.samples)
        assertEquals(2, read.lostFrames)
    }

    @Test
    fun aLappedReader_reportsExactlyWhatItLost_andDeletesTheEndedRing() = runTest {
        val short = BroadcastAudioChannel("group.test", ringDuration = 1.milliseconds)
        val reader = reader()
        val forwarder = forwarder(short)
        reader.open(EngineOpenSpec(request(BroadcastTrack.APP_AUDIO), 1), sink)
        reader.start()
        runCurrent()

        // 48 frames fit into the ring.
        forwarder.write(BroadcastTrack.APP_AUDIO, PcmBlock(FloatArray(100) { 0.5f }, 100, 1, 48_000))
        forwarder.broadcastFinished()
        advanceTimeBy(20)
        runCurrent()
        reader.close()

        assertEquals(listOf(52L), gaps)
        assertEquals(48, delivered.size)
        assertEquals(false, exists(path))
    }

    @Test
    fun mixed_aSilentTrackStopsHoldingTheOtherBack_andASilentBroadcastGoesOn() = runTest {
        val reader = reader()
        val forwarder = forwarder()
        reader.open(EngineOpenSpec(request(BroadcastTrack.MIXED), 1), sink)
        reader.start()
        runCurrent()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
        forwarder.write(BroadcastTrack.MICROPHONE, block(0.25f))
        advanceTimeBy(20)
        runCurrent()

        // The microphone stops; the app audio goes on for 400 ms.
        repeat(20) {
            forwarder.write(BroadcastTrack.APP_AUDIO, block(0.125f))
            advanceTimeBy(20)
            runCurrent()
        }
        assertEquals(listOf(0.5f) + List(20) { 0.125f }, delivered)
        assertEquals(setOf(0L), gaps.toSet())

        // Both tracks silent, the extension alive: nothing ends.
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio), events)
        forwarder.broadcastFinished()
        advanceTimeBy(100)
        runCurrent()
        reader.close()

        assertEquals(
            listOf(EngineEvent.FirstAudio, EngineEvent.Interrupted(InterruptionReason.ProjectionStopped)),
            events,
        )
    }

    @Test
    fun aFileTheExtensionCouldNotWrite_isReportedOnceAlsoWhenItFailsAtTheEnd() = runTest {
        for (whenItFails in listOf("running", "at the end")) {
            events.clear()
            val files = FakeFileAccess()
            val access: FileAccess = object : FileAccess by files {
                override fun createWriter(path: String, options: WriteOptions): FileResult<FileWriter> {
                    if (whenItFails == "running") return FileResult.Failure(FileError.Io(path))
                    val created = files.createWriter(path, options) as FileResult.Success
                    val writer: FileWriter = created.value
                    return FileResult.Success(
                        object : FileWriter by writer {
                            override fun sync(durability: Durability): FileResult<Unit> =
                                FileResult.Failure(FileError.Io(path))
                        },
                    )
                }
            }
            val reader = reader()
            val forwarder = BroadcastAudioForwarder(
                channel,
                BroadcastOutputs(flac = true),
                { directory },
                StandardTestDispatcher(testScheduler),
                { testScheduler.currentTime * 1_000_000 },
                access,
            )
            reader.open(EngineOpenSpec(request(BroadcastTrack.APP_AUDIO), 1), sink)
            reader.start()
            runCurrent()
            forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
            advanceTimeBy(20)
            runCurrent()
            forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
            advanceTimeBy(20)
            runCurrent()
            forwarder.broadcastFinished()
            advanceTimeBy(100)
            runCurrent()
            reader.close()

            assertEquals(1, events.count { it == EngineEvent.ExtensionFileFailed }, whenItFails)
        }
    }

    @Test
    fun aBroadcastThatSendsNothingForAWhile_namesTheTimeAsAGap() = runTest {
        val reader = reader()
        val forwarder = forwarder()
        reader.open(EngineOpenSpec(request(BroadcastTrack.APP_AUDIO), 1), sink)
        reader.start()
        runCurrent()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
        advanceTimeBy(20)
        runCurrent()

        advanceTimeBy(2_000)
        runCurrent()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
        advanceTimeBy(20)
        runCurrent()
        reader.close()
        forwarder.broadcastFinished()

        val frames: Long = block(0.25f).frames.toLong()
        // 2020 ms passed between the two deliveries; the second brought one block of them.
        assertEquals(listOf(0L, 48_000L * 2_020 / 1_000 - frames), gaps)
    }

    @Test
    fun aPauseIsNoPartOfTheGapOfASilenceAfterIt() = runTest {
        val reader = reader()
        val forwarder = forwarder()
        reader.open(EngineOpenSpec(request(BroadcastTrack.APP_AUDIO), 1), sink)
        reader.start()
        runCurrent()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
        advanceTimeBy(20)
        runCurrent()
        reader.pause()
        advanceTimeBy(60_000)
        runCurrent()

        reader.resume()
        runCurrent()
        advanceTimeBy(300)
        runCurrent()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
        advanceTimeBy(20)
        runCurrent()
        reader.close()
        forwarder.broadcastFinished()

        val frames: Long = block(0.25f).frames.toLong()
        // 320 ms from the resume to the delivery; the minute of the pause is not missing.
        assertEquals(listOf(0L, 48_000L * 320 / 1_000 - frames), gaps)
    }

    @Test
    fun aHeartbeatThatStops_endsTheBroadcastOnce() = runTest {
        val extension = StandardTestDispatcher()
        val forwarder = BroadcastAudioForwarder(
            channel,
            BroadcastOutputs(),
            { directory },
            // A scheduler nothing advances: the process that stopped beating.
            extension,
            { testScheduler.currentTime * 1_000_000 },
        )
        val reader = reader()
        reader.open(EngineOpenSpec(request(BroadcastTrack.APP_AUDIO), 1), sink)
        reader.start()
        runCurrent()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f))
        advanceTimeBy(2_900)
        runCurrent()
        assertEquals(listOf<EngineEvent>(EngineEvent.FirstAudio), events)

        advanceTimeBy(5_000)
        runCurrent()
        reader.close()
        forwarder.broadcastFinished()

        assertEquals(
            listOf(EngineEvent.FirstAudio, EngineEvent.Interrupted(InterruptionReason.ProjectionStopped)),
            events,
        )
    }

    @Test
    fun deletingAnEndedRing_leavesTheOneThatReplacedIt() {
        val first = checkNotNull(BroadcastRingWriter.create(path, 48_000, 1, capacityFrames = 4, sessionId = 1))
        val following = RingFile(path)
        assertEquals(1, following.header()?.sessionId)
        val second = checkNotNull(BroadcastRingWriter.create(path, 48_000, 1, capacityFrames = 4, sessionId = 2))

        following.delete()

        assertEquals(2, readRingHeader(path)?.sessionId)
        first.finish()
        second.finish()
    }

    @Test
    fun aRingLeftByADeadExtension_endsNothingBeforeABroadcastRuns() = runTest {
        val dead = checkNotNull(BroadcastRingWriter.create(path, 48_000, 1, capacityFrames = 4, sessionId = 1))
        dead.write(floatArrayOf(0.9f), 1)
        val reader = reader()
        reader.open(EngineOpenSpec(request(BroadcastTrack.APP_AUDIO), 1), sink)
        reader.start()
        advanceTimeBy(10_000)
        runCurrent()
        reader.close()

        assertEquals(emptyList(), events)
    }

    @Test
    fun pcm_isDecodedFromInterleavedIntegersAndFloats() {
        val integers = byteArrayOf(0x00, 0x40, 0x00, 0xC0.toByte())
        assertContentEquals(
            floatArrayOf(0.5f, -0.5f),
            decodePcm(listOf(integers), 1, 2, 16, isFloat = false, isBigEndian = false),
        )
        val floats = byteArrayOf(0x00, 0x00, 0x80.toByte(), 0x3E)
        assertContentEquals(
            floatArrayOf(0.25f),
            decodePcm(listOf(floats), 1, 1, 32, isFloat = true, isBigEndian = false),
        )
    }

    private fun block(vararg samples: Float) = PcmBlock(samples, samples.size, 1, 48_000)

    @Test
    fun ring_wrapsAndTellsWhatWasOverwritten() {
        val writer = checkNotNull(BroadcastRingWriter.create(path, 48_000, 1, capacityFrames = 4, sessionId = 1))
        writer.write(floatArrayOf(1f, 2f, 3f), 3)
        writer.write(floatArrayOf(4f, 5f, 6f), 3)

        val read = checkNotNull(readRing(path, position = 1))

        assertContentEquals(floatArrayOf(3f, 4f, 5f, 6f), read.samples)
        assertEquals(1, read.lostFrames)
        assertEquals(6, read.nextPosition)
        writer.finish()
        assertEquals(true, readRingHeader(path)?.finished)
    }

    @Test
    fun aMissingOrForeignFile_isNoRing() {
        assertNull(readRing(path, 0))
    }

    @Test
    fun pcm_isDecodedFromBigEndianIntegersAndPlanarChannels() {
        val left = byteArrayOf(0x40, 0x00)
        val right = byteArrayOf(0xC0.toByte(), 0x00)

        val samples = decodePcm(listOf(left, right), 1, 2, 16, isFloat = false, isBigEndian = true)

        assertContentEquals(floatArrayOf(0.5f, -0.5f), samples)
        assertNull(decodePcm(listOf(left), 2, 1, 16, isFloat = false, isBigEndian = true))
    }

    @Test
    fun reader_deliversWhatFollowsItsStart_andReportsTheEnd() = runTest {
        val reader = reader()
        val forwarder = forwarder()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.9f))
        val request = RecordingRequest(
            outputs = RecordingOutputs(files = listOf(WavOutput(path = "$directory/a.wav"))),
            sources = AudioSources.broadcastExtension(channel, BroadcastTrack.MIXED),
        )
        assertIs<EngineOpenResult.Opened>(reader.open(EngineOpenSpec(request, 1), sink))
        assertEquals(EngineCallResult.Success, reader.start())

        forwarder.write(BroadcastTrack.APP_AUDIO, block(0.25f, 0.5f))
        runCurrent()
        forwarder.broadcastFinished()
        advanceTimeBy(100)
        runCurrent()
        reader.close()

        assertEquals(listOf(0.25f, 0.5f), delivered)
        assertEquals(listOf(0L), gaps)
        assertEquals(
            listOf(EngineEvent.FirstAudio, EngineEvent.Interrupted(InterruptionReason.ProjectionStopped)),
            events,
        )
    }
}
