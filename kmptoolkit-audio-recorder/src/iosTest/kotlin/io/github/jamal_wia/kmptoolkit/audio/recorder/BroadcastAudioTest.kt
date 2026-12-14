@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.BroadcastRingReader
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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

    private fun forwarder() = BroadcastAudioForwarder(channel, BroadcastOutputs()) { directory }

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
        val dispatcher = StandardTestDispatcher(testScheduler)
        val reader = BroadcastRingReader({ directory }, dispatcher)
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
