@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
}
