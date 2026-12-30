@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

internal class RecordingSink : DesktopCaptureSink {
    val blocks: LinkedBlockingQueue<List<Float>> = LinkedBlockingQueue()
    val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()
    var onBlock: () -> Unit = {}

    override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
        onBlock()
        blocks.put(buffer.take(frames))
    }

    override fun onError(error: DesktopAudioException) {
        errors.put(error)
    }
}

/** Gives the blocks the test queued, then nothing (zero frames). */
private class QueueSource(vararg blocks: FloatArray) : DesktopRenderSource {
    private val queued: LinkedBlockingQueue<FloatArray> = LinkedBlockingQueue(blocks.toList())
    val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()

    override fun read(buffer: FloatArray, frames: Int): Int {
        val block: FloatArray = queued.poll() ?: return 0
        block.copyInto(buffer)
        return block.size
    }

    override fun onError(error: DesktopAudioException) {
        errors.put(error)
    }
}

class JavaSoundStreamsTest {

    private val line = FakeCaptureLine()
    private val sink = RecordingSink()
    private val mono16 = DesktopStreamFormat(8_000, 1, DesktopSampleFormat.INT16)

    private fun capture(format: DesktopStreamFormat = mono16): JavaSoundCaptureStream =
        JavaSoundCaptureStream(line, format, 4, sink)

    @Test
    fun sixteenBitSamplesReachTheSinkAsFloats() {
        val stream: JavaSoundCaptureStream = capture()
        stream.start()
        line.script.put(int16Bytes(16_384, -32_768, 0))

        assertEquals(listOf(0.5f, -1f, 0f), sink.blocks.next())
        stream.close()
    }

    @Test
    fun packedTwentyFourAndThirtyTwoBitSamplesReachTheSinkAsFloats() {
        val packed = byteArrayOf(0, 0, 0x40, 0, 0, 0x80.toByte(), 0, 0, 0)
        val wide: ByteArray = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1 shl 30).putInt(Int.MIN_VALUE).putInt(0).array()
        for ((sampleFormat, bytes) in listOf(DesktopSampleFormat.INT24 to packed, DesktopSampleFormat.INT32 to wide)) {
            val stream: JavaSoundCaptureStream = capture(DesktopStreamFormat(8_000, 1, sampleFormat))
            stream.start()
            line.script.put(bytes)

            assertEquals(listOf(0.5f, -1f, 0f), sink.blocks.next())
            stream.close()
        }
    }

    @Test
    fun floatSamplesReachTheSinkUnchanged() {
        val stream: JavaSoundCaptureStream = capture(DesktopStreamFormat(8_000, 1, DesktopSampleFormat.FLOAT32))
        stream.start()
        line.script.put(float32Bytes(0.25f, -0.75f))

        assertEquals(listOf(0.25f, -0.75f), sink.blocks.next())
        stream.close()
    }

    @Test
    fun nothingIsDeliveredAfterStopReturnsAndARestartDropsWhatArrivedMeanwhile() {
        val stream: JavaSoundCaptureStream = capture()
        stream.start()
        line.script.put(int16Bytes(1))
        sink.blocks.next()

        stream.stop()
        line.script.put(int16Bytes(2))
        assertTrue(sink.blocks.isEmpty())

        stream.start()
        line.script.put(int16Bytes(16_384))
        assertEquals(listOf(0.5f), sink.blocks.next())
        stream.close()
    }

    @Test
    fun stopReturnsOnlyAfterTheCallbackInProgressHasFinished() {
        val stream: JavaSoundCaptureStream = capture()
        val entered: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        val gate: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        val order: LinkedBlockingQueue<String> = LinkedBlockingQueue()
        sink.onBlock = {
            entered.put(Unit)
            gate.next()
            order.put("callback finished")
        }
        stream.start()
        line.script.put(int16Bytes(1))
        entered.next()

        val stopper = Thread {
            stream.stop()
            order.put("stop returned")
        }
        stopper.start()
        while (line.calls.next() != "stop") continue
        gate.put(Unit)

        assertEquals("callback finished", order.next())
        assertEquals("stop returned", order.next())
        stream.close()
    }

    @Test
    fun stoppingFromTheSinkDoesNotDeadlockAndTheStreamStartsAgain() {
        val stream: JavaSoundCaptureStream = capture()
        val stopped: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        sink.onBlock = {
            sink.onBlock = {}
            stream.stop()
            stopped.put(Unit)
        }
        stream.start()
        line.script.put(int16Bytes(1))
        stopped.next()
        sink.blocks.next()

        stream.start()
        line.script.put(int16Bytes(16_384))
        assertEquals(listOf(0.5f), sink.blocks.next())
        stream.close()
    }

    @Test
    fun aRestartFromTheSinkDecodesNothingUntilThatCallbackReturns() {
        val entered: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        val gate: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        val kept: LinkedBlockingQueue<Float> = LinkedBlockingQueue()
        lateinit var stream: JavaSoundCaptureStream
        var calls = 0
        val restarting = object : DesktopCaptureSink {
            override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                if (calls++ == 0) {
                    stream.stop()
                    stream.start()
                    entered.put(Unit)
                    gate.next()
                }
                kept.put(buffer[0])
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        stream = JavaSoundCaptureStream(line, mono16, 4, restarting)
        stream.start()
        line.script.put(int16Bytes(16_384))
        entered.next()
        line.script.put(int16Bytes(-16_384))
        gate.put(Unit)

        assertEquals(0.5f, kept.next())
        assertEquals(-0.5f, kept.next())
        stream.close()
    }

    @Test
    fun restartingAndStoppingFromTheSameCallbackDoesNotDeadlock() {
        val stream: JavaSoundCaptureStream = capture()
        val done: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        sink.onBlock = {
            sink.onBlock = {}
            stream.stop()
            stream.start()
            stream.stop()
            done.put(Unit)
        }
        stream.start()
        line.script.put(int16Bytes(1))
        done.next()
        sink.blocks.next()

        stream.start()
        line.script.put(int16Bytes(16_384))
        assertEquals(listOf(0.5f), sink.blocks.next())
        stream.close()
    }

    @Test
    fun aStreamThatFailedStartsAgain() {
        val stream: JavaSoundCaptureStream = capture()
        sink.onBlock = {
            sink.onBlock = {}
            error("sink failed")
        }
        stream.start()
        line.script.put(int16Bytes(1))
        sink.errors.next()

        stream.start()
        line.script.put(int16Bytes(16_384))

        assertEquals(listOf(0.5f), sink.blocks.next())
        stream.close()
    }

    @Test
    fun aBlockFlushedWhileItWasReadIsNotWritten() {
        val output = FakeRenderLine()
        lateinit var stream: JavaSoundRenderStream
        var reads = 0
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int {
                val value: Float = if (reads++ == 0) 0.5f else 0.125f
                if (reads == 1) stream.flush()
                buffer.fill(value)
                return frames
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        stream = JavaSoundRenderStream(output, mono16, 4, source)
        stream.start()
        output.permits.put(8)

        assertContentEquals(int16Bytes(4_096, 4_096, 4_096, 4_096), output.written.next())
        stream.close()
    }

    @Test
    fun bytesHandedToTheLineWhileItWasFlushedAreDiscardedToo() {
        val output = FakeRenderLine()
        val events: LinkedBlockingQueue<String> = LinkedBlockingQueue()
        lateinit var stream: JavaSoundRenderStream
        var writes = 0
        val flushedDuringWrite = object : RenderLine by output {
            override fun write(buffer: ByteArray, offset: Int, length: Int): Int {
                val accepted: Int = output.write(buffer, offset, length)
                events.put("write " + accepted)
                if (writes++ == 0) stream.flush()
                return accepted
            }

            override fun flush() {
                events.put("flush")
            }
        }
        stream = JavaSoundRenderStream(
            flushedDuringWrite,
            mono16,
            4,
            QueueSource(floatArrayOf(0.5f, 0.25f, -0.5f, -0.25f), floatArrayOf(0.125f, 0.125f, 0.125f, 0.125f)),
        )
        stream.start()
        output.permits.put(4)
        output.written.next()
        output.permits.put(8)

        assertContentEquals(int16Bytes(4_096, 4_096, 4_096, 4_096), output.written.next())
        assertEquals(listOf("write 4", "flush", "flush", "write 8"), List(4) { events.next() })
        stream.close()
    }

    @Test
    fun closeReleasesTheLineOnceAndAClosedStreamDoesNotStart() {
        val stream: JavaSoundCaptureStream = capture()
        stream.start()
        stream.close()
        stream.close()
        stream.start()
        stream.stop()

        assertEquals(listOf("flush", "start", "stop", "close"), line.calls.toList())
    }

    @Test
    fun aLineThatKeepsReturningNothingIsReportedAsLost() {
        val stream: JavaSoundCaptureStream = capture()
        stream.start()
        repeat(MAX_EMPTY_TRANSFERS) { line.script.put(ByteArray(0)) }

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun aSinkThatThrowsEndsTheStreamWithAnError() {
        val stream: JavaSoundCaptureStream = capture()
        sink.onBlock = { error("sink failed") }
        stream.start()
        line.script.put(int16Bytes(1))

        assertEquals(DesktopAudioError.FAILED, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun renderedSamplesAreClippedAndAShortSourceIsPaddedWithSilence() {
        val output = FakeRenderLine()
        val stream = JavaSoundRenderStream(output, mono16, 4, QueueSource(floatArrayOf(0.5f, 2f, -2f)))
        stream.start()
        output.permits.put(8)

        assertContentEquals(int16Bytes(16_384, 32_767, -32_768, 0), output.written.next())
        stream.close()
    }

    @Test
    fun aPauseInTheMiddleOfABlockKeepsTheRestForTheResume() {
        val output = FakeRenderLine()
        val stream = JavaSoundRenderStream(output, mono16, 4, QueueSource(floatArrayOf(0.5f, 0.25f, -0.5f, -0.25f)))
        stream.start()
        output.permits.put(4)
        assertContentEquals(int16Bytes(16_384, 8_192), output.written.next())

        stream.stop()
        stream.start()
        output.permits.put(4)

        assertContentEquals(int16Bytes(-16_384, -8_192), output.written.next())
        stream.close()
    }

    @Test
    fun flushDropsTheRestOfTheBlockBeingWritten() {
        val output = FakeRenderLine()
        val stream = JavaSoundRenderStream(
            output,
            mono16,
            4,
            QueueSource(floatArrayOf(0.5f, 0.25f, -0.5f, -0.25f), floatArrayOf(0.125f, 0.125f, 0.125f, 0.125f)),
        )
        stream.start()
        output.permits.put(4)
        output.written.next()
        stream.stop()
        stream.flush()
        stream.start()
        output.permits.put(8)

        assertContentEquals(int16Bytes(4_096, 4_096, 4_096, 4_096), output.written.next())
        stream.close()
    }

    private fun TestScope.watch(present: () -> Boolean = { true }): DesktopStallWatch =
        DesktopStallWatch(backgroundScope, present = present)

    private fun TestScope.tick() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    @Test
    fun aReadThatNeverReturnsIsReportedAsLostAfterFourSecondsWithoutProgress() = runTest {
        val stream = JavaSoundCaptureStream(line, mono16, 4, sink, watch())
        stream.start()
        line.reads.next()
        runCurrent()

        repeat(3) { tick() }
        assertEquals(listOf("flush", "start"), line.calls.toList())
        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        assertTrue("stop" in line.calls)
        stream.close()
    }

    @Test
    fun aLineThatKeepsMovingSoundIsNotLost() = runTest {
        val stream = JavaSoundCaptureStream(line, mono16, 4, sink, watch())
        stream.start()
        line.reads.next()
        runCurrent()
        repeat(4) {
            line.script.put(int16Bytes(1))
            sink.blocks.next()
            line.reads.next()
            tick()
        }

        assertTrue(sink.errors.isEmpty())
        assertEquals(listOf("flush", "start"), line.calls.toList())
        stream.close()
    }

    @Test
    fun aWriteThatNeverReturnsIsReportedAsLost() = runTest {
        val output = FakeRenderLine()
        val source = QueueSource()
        val stream = JavaSoundRenderStream(output, mono16, 4, source, watch())
        stream.start()
        output.writes.next()
        runCurrent()

        repeat(4) { tick() }

        assertEquals(DesktopAudioError.DEVICE_LOST, source.errors.next().error)
        stream.close()
    }

    @Test
    fun aDeviceThatLeftTheListIsLostAtTheNextTick() = runTest {
        var present = true
        val stream = JavaSoundCaptureStream(line, mono16, 4, sink, watch { present })
        stream.start()
        line.reads.next()
        runCurrent()

        present = false
        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun thePlayedPositionFollowsTheDeviceAndNotTheWrites() {
        val output = FakeRenderLine()
        val stream = JavaSoundRenderStream(output, mono16, 4, QueueSource())
        stream.start()
        output.writes.next()
        output.permits.put(8)
        output.writes.next()
        assertEquals(0L, stream.playedFrames.value)

        output.position.value = 3
        output.permits.put(8)
        output.writes.next()
        assertEquals(3L, stream.playedFrames.value)

        // Never past what was handed over.
        output.position.value = 100
        output.permits.put(8)
        output.writes.next()
        assertEquals(12L, stream.playedFrames.value)
        stream.close()
    }

    @Test
    fun whatAFlushDiscardsCountsAsPlayedAndThePositionIsReadAfresh() {
        val output = FakeRenderLine()
        val stream = JavaSoundRenderStream(output, mono16, 4, QueueSource())
        stream.start()
        output.writes.next()
        output.permits.put(8)
        output.writes.next()
        output.position.value = 1
        // The flush releases the blocked write; the block it held is dropped.
        stream.flush()
        output.writes.next()
        assertEquals(8L, stream.playedFrames.value)
        // The stream thread flushes the line once more, which ends one empty write.
        output.writes.next()

        output.position.value = 3
        output.permits.put(8)
        output.writes.next()
        assertEquals(10L, stream.playedFrames.value)
        stream.close()
    }

    @Test
    fun aPositionThatNeverMovesStillAdvancesByWhatTheLineCannotHold() {
        val output = FakeRenderLine()
        output.bufferFrames = 4
        val stream = JavaSoundRenderStream(output, mono16, 4, QueueSource())
        stream.start()
        output.writes.next()
        output.permits.put(8)
        output.writes.next()
        assertEquals(0L, stream.playedFrames.value)

        output.permits.put(8)
        output.writes.next()
        assertEquals(4L, stream.playedFrames.value)
        stream.close()
    }
}
