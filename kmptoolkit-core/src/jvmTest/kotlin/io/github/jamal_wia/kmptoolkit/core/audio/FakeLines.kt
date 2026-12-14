@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow

/** A hang bound only: a test that waits this long has failed. */
private const val HANG_SECONDS: Long = 60L

internal fun <T : Any> LinkedBlockingQueue<T>.next(): T =
    checkNotNull(poll(HANG_SECONDS, TimeUnit.SECONDS)) { "nothing arrived within $HANG_SECONDS s" }

/** A capture line whose reads return what the test puts into [script]; an empty array is a read that moved nothing. */
internal class FakeCaptureLine : CaptureLine {
    val script: LinkedBlockingQueue<ByteArray> = LinkedBlockingQueue()
    val calls: LinkedBlockingQueue<String> = LinkedBlockingQueue()

    /** Gets an entry each time the stream thread enters [read]. */
    val reads: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()

    override fun start() {
        calls.put("start")
    }

    override fun stop() {
        calls.put("stop")
        script.put(ByteArray(0))
    }

    override fun flush() {
        calls.put("flush")
        script.clear()
    }

    override fun read(buffer: ByteArray, length: Int): Int {
        reads.put(Unit)
        val chunk: ByteArray = script.next()
        chunk.copyInto(buffer)
        return chunk.size
    }

    override fun close() {
        calls.put("close")
    }
}

/** A render line that accepts as many bytes per write as the test permits; [written] gets what was accepted. */
internal class FakeRenderLine : RenderLine {
    val permits: LinkedBlockingQueue<Int> = LinkedBlockingQueue()
    val written: LinkedBlockingQueue<ByteArray> = LinkedBlockingQueue()

    /** Gets an entry each time the stream thread enters [write]. */
    val writes: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()

    /** What the device has played; the test moves it. */
    val position: MutableStateFlow<Long> = MutableStateFlow(0L)

    override val framePosition: Long get() = position.value

    override var bufferFrames: Long = 1_000_000L

    override fun start() {
        permits.clear()
    }

    override fun stop() {
        permits.put(0)
    }

    override fun flush() {
        permits.put(0)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int): Int {
        writes.put(Unit)
        val accepted: Int = minOf(permits.next(), length)
        if (accepted > 0) written.put(buffer.copyOfRange(offset, offset + accepted))
        return accepted
    }

    override fun close() = Unit
}

/** A catalog over fixed devices and lines; it rejects the sample formats in [rejected]. */
internal class FakeLineCatalog(
    var current: List<DesktopDevice> = emptyList(),
    val capture: FakeCaptureLine = FakeCaptureLine(),
    val render: FakeRenderLine = FakeRenderLine(),
    var rejected: Map<DesktopSampleFormat, DesktopAudioError> = emptyMap(),
) : LineCatalog {
    var looks: Int = 0

    override fun deviceNames(): List<String> = current.map { it.name }

    override fun devices(): List<DesktopDevice> {
        looks++
        return current
    }

    private fun check(format: DesktopStreamFormat) {
        rejected[format.sampleFormat]?.let { throw DesktopAudioException(it) }
    }

    override fun openCapture(deviceId: String?, format: DesktopStreamFormat, bufferFrames: Int): CaptureLine {
        check(format)
        return capture
    }

    override fun openRender(deviceId: String?, format: DesktopStreamFormat, bufferFrames: Int): RenderLine {
        check(format)
        return render
    }
}

internal fun int16Bytes(vararg values: Int): ByteArray {
    val buffer: ByteBuffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buffer.putShort(it.toShort()) }
    return buffer.array()
}

internal fun float32Bytes(vararg values: Float): ByteArray {
    val buffer: ByteBuffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buffer.putFloat(it) }
    return buffer.array()
}
