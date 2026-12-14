@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.RateConversion
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val FLOAT_FRAMES: Int = 480

/** A hang guard: it only turns a regression that would hang into a failure. */
private const val GUARD_SECONDS: Long = 60

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioRecordEngineTest {

    private val harness = CaptureHarness()

    private suspend fun open(
        engine: AudioRecordEngine,
        build: RequestBuilder.() -> Unit = {},
    ): EngineOpenResult = engine.open(EngineOpenSpec(request(build), generation = 7), harness.sink)

    private fun FakeRecord.floats(vararg values: Float) {
        floatReads.add { destination ->
            values.copyInto(destination)
            values.size
        }
    }

    @Test
    fun `float audio is delivered as read with the generation and first-audio first`() = runTest {
        val engine = harness.engine()

        val opened = assertIs<EngineOpenResult.Opened>(open(engine))
        engine.start()
        val record = harness.records.built.single()
        record.floats(0.25f, -0.5f)
        record.floats(1f)
        harness.loops.run(steps = 2)

        assertEquals(CapturePrecision.FLOAT32, opened.format.capturePrecision)
        assertNull(opened.format.resampledFrom)
        assertEquals(PcmEncoding.FLOAT32, record.spec.encoding)
        assertEquals(listOf(listOf(0.25f, -0.5f), listOf(1f)), harness.sink.blocks.map { it.samples })
        assertEquals(listOf(7L, 7L), harness.sink.blocks.map { it.generation })
        assertEquals(listOf<Pair<Int, EngineEvent>>(0 to EngineEvent.FirstAudio), harness.sink.events)
    }

    @Test
    fun `refused float falls back to 16 bit with exact scaling`() = runTest {
        harness.records.refused = { it.encoding == PcmEncoding.FLOAT32 }
        val engine = harness.engine()

        val opened = assertIs<EngineOpenResult.Opened>(open(engine) { format = CaptureFormat(sampleFormat = SampleFormat.INT16) })
        engine.start()
        harness.records.built.single().shortReads.add {
            it[0] = Short.MIN_VALUE
            it[1] = 16_384
            2
        }
        harness.loops.run()

        assertEquals(CapturePrecision.INT16, opened.format.capturePrecision)
        assertEquals(listOf(-1f, 0.5f), harness.sink.blocks.single().samples)
    }

    @Test
    fun `high precision requests decode 24 and 32 bit little-endian samples`() = runTest {
        harness.records.refused = { it.encoding == PcmEncoding.FLOAT32 || it.encoding == PcmEncoding.INT32 }
        val engine = harness.engine()
        open(engine)
        engine.start()
        harness.records.built.single().byteReads.add {
            // -8388608 and 4194304 in three bytes.
            byteArrayOf(0, 0, 0x80.toByte(), 0, 0, 0x40).copyInto(it)
            6
        }
        harness.loops.run()

        assertEquals(listOf(-1f, 0.5f), harness.sink.blocks.single().samples)
        assertEquals(CapturePrecision.INT24, harness.sink.blocks.single().precision)
    }

    @Test
    fun `no encoding opens is unsupported and nothing stays open`() = runTest {
        harness.records.refused = { true }

        val result = open(harness.engine())

        val error = assertIs<RecorderError.UnsupportedFormat>(assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(48_000, error.requested.sampleRate)
        assertTrue("route.close" in harness.log.calls)
        assertTrue(harness.records.built.isEmpty())
    }

    @Test
    fun `a refused rate is delivered at a fallback rate only when resampling is allowed`() = runTest {
        harness.records.refused = { it.sampleRate == 96_000 }
        val engine = harness.engine()
        val format = CaptureFormat(sampleRate = 96_000, rateConversion = RateConversion.ALLOW_LIBRARY_RESAMPLER)

        val opened = assertIs<EngineOpenResult.Opened>(open(engine) { this.format = format })

        assertEquals(48_000, opened.format.resampledFrom)
        val strict = CaptureFormat(sampleRate = 96_000, rateConversion = RateConversion.PLATFORM_ONLY)
        assertIs<EngineOpenResult.Refused>(open(engine) { this.format = strict })
    }

    @Test
    fun `a record rebuilt on resume keeps the reported rate`() = runTest {
        harness.records.refused = { it.sampleRate == 96_000 }
        val engine = harness.engine()
        val format = CaptureFormat(sampleRate = 96_000, rateConversion = RateConversion.ALLOW_LIBRARY_RESAMPLER)
        open(engine) { this.format = format }
        engine.start()
        engine.pause()
        harness.records.refused = { it.sampleRate == 48_000 }

        val result = engine.resume()

        assertIs<RecorderError.UnsupportedFormat>(assertIs<EngineCallResult.Failure>(result).error)
    }

    @Test
    fun `a format that is offered but never comes up is an unavailable input`() = runTest {
        harness.records.broken = { true }

        val result = open(harness.engine())

        assertEquals(RecorderError.InputUnavailable(null), assertIs<EngineOpenResult.Refused>(result).error)
    }

    @Test
    fun `a broken encoding does not stop the ladder`() = runTest {
        harness.records.broken = { it.encoding == PcmEncoding.FLOAT32 }

        assertIs<EngineOpenResult.Opened>(open(harness.engine()))

        assertEquals(PcmEncoding.INT32, harness.records.built.single().spec.encoding)
    }

    @Test
    fun `an unprocessed source that never comes up falls back to the recognition source`() = runTest {
        harness.processing.source = MediaRecorder.AudioSource.UNPROCESSED
        harness.records.broken = { it.source == MediaRecorder.AudioSource.UNPROCESSED }

        assertIs<EngineOpenResult.Opened>(open(harness.engine()))

        val spec = harness.records.built.single().spec
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, spec.source)
        assertEquals(PcmEncoding.FLOAT32, spec.encoding)
    }

    @Test
    fun `the communication source opens in 16 bit first`() = runTest {
        harness.processing.source = MediaRecorder.AudioSource.VOICE_COMMUNICATION

        assertIs<EngineOpenResult.Opened>(open(harness.engine()))

        assertEquals(PcmEncoding.INT16, harness.records.built.single().spec.encoding)
    }

    private fun FakeRecord.blocks(count: Int) = repeat(count) { floatReads.add { FLOAT_FRAMES } }

    @Test
    fun `below api 29 a phone call interrupts the recording and its end is told`() = runTest {
        harness.records.sdk = 28
        val engine = harness.engine()
        open(engine)
        engine.start()
        val record = harness.records.built.single()
        record.blocks(150)
        harness.loops.run(steps = 10)
        harness.records.inCall = true
        harness.loops.run(steps = 60)
        harness.records.inCall = false
        harness.loops.run(steps = 60)
        // The interruption paused nothing, so resuming from it keeps the running record.
        assertEquals(EngineCallResult.Success, engine.resume())

        val told: List<EngineEvent> = harness.sink.events.map { it.second }
            .filter { it is EngineEvent.Interrupted || it is EngineEvent.InterruptionEnded }
        assertEquals(
            listOf(
                EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false)),
                EngineEvent.InterruptionEnded(shouldResume = true),
            ),
            told,
        )
        assertEquals(1, harness.records.built.size)
    }

    @Test
    fun `below api 29 the audio of a phone call is not delivered and is the gap after it`() = runTest {
        harness.records.sdk = 28
        val engine = harness.engine()
        open(engine)
        engine.start()
        harness.records.built.single().blocks(120)
        harness.loops.run(steps = 10)
        harness.records.inCall = true
        // The mode is looked at on reads 1, 51 and 101: the call is seen on read 51 and its end on read 101.
        harness.loops.run(steps = 60)
        assertEquals(50, harness.sink.blocks.size)
        harness.records.inCall = false
        harness.loops.run(steps = 40)

        assertEquals(60, harness.sink.blocks.size)
        val gaps: List<Long> = harness.sink.blocks.map { it.gapFrames }
        assertEquals(List(50) { 0L } + 50L * FLOAT_FRAMES + List(9) { 0L }, gaps)
    }

    @Test
    fun `the communication mode is held while a communication record is started`() = runTest {
        harness.processing.source = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val engine = harness.engine()
        open(engine)
        assertEquals(0, harness.modeHeld)

        engine.start()
        assertEquals(1, harness.modeHeld)
        engine.pause()
        assertEquals(0, harness.modeHeld)
        engine.resume()
        assertEquals(1, harness.modeHeld)
        engine.stop()
        assertEquals(0, harness.modeHeld)
        engine.close()
        assertEquals(0, harness.modeHeld)
    }

    @Test
    fun `another source never takes the communication mode`() = runTest {
        val engine = harness.engine()
        open(engine)

        engine.start()

        assertEquals(0, harness.modeHeld)
    }

    @Test
    fun `from api 29 the audio mode is not watched`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()
        harness.records.inCall = true
        harness.records.built.single().blocks(2)
        harness.loops.run(steps = 2)

        assertTrue(harness.sink.events.none { it.second is EngineEvent.Interrupted })
    }

    @Test
    fun `below api 29 a record that does not start means the microphone is busy`() = runTest {
        harness.records.sdk = 28
        harness.records.onBuild = { it.stays = true }
        val engine = harness.engine()
        open(engine)

        assertEquals(EngineCallResult.Failure(RecorderError.MicrophoneBusy(null)), engine.start())
    }

    @Test
    fun `the device list follows the platform only while someone watches it`() = runTest {
        val engine = harness.engine()
        assertNull(harness.deviceChange)
        val seen = mutableListOf<Int>()

        val watching = launch { engine.devices.collect { seen.add(it.size) } }
        runCurrent()
        harness.listed = listOf(PlatformDevice(1, 15, "mic", isSource = true, isSink = false).toPublic())
        harness.deviceChange!!.invoke()
        runCurrent()
        watching.cancelAndJoin()

        assertEquals(listOf(0, 1), seen)
        assertEquals(1, harness.devicesClosed)
        assertNull(harness.deviceChange)
        harness.listed = emptyList()
        assertEquals(0, engine.devices.value.size)
    }

    @Test
    fun `without the permission nothing is built`() = runTest {
        harness.records.permitted = false
        val engine = harness.engine()

        val result = open(engine)

        assertEquals(RecorderError.PermissionDenied, assertIs<EngineOpenResult.Refused>(result).error)
        assertEquals(PermissionState.DENIED, engine.permission())
        assertTrue(harness.log.calls.isEmpty())
    }

    @Test
    fun `the silence callback is registered before the record starts and a silenced start is reported`() = runTest {
        harness.records.onBuild = { it.silenced = true }
        val engine = harness.engine()
        open(engine)

        engine.start()

        val log = harness.log
        assertTrue(log.indexOf("record0.silenceListener(true)") < log.indexOf("record0.start"))
        assertEquals(listOf<Pair<Int, EngineEvent>>(0 to EngineEvent.Silenced(true)), harness.sink.events)
        harness.records.built.single().silence!!.invoke(false)
        assertEquals(0 to EngineEvent.Silenced(false), harness.sink.events.last())
    }

    @Test
    fun `silencing is unknown below api 29`() = runTest {
        harness.records.sdk = 28

        val report = harness.engine().support(request())

        assertEquals(Support.Unknown, report.silenceReporting)
        assertEquals(Support.Supported, report.format)
    }

    @Test
    fun `a dead read ends the loop with its code`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()
        harness.records.built.single().floatReads.add { -6 }

        harness.loops.run(steps = 3)

        assertEquals(0 to EngineEvent.Died(-6), harness.sink.events.single())
        assertEquals(0, harness.loops.running)
    }

    @Test
    fun `capture time is the time of the first frame of each block`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()
        val record = harness.records.built.single()
        record.floatReads.add { FLOAT_FRAMES }
        record.floatReads.add { FLOAT_FRAMES }
        // The platform says frame 960 was captured at 1 s: the first block starts 20 ms earlier.
        record.time = RecordTimestamp(framePosition = 960, nanoTime = 1_000_000_000)

        harness.loops.run(steps = 2)

        assertEquals(listOf(980_000_000L, 990_000_000L), harness.sink.blocks.map { it.captureTimeNanos })
    }

    /** One read of 100 frames, with the platform saying it is at [position]. */
    private fun FakeRecord.blockAt(position: Long) {
        floatReads.add { _ ->
            time = RecordTimestamp(position, nanoTime = 1_000_000_000L)
            100
        }
    }

    @Test
    fun `an overrun is reported after the audio that was still buffered`() = runTest {
        harness.records.onBuild = { it.bufferFrames = 1_000 }
        val engine = harness.engine()
        open(engine)
        engine.start()
        val record = harness.records.built.single()
        record.blockAt(100)
        // 500 frames lost: 200 read, 900 still waiting, the platform at 1 600.
        record.blockAt(1_600)
        repeat(10) { record.blockAt(1_600) }
        harness.loops.run(steps = 12)

        // 1 600 - 200 read - 1 000 buffer: the loss is at least 400, after the 900 frames buffered before it.
        val gaps: List<Long> = harness.sink.blocks.map { it.gapFrames }
        assertEquals(List(11) { 0L } + 400L, gaps)
        // The last block starts at frame 1 100 + 400, 100 frames before the platform position.
        val last = harness.sink.blocks.last()
        assertEquals(1_000_000_000L - 100 * 1_000_000_000L / 48_000, last.captureTimeNanos)
    }

    @Test
    fun `a backlog within the buffer and an unknown position report no loss`() = runTest {
        harness.records.onBuild = { it.bufferFrames = 1_000 }
        val engine = harness.engine()
        open(engine)
        engine.start()
        val record = harness.records.built.single()
        record.blockAt(100)
        record.blockAt(1_200)
        record.floatReads.add { _ ->
            record.time = null
            100
        }
        harness.loops.run(steps = 3)

        assertEquals(listOf(0L, 0L, 0L), harness.sink.blocks.map { it.gapFrames })
    }

    @Test
    fun `an overrun while a kept input is paused is not reported as loss`() = runTest {
        harness.records.onBuild = { it.bufferFrames = 1_000 }
        val engine = harness.engine()
        open(engine) { pause = PauseBehavior.KEEP_INPUT }
        engine.start()
        val record = harness.records.built.single()
        record.blockAt(100)
        harness.loops.run()
        engine.pause()
        record.blockAt(5_000)
        repeat(10) { record.blockAt(5_000) }
        harness.loops.run(steps = 11)
        engine.resume()
        record.blockAt(5_000)
        harness.loops.run()

        assertEquals(listOf(0L, 0L), harness.sink.blocks.map { it.gapFrames })
    }

    @Test
    fun `a silencing monitor that cannot be registered still records`() = runTest {
        for (refusal: Throwable in listOf(IllegalStateException("oem"), SecurityException("oem"), NoSuchMethodError())) {
            val harness = CaptureHarness()
            harness.records.onBuild = {
                it.silenceRegisterThrows = refusal
                it.silenced = true
            }
            val engine = harness.engine()
            engine.open(EngineOpenSpec(request(), generation = 1), harness.sink)

            assertEquals(EngineCallResult.Success, engine.start(), "after $refusal")
            val record = harness.records.built.single()
            record.floats(0.5f)
            harness.loops.run()
            engine.close()

            assertEquals(listOf(listOf(0.5f)), harness.sink.blocks.map { it.samples }, "after $refusal")
            assertTrue(record.released, "after $refusal")
        }
    }

    @Test
    fun `a silencing monitor that cannot be removed still gives the record and the effects back`() = runTest {
        for (refusal: Throwable in listOf(IllegalStateException("oem"), NoClassDefFoundError())) {
            val harness = CaptureHarness()
            harness.records.onBuild = { it.silenceUnregisterThrows = refusal }
            val engine = harness.engine()
            engine.open(EngineOpenSpec(request(), generation = 1), harness.sink)
            engine.start()

            engine.close()

            val record = harness.records.built.single()
            assertTrue(record.released, "after $refusal")
            assertTrue("effects(${record.sessionId}).release" in harness.log.calls, "after $refusal")
            assertTrue("route.close" in harness.log.calls, "after $refusal")
        }
    }

    @Test
    fun `the record reports the channel count it was opened with`() = runTest {
        val opened = assertIs<EngineOpenResult.Opened>(open(harness.engine()))

        assertEquals(1, opened.format.deviceChannelCount)
    }

    @Test
    fun `a start the platform refuses is a typed failure and leaves no loop`() = runTest {
        harness.records.onBuild = { it.stays = true }
        val engine = harness.engine()
        open(engine)

        val result = engine.start()

        assertEquals(EngineCallResult.Failure(RecorderError.StartRefused(StartRefusal.UNKNOWN)), result)
        assertEquals(0, harness.loops.running)
    }

    @Test
    fun `stop halts the record before joining its loop and close releases afterwards`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()

        engine.stop()
        engine.close()
        engine.close()

        val log = harness.log
        assertTrue(log.indexOf("record0.stop") < log.indexOf("join(kmptoolkit-capture-0)"))
        assertTrue(log.indexOf("join(kmptoolkit-capture-0)") < log.indexOf("record0.release"))
        assertTrue(log.indexOf("effects(100).release") < log.indexOf("record0.release"))
        assertEquals(1, log.calls.count { it == "record0.release" })
        assertEquals(1, log.calls.count { it == "route.close" })
    }

    @Test
    fun `nothing reaches the sink after stop`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()
        val record = harness.records.built.single()
        val silence = record.silence!!

        engine.stop()
        silence(true)
        record.floats(1f)
        harness.loops.run()

        assertTrue(harness.sink.blocks.isEmpty())
        assertTrue(harness.sink.events.isEmpty())
    }

    @Test
    fun `pause releasing the input rebuilds the record on resume`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()

        engine.pause()
        assertTrue(harness.records.built.single().released)
        assertEquals(EngineCallResult.Success, engine.resume())
        harness.records.built.last().floats(0.5f)
        harness.loops.run()

        assertEquals(2, harness.records.built.size)
        assertEquals(listOf(listOf(0.5f)), harness.sink.blocks.map { it.samples })
        assertEquals(0 to EngineEvent.FirstAudio, harness.sink.events.single())
    }

    @Test
    fun `a resume the platform refuses releases what it built and stays paused`() = runTest {
        val engine = harness.engine()
        open(engine)
        engine.start()
        engine.pause()
        harness.records.onBuild = { it.startFails = true }

        val result = engine.resume()

        assertIs<RecorderError.EngineFailure>(assertIs<EngineCallResult.Failure>(result).error)
        assertTrue(harness.records.built.last().released)
    }

    @Test
    fun `a kept input is read but not delivered while paused`() = runTest {
        val engine = harness.engine()
        open(engine) { pause = PauseBehavior.KEEP_INPUT }
        engine.start()
        val record = harness.records.built.single()

        engine.pause()
        record.floats(1f)
        harness.loops.run()
        assertTrue(harness.sink.blocks.isEmpty())
        engine.resume()
        record.floats(0.5f)
        harness.loops.run()

        assertEquals(listOf(listOf(0.5f)), harness.sink.blocks.map { it.samples })
        assertEquals(1, harness.records.built.size)
    }

    @Test
    fun `cancelling an open leaves nothing open`() = runTest {
        val never = CompletableDeferred<Unit>()
        harness.routing.gate = { never.await() }
        val engine = harness.engine()

        val job = launch { open(engine) }
        runCurrent()
        job.cancelAndJoin()

        assertTrue(harness.records.built.single().released)
        assertTrue("route.close" in harness.log.calls)
    }

    @Test
    fun `the record is released only after a blocked read has returned`() = runTest {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val order = mutableListOf<String>()
        val blocking = object : RecordFactory by harness.records {
            override fun create(spec: RecordSpec): RecordCreation {
                val inner = (harness.records.create(spec) as RecordCreation.Created).record
                val gated = object : AudioRecordPort by inner {
                    override fun readFloats(destination: FloatArray, length: Int): Int {
                        entered.countDown()
                        check(unblock.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "nobody stopped the record" }
                        synchronized(order) { order.add("read returned") }
                        return 0
                    }

                    override fun stop() {
                        inner.stop()
                        unblock.countDown()
                    }

                    override fun release() {
                        synchronized(order) { order.add("release") }
                        inner.release()
                    }
                }
                return RecordCreation.Created(gated)
            }
        }
        val engine = AudioRecordEngine(
            records = blocking,
            loops = ThreadReaderLoops,
            processing = harness.processing,
            routing = harness.routing,
            deviceAudio = NoDeviceAudio(),
            catalog = { emptyList() },
            observeDevices = { AutoCloseable {} },
        )
        engine.open(EngineOpenSpec(request(), generation = 1), harness.sink)
        engine.start()
        assertTrue(entered.await(GUARD_SECONDS, TimeUnit.SECONDS), "the reader never read")

        engine.close()

        assertEquals(listOf("read returned", "release"), order)
    }

    @Test
    fun `an interrupted caller still waits for the reader to end`() {
        val ended = MutableStateFlow(false)
        val seenOnReturn = MutableStateFlow<Pair<Boolean, Boolean>?>(null)
        lateinit var loop: ReaderLoop
        val caller = Thread {
            Thread.currentThread().interrupt()
            loop.join()
            seenOnReturn.value = ended.value to Thread.currentThread().isInterrupted
        }.apply { isDaemon = true }
        loop = ThreadReaderLoops.start("test-reader") {
            // Ends only once the caller waits in join, or has given up on it.
            while (caller.state != Thread.State.WAITING && caller.state != Thread.State.TERMINATED) Thread.yield()
            ended.value = true
            false
        }

        caller.start()
        caller.join(TimeUnit.SECONDS.toMillis(GUARD_SECONDS))

        assertEquals(true to true, seenOnReturn.value, "join gave up, or lost the interrupt")
    }
}
