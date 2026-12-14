package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.MemorySegment
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.concurrent.thread
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A hang bound only: a test that waits this long has failed. */
private const val HANG_SECONDS: Long = 60L

private fun <T : Any> LinkedBlockingQueue<T>.next(): T =
    checkNotNull(poll(HANG_SECONDS, TimeUnit.SECONDS)) { "nothing arrived within $HANG_SECONDS s" }

private fun device(
    handle: Int,
    id: String,
    kind: DesktopDeviceKind = DesktopDeviceKind.BUILT_IN,
    rate: Int = 48_000,
    channels: Int = 1,
) = MacDevice(handle, DesktopDevice(id, id, isInput = true, isOutput = true, kind = kind), rate, channels)

private class FakeUnit(val spec: MacUnitSpec, val io: MacIo, override val ioFrames: Int = 0) : MacUnit {
    override val sampleRate: Int = spec.sampleRate
    override val channelCount: Int = spec.channelCount
    override val echoDevice: Int = spec.echoDevice
    override var latencyFrames: Long = 7L
    val calls: LinkedBlockingQueue<String> = LinkedBlockingQueue()
    var startStatus: Int = 0
    override var serves: Boolean = true

    override fun start(): Int {
        calls.put("start")
        return startStatus
    }

    override fun stop() {
        calls.put("stop")
    }

    override fun dispose() {
        calls.put("dispose")
    }

    override fun applied(): Map<DesktopVoiceFeature, Boolean> =
        spec.voice.associateWith { true }

    /** One IO cycle of a capture. */
    fun capture(vararg samples: Float, hostTimeNanos: Long = NO_HOST_TIME) =
        io.process(MemorySegment.ofArray(samples), samples.size / channelCount, hostTimeNanos)

    /** One IO cycle of a playback; returns what would be heard. */
    fun render(frames: Int): FloatArray = FloatArray(frames * channelCount) { 9f }
        .also { io.process(MemorySegment.ofArray(it), frames, NO_HOST_TIME) }
}

/** Every second frame of 48 kHz mono is 24 kHz; it holds one output frame back, as a filter would. */
private class HalvingConverter : MacRateConverter {
    private var held: FloatArray = FloatArray(0)
    var disposed: Boolean = false
    val disposals: LinkedBlockingQueue<Thread> = LinkedBlockingQueue()
    var resets: Int = 0

    override fun convert(samples: FloatArray, frames: Int): FloatArray {
        val halved: FloatArray = held + FloatArray(frames / 2) { samples[it * 2] }
        held = halved.copyOfRange(halved.size - 1, halved.size)
        return halved.copyOf(halved.size - 1)
    }

    override fun flush(): FloatArray = held.also { held = FloatArray(0) }

    override fun reset() {
        resets++
        held = FloatArray(0)
    }

    override fun dispose() {
        disposed = true
        disposals.put(Thread.currentThread())
    }
}

private class FakeCoreAudio : CoreAudioApi {
    val converters: MutableList<HalvingConverter> = mutableListOf()
    var converterFailure: Boolean = false

    override fun createRateConverter(inputRate: Int, outputRate: Int, channelCount: Int): MacRateConverter {
        if (converterFailure) throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_FORMAT)
        return HalvingConverter().also { converters += it }
    }

    var devices: List<MacDevice> = listOf(device(1, "one"))
    var default: Int = 1
    var defaultOutput: Int? = null
    var authorization: Int = AUTHORIZATION_AUTHORIZED
    val units: MutableList<FakeUnit> = mutableListOf()
    val taps: MutableList<DesktopDeviceAudioTarget> = mutableListOf()

    override fun deviceHandles(): List<Int> = devices.map { it.handle }

    override fun describe(handle: Int): MacDevice? = devices.firstOrNull { it.handle == handle }

    override fun defaultDevice(input: Boolean): Int = if (input) default else defaultOutput ?: default

    override fun isAlive(handle: Int): Boolean = devices.any { it.handle == handle }

    var ioFrames: Int = 0

    override fun openUnit(spec: MacUnitSpec, io: MacIo): MacUnit = FakeUnit(spec, io, ioFrames).also { units += it }

    override fun openTap(target: DesktopDeviceAudioTarget, io: MacIo): MacUnit {
        taps += target
        return openUnit(MacUnitSpec(0, input = true, sampleRate = 48_000, channelCount = 2), io)
    }

    override fun microphoneAuthorization(): Int = authorization

    var missingDescriptions: Set<String> = emptySet()
    var asked: Int = 0

    override fun lacksUsageDescription(key: String): Boolean = key in missingDescriptions

    override fun requestMicrophone(done: (Boolean) -> Unit) {
        asked++
        authorization = AUTHORIZATION_DENIED
        done(false)
    }

    override fun createAacFile(path: String, sampleRate: Int, channelCount: Int, bitRate: Int?): MacAacFile =
        object : MacAacFile {
            override fun write(samples: FloatArray, offset: Int, frames: Int): Int = -50

            override fun close(): Int = 0
        }
}

private class Sink : DesktopCaptureSink {
    val blocks: LinkedBlockingQueue<Pair<List<Float>, Long?>> = LinkedBlockingQueue()
    val gaps: LinkedBlockingQueue<Long> = LinkedBlockingQueue()
    val errors: LinkedBlockingQueue<DesktopAudioException> = LinkedBlockingQueue()
    val routes: LinkedBlockingQueue<String> = LinkedBlockingQueue()

    /** Runs on the stream thread, inside the delivery of a block. */
    var onBlock: () -> Unit = {}

    override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
        onBlock()
        gaps.put(platformGapFrames)
        blocks.put(buffer.copyOf(frames) .toList() to captureTimeNanos)
    }

    override fun onError(error: DesktopAudioException) = errors.put(error)

    override fun onRouteChanged(device: DesktopDevice) = routes.put(device.id)
}

@OptIn(ExperimentalCoroutinesApi::class)
class MacAudioHostTest {

    private val api = FakeCoreAudio()
    private val sink = Sink()

    private fun TestScope.host(osVersion: String = "15.0") = MacAudioHost(api, backgroundScope, osVersion)

    private fun request(rate: Int = 16_000, voice: Set<DesktopVoiceFeature> = emptySet(), id: String? = null) =
        DesktopStreamRequest(
            DesktopStreamFormat(rate, 1, DesktopSampleFormat.FLOAT32), id, framesPerBuffer = 4, voice = voice,
        )

    private fun TestScope.tick() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    @Test
    fun captureAtTheDeviceRateDeliversBlocksWithTheirTime() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        val unit: FakeUnit = api.units.single()
        assertEquals(48_000, stream.format.sampleRate)
        stream.start()

        unit.capture(0.5f, -0.5f, hostTimeNanos = 1_000_000_000L)
        unit.capture(0.25f, -0.25f)

        val (samples: List<Float>, time: Long?) = sink.blocks.next()
        assertEquals(listOf(0.5f, -0.5f, 0.25f, -0.25f), samples)
        assertEquals(1_000_000_000L, time)
        stream.close()
        assertEquals(listOf("start", "stop", "dispose"), unit.calls.toList())
    }

    @Test
    fun anotherRateIsConvertedByTheSystemAndTimedByWhatTheConverterHolds() = runTest {
        val stream = host().openCapture(request(rate = 24_000), sink)
        val unit: FakeUnit = api.units.single()
        assertEquals(24_000, stream.format.sampleRate)
        assertEquals(48_000, stream.deviceSampleRate)
        assertEquals(48_000, unit.spec.sampleRate)
        stream.start()

        unit.capture(0.1f, 0.2f, 0.3f, 0.4f, hostTimeNanos = 1_000_000_000L)
        val (first: List<Float>, firstTime: Long?) = sink.blocks.next()
        unit.capture(0.5f, 0.6f, 0.7f, 0.8f)
        val (second: List<Float>, secondTime: Long?) = sink.blocks.next()

        assertEquals(listOf(0.1f), first)
        assertEquals(1_000_000_000L, firstTime)
        // The held frame comes out first: its time is that of the input frame it was made of.
        assertEquals(listOf(0.3f, 0.5f), second)
        assertEquals(1_000_000_000L + 1_000_000_000L / 24_000, secondTime)

        stream.stop()
        // What the converter still held is delivered before stop returns.
        assertEquals(listOf(0.7f), sink.blocks.next().first)
        assertEquals(1, api.converters.single().resets)
        stream.start()
        stream.close()
        assertTrue(api.converters.single().disposed)
    }

    @Test
    fun aConversionTheSystemCannotMakeIsAnUnsupportedFormat() = runTest {
        api.converterFailure = true

        val error = assertFailsWith<DesktopAudioException> { host().openCapture(request(rate = 16_000), sink) }

        assertEquals(DesktopAudioError.UNSUPPORTED_FORMAT, error.error)
        assertEquals(listOf("dispose"), api.units.single().calls.toList())
    }

    @Test
    fun voiceProcessingTakesTheAskedRateAndReadsBack() = runTest {
        val voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)
        val stream = host().openCapture(request(voice = voice), sink)

        assertEquals(16_000, stream.format.sampleRate)
        assertEquals(mapOf(DesktopVoiceFeature.ECHO_CANCELLATION to true), stream.applied.value)
        stream.close()
    }

    @Test
    fun theVoiceUnitTakesTheInputOnElementOneAndThePlayingOutputOnElementZero() = runTest {
        api.devices = listOf(device(1, "one"), device(2, "two"))
        api.defaultOutput = 2

        val voiced = host().openCapture(request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), sink)
        val plain = host().openCapture(request(rate = 48_000), sink)

        assertEquals(listOf(1 to 1, 0 to 2), currentDevices(api.units[0].spec))
        assertEquals(listOf(0 to 1), currentDevices(api.units[1].spec))
        voiced.close()
        plain.close()
    }

    @Test
    fun echoCancellationAndNoiseSuppressionAreOfferedOnlyTogether() = runTest {
        val host = host()
        val noise = DesktopVoiceFeature.NOISE_SUPPRESSION
        val echo = DesktopVoiceFeature.ECHO_CANCELLATION
        val gain = DesktopVoiceFeature.GAIN_CONTROL
        fun offers(vararg features: DesktopVoiceFeature) = host.offersVoiceCombination(null, features.toSet())

        assertTrue(offers() && offers(noise, echo) && offers(noise, echo, gain))
        assertTrue(!offers(noise) && !offers(echo, gain) && !offers(gain))
    }

    @Test
    fun latencyIsCountedAtTheRateOfTheStream() {
        assertEquals(200L, atRate(600L, rate = 16_000, deviceRate = 48_000))
        assertEquals(600L, atRate(600L, rate = 16_000, deviceRate = 0))
    }

    @Test
    fun aRefusedStartCarriesTheSystemCode() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        api.units.single().startStatus = -66

        val error = assertFailsWith<DesktopAudioException> { stream.start() }

        assertEquals(-66L, error.platformCode)
        stream.close()
    }

    @Test
    fun anUnknownDeviceIsNotOpened() = runTest {
        val error = assertFailsWith<DesktopAudioException> { host().openCapture(request(id = "gone"), sink) }

        assertEquals(DesktopAudioError.DEVICE_NOT_FOUND, error.error)
        assertTrue(api.units.isEmpty())
    }

    @Test
    fun anIoProcedureThatIsNotCalledForFourSecondsIsALostDevice() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        val unit: FakeUnit = api.units.single()

        repeat(3) { tick() }
        unit.capture(0f)
        repeat(4) { tick() }
        assertTrue("stop" !in unit.calls)
        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun aDefaultStreamMovesWithTheDefaultDevice() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.devices = listOf(device(1, "one"), device(2, "two"))
        api.default = 2

        tick()

        assertEquals("two", sink.routes.next())
        assertEquals(listOf("start", "stop", "dispose"), api.units[0].calls.toList())
        assertEquals(listOf("start"), api.units[1].calls.toList())
        assertEquals(2, api.units[1].spec.device)
        stream.close()
    }

    @Test
    fun aDeviceThatBecomesAnotherKindReportsARouteChangeWithoutReopening() = runTest {
        api.devices = listOf(device(1, "one", DesktopDeviceKind.WIRED))
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        tick()
        api.devices = listOf(device(1, "one", DesktopDeviceKind.BUILT_IN))

        tick()

        assertEquals("one", sink.routes.next())
        assertEquals(1, api.units.size)
        tick()
        stream.close()
        assertTrue(sink.routes.isEmpty())
    }

    @Test
    fun aNewDefaultOfAnotherRateKeepsTheStreamAtTheAskedRate() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.units[0].capture(0.1f, 0.2f, 0.3f, 0.4f, hostTimeNanos = 1_000_000_000L)
        assertEquals(listOf(0.1f, 0.2f, 0.3f, 0.4f) to 1_000_000_000L, sink.blocks.next())
        api.devices = listOf(device(1, "one"), device(2, "two", rate = 96_000))
        api.default = 2

        tick()
        api.units[1].capture(0.5f, 0.6f, 0.7f, 0.8f, 0.5f, 0.6f, 0.7f, 0.8f, hostTimeNanos = 2_000_000_000L)

        assertEquals("two", sink.routes.next())
        assertEquals(96_000, api.units[1].spec.sampleRate)
        assertEquals(48_000, stream.format.sampleRate)
        assertEquals(96_000, stream.deviceSampleRate)
        // Two blocks of four, halved by the converter, which holds the last frame back.
        assertEquals(listOf(0.5f) to 2_000_000_000L, sink.blocks.next())
        assertEquals(listOf(0.7f, 0.5f), sink.blocks.next().first)
        assertTrue(sink.errors.isEmpty())
        stream.close()
        assertTrue(api.converters.single().disposed)
    }

    @Test
    fun aMonoRequestTakesEveryChannelOfTheDeviceUpToEight() = runTest {
        api.devices = listOf(device(1, "one", channels = 2), device(2, "two", channels = 18))

        val two = host().openCapture(request(rate = 48_000), sink)
        val many = host().openCapture(request(rate = 48_000, id = "two"), sink)

        assertEquals(2, two.format.channelCount)
        assertEquals(2, api.units[0].spec.channelCount)
        assertEquals(2, two.deviceChannelCount)
        assertEquals(8, many.format.channelCount)
        assertEquals(18, many.deviceChannelCount)
        two.close()
        many.close()
    }

    @Test
    fun aNewDefaultWithOtherChannelsIsRemixedToThoseOfTheStream() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.devices = listOf(device(1, "one"), device(2, "two", channels = 2))
        api.default = 2

        tick()
        api.units[1].capture(0.2f, 0.4f, 0.6f, 0.8f, 0.2f, 0.4f, 0.6f, 0.8f)

        assertEquals(1, stream.format.channelCount)
        assertEquals(2, stream.deviceChannelCount)
        val heard: List<Float> = sink.blocks.next().first
        listOf(0.3f, 0.7f, 0.3f, 0.7f).forEachIndexed { index, expected -> assertEquals(expected, heard[index], 1e-6f) }
        stream.close()
    }

    @Test
    fun ourPrivateAggregatesAreNotOffered() = runTest {
        api.devices = listOf(device(1, "one"), MacDevice(9, DesktopDevice("tap", "tap", true, false), 48_000, 2, true))
        val host = host()

        assertEquals(listOf("one"), host.devices.value.map { it.id })
        val error = assertFailsWith<DesktopAudioException> { host.openCapture(request(id = "tap"), sink) }
        assertEquals(DesktopAudioError.DEVICE_NOT_FOUND, error.error)
    }

    @Test
    fun aNamedDeviceThatComesBackUnderAnotherHandleIsOpenedAgain() = runTest {
        val stream = host().openCapture(request(rate = 48_000, id = "one"), sink)
        stream.start()
        runCurrent()
        api.devices = listOf(device(7, "one"), device(2, "two"))
        api.default = 2

        tick()

        assertEquals(listOf("start", "stop", "dispose"), api.units[0].calls.toList())
        assertEquals(7, api.units[1].spec.device)
        assertTrue(sink.errors.isEmpty())
        stream.close()
    }

    @Test
    fun aNamedDeviceThatIsGoneIsLost() = runTest {
        api.devices = listOf(device(1, "one"), device(2, "two"))
        val stream = host().openCapture(request(rate = 48_000, id = "two"), sink)
        stream.start()
        runCurrent()
        api.devices = listOf(device(1, "one"))

        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun theExtraChannelsOfANewDeviceAreAveragedIntoThoseOfTheStream() = runTest {
        api.devices = listOf(device(1, "one", channels = 2))
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.devices = listOf(device(1, "one", channels = 2), device(2, "two", channels = 4))
        api.default = 2

        tick()
        api.units[1].capture(*FloatArray(16) { listOf(0.2f, 0.4f, 0.6f, 0.8f)[it % 4] })

        assertEquals(2, stream.format.channelCount)
        // Channels 1 and 3 in the first, 2 and 4 in the second.
        val heard: List<Float> = sink.blocks.next().first
        assertEquals(0.4f, heard[0], 1e-6f)
        assertEquals(0.6f, heard[1], 1e-6f)
        stream.close()
    }

    @Test
    fun aRateChangeOfTheSameDeviceReopensIt() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.devices = listOf(device(1, "one", rate = 96_000))

        tick()

        assertEquals(listOf("start", "stop", "dispose"), api.units[0].calls.toList())
        assertEquals(96_000, api.units[1].spec.sampleRate)
        assertEquals(96_000, stream.deviceSampleRate)
        stream.close()
    }

    @Test
    fun whatWasCapturedBeforeAChangeIsDeliveredBeforeTheNewSound() = runTest {
        val gate = Semaphore(0)
        val entered = Semaphore(0)
        val heard: LinkedBlockingQueue<Pair<List<Float>, Long?>> = LinkedBlockingQueue()
        val holding = object : DesktopCaptureSink {
            private var first = true

            override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                if (first) {
                    first = false
                    entered.release()
                    check(gate.tryAcquire(HANG_SECONDS, TimeUnit.SECONDS))
                }
                heard.put(buffer.copyOf(frames).toList() to captureTimeNanos)
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host().openCapture(request(rate = 48_000), holding)
        stream.start()
        runCurrent()
        api.units[0].capture(1f, 1f, 1f, 1f, hostTimeNanos = 1_000_000_000L)
        assertTrue(entered.tryAcquire(HANG_SECONDS, TimeUnit.SECONDS))
        // Two frames of the old device that the thread has not read when the new one takes over.
        api.units[0].capture(2f, 2f)
        api.devices = listOf(device(1, "one"), device(2, "two", rate = 96_000))
        api.default = 2
        tick()
        api.units[1].capture(3f, 3f, 3f, 3f, 3f, 3f, 3f, 3f, hostTimeNanos = 2_000_000_000L)
        gate.release()

        assertEquals(listOf(1f, 1f, 1f, 1f) to 1_000_000_000L, heard.next())
        assertEquals(listOf(2f, 2f) to 1_000_000_000L + 4L * 1_000_000_000L / 48_000, heard.next())
        assertEquals(listOf(3f) to 2_000_000_000L, heard.next())
        assertEquals(listOf(3f, 3f), heard.next().first)
        stream.close()
    }

    @Test
    fun aRateTheSystemCannotConvertFromLosesTheCapture() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.converterFailure = true
        api.devices = listOf(device(1, "one"), device(2, "two", rate = 44_100))
        api.default = 2

        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        assertEquals(listOf("dispose"), api.units[1].calls.toList())
        stream.close()
    }

    @Test
    fun cyclesTheUnitRefusesAreAGapAndAreNoProgress() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        val unit: FakeUnit = api.units.single()
        stream.start()
        runCurrent()

        unit.capture(0f, 0f, 0f, 0f)
        unit.io.refused(4800)
        unit.capture(0f, 0f, 0f, 0f)
        assertEquals(listOf(0L, 4800L), List(2) { sink.gaps.next() })
        tick()
        repeat(4) {
            unit.io.refused(4)
            tick()
        }

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun playbackTakesBlocksAheadAndCountsWhatTheDeviceTook() = runTest {
        var next = 0f
        val asked: LinkedBlockingQueue<Unit> = LinkedBlockingQueue()
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int {
                next += 1f
                buffer.fill(next)
                asked.put(Unit)
                return frames
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host().openRender(request(), source)
        val unit: FakeUnit = api.units.single()
        assertEquals(16_000, stream.format.sampleRate)
        assertEquals(7L, stream.latencyFrames)
        stream.start()
        repeat(3) { asked.next() }

        assertContentEquals(floatArrayOf(1f, 1f, 1f, 1f, 2f, 2f), unit.render(6))
        // Two more blocks fill the ring again; the second is asked for after the cycle was seen and published.
        repeat(2) { asked.next() }
        stream.stop()
        assertEquals(6L, stream.playedFrames.value)

        stream.flush()
        assertEquals(20L, stream.playedFrames.value)
        assertContentEquals(floatArrayOf(0f, 0f), unit.render(2))
        stream.close()
    }

    /** A playback that gives 1s, then 2s, and so on; [asked] counts the blocks it was asked for. */
    private class Counting : DesktopRenderSource {
        val asked = Semaphore(0)
        private var next = 0f

        override fun read(buffer: FloatArray, frames: Int): Int {
            next += 1f
            buffer.fill(next)
            asked.release()
            return frames
        }

        override fun onError(error: DesktopAudioException) = Unit

        /** When it returns, the first block is queued. */
        fun queued() = assertTrue(asked.tryAcquire(2, HANG_SECONDS, TimeUnit.SECONDS))
    }

    /** One cycle of the voice unit's output, what its echo canceller hears. */
    private fun FakeUnit.played(frames: Int): FloatArray = FloatArray(frames) { 9f }
        .also { spec.echo!!.io.process(MemorySegment.ofArray(it), frames, NO_HOST_TIME) }

    private val voiceRequest get() = request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION))

    @Test
    fun aVoicePlaybackIsPlayedByTheVoiceUnitWhileTheCaptureRuns() = runTest {
        val host = host()
        val source = Counting()
        val render = host.openRender(voiceRequest, source)
        val capture = host.openCapture(voiceRequest, sink)
        val own: FakeUnit = api.units[0]
        val voice: FakeUnit = api.units[1]
        render.start()
        source.queued()
        assertContentEquals(floatArrayOf(0f, 0f), voice.played(2))

        capture.start()

        assertEquals(listOf("start", "stop", "dispose"), own.calls.toList())
        assertEquals(2, api.units.size)
        assertContentEquals(floatArrayOf(1f, 1f, 1f, 1f), voice.played(4))

        capture.close()

        assertEquals(3, api.units.size)
        assertEquals(listOf("start"), api.units[2].calls.toList())
        assertContentEquals(floatArrayOf(0f, 0f), voice.played(2))
        render.close()
    }

    @Test
    fun aPlaybackOfAnotherFormatReopensTheVoiceUnitForIt() = runTest {
        val host = host()
        val capture = host.openCapture(voiceRequest, sink)
        capture.start()
        val source = Counting()

        val render = host.openRender(request(rate = 24_000, voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), source)
        render.start()
        source.queued()

        val first: FakeUnit = api.units[0]
        assertEquals(listOf("start", "stop", "dispose"), first.calls.toList())
        val voice: FakeUnit = api.units.last()
        assertEquals(24_000, voice.spec.echo!!.sampleRate)
        assertEquals(16_000, voice.spec.sampleRate)
        assertEquals(listOf("start"), voice.calls.toList())
        assertContentEquals(floatArrayOf(1f, 1f, 1f, 1f), voice.played(4))
        render.close()
        capture.close()
    }

    @Test
    fun theVoiceUnitIsReopenedWhenTheDefaultOutputMoves() = runTest {
        api.devices = listOf(device(1, "one"), device(2, "two"))
        val capture = host().openCapture(voiceRequest, sink)
        capture.start()
        runCurrent()
        api.defaultOutput = 2

        tick()

        assertEquals(listOf("start", "stop", "dispose"), api.units[0].calls.toList())
        assertEquals(2, api.units[1].spec.echoDevice)
        capture.close()
    }

    @Test
    fun framesLostInAnOverflowAreToldWithTheSoundThatFollowsThem() = runTest {
        // The ring holds half a second of eight channels, 192000 samples at 48 kHz; blocks are 4.
        val gate = Semaphore(0)
        val entered = Semaphore(0)
        val heard: LinkedBlockingQueue<Pair<Long, Long?>> = LinkedBlockingQueue()
        val holding = object : DesktopCaptureSink {
            private var first = true

            override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                if (first) {
                    first = false
                    entered.release()
                    check(gate.tryAcquire(HANG_SECONDS, TimeUnit.SECONDS))
                }
                heard.put(platformGapFrames to captureTimeNanos)
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host().openCapture(request(rate = 48_000), holding)
        val unit: FakeUnit = api.units.single()
        stream.start()
        unit.capture(0f, 0f, 0f, 0f)
        assertTrue(entered.tryAcquire(HANG_SECONDS, TimeUnit.SECONDS))

        unit.capture(*FloatArray(192_000))
        unit.capture(0f, 0f, 0f, 0f)
        gate.release()
        repeat(48_001) { assertEquals(0L, heard.next().first) }
        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = 7_000_000_000L)

        assertEquals(4L to 7_000_000_000L, heard.next())
        stream.close()
    }

    @Test
    fun aHoleInTheHostTimeIsToldAsLostFrames() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        val unit: FakeUnit = api.units.single()
        stream.start()
        // Four frames at 48 kHz.
        val cycle = 83_333L
        val first = 1_000_000_000L
        // Late by less than one cycle: jitter.
        val second = first + cycle + cycle / 2

        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = first)
        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = second)
        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = second + cycle + 100_000_000L)

        assertEquals(listOf(0L, 0L, 4800L), List(3) { sink.gaps.next() })
        stream.close()
    }

    @Test
    fun cyclesTheUnitCouldNotHandOverAreNotCountedASecondTime() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        val unit: FakeUnit = api.units.single()
        stream.start()

        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = 1_000_000_000L)
        unit.io.lost(4800)
        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = 1_100_083_333L)

        assertEquals(listOf(0L, 4800L), List(2) { sink.gaps.next() })
        stream.close()
    }

    @Test
    fun whatAReopenedVoiceUnitMissedIsToldAsLostFrames() = runTest {
        api.devices = listOf(device(1, "one"), device(2, "two"))
        val stream = host().openCapture(voiceRequest, sink)
        stream.start()
        runCurrent()
        // Four frames at 16 kHz take 250 us.
        api.units[0].capture(0f, 0f, 0f, 0f, hostTimeNanos = 1_000_000_000L)
        assertEquals(0L, sink.gaps.next())
        api.defaultOutput = 2

        tick()
        api.units[1].capture(0f, 0f, 0f, 0f, hostTimeNanos = 1_050_250_000L)

        assertEquals(800L, sink.gaps.next())
        stream.close()
    }

    @Test
    fun whatPassedWhileStoppedIsNotLost() = runTest {
        val stream = host().openCapture(request(rate = 48_000), sink)
        val unit: FakeUnit = api.units.single()
        stream.start()
        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = 1_000_000_000L)
        assertEquals(0L, sink.gaps.next())
        stream.stop()
        stream.start()

        unit.capture(0f, 0f, 0f, 0f, hostTimeNanos = 9_000_000_000L)

        assertEquals(0L, sink.gaps.next())
        stream.close()
    }

    @Test
    fun playbackKeepsTwoDeviceCyclesAheadOfASmallBlock() = runTest {
        api.ioFrames = 512
        val asked = Semaphore(0)
        val source = object : DesktopRenderSource {
            override fun read(buffer: FloatArray, frames: Int): Int {
                buffer.fill(1f)
                asked.release()
                return frames
            }

            override fun onError(error: DesktopAudioException) = Unit
        }
        val stream = host().openRender(request(), source)
        stream.start()
        assertTrue(asked.tryAcquire(256, HANG_SECONDS, TimeUnit.SECONDS))
        stream.stop()

        assertContentEquals(FloatArray(512) { 1f }, api.units.single().render(512))
        stream.close()
    }

    @Test
    fun permissionDeviceAudioAndKindsAreWhatTheSystemSays() = runTest {
        api.authorization = AUTHORIZATION_NOT_DETERMINED
        val host = host()
        assertEquals(DesktopPermission.NOT_DETERMINED, host.permission())
        assertEquals(DesktopPermission.DENIED, host.requestPermission())
        assertEquals(
            DesktopDeviceAudioSupport.Status.UNKNOWN,
            host.deviceAudioSupport(DesktopDeviceAudioTarget.WholeSystem).status,
        )
        assertEquals("14.2", host("14.1.2").deviceAudioSupport(DesktopDeviceAudioTarget.OwnProcess).minimumOsVersion)
        assertNull(host("14.2").deviceAudioSupport(DesktopDeviceAudioTarget.OwnProcess).minimumOsVersion)
        assertEquals(DesktopDeviceKind.BUILT_IN, deviceKind(fourCc("bltn"), 0))
        assertEquals(DesktopDeviceKind.WIRED, deviceKind(fourCc("bltn"), fourCc("emic")))
        assertEquals(DesktopDeviceKind.BLUETOOTH, deviceKind(fourCc("blue"), 0))
        assertEquals(DesktopDeviceKind.VIRTUAL, deviceKind(fourCc("grup"), 0))
        assertEquals(listOf("one"), host.devices.value.map { it.id })
    }

    @Test
    fun aPackagedApplicationWithoutTheUsageDescriptionNeverAsks() = runTest {
        api.authorization = AUTHORIZATION_NOT_DETERMINED
        api.missingDescriptions = setOf("NSMicrophoneUsageDescription")
        val host = host()

        assertEquals(DesktopPermission.DENIED, host.permission())
        assertEquals(DesktopPermission.DENIED, host.requestPermission())
        val error = assertFailsWith<DesktopAudioException> { host.openCapture(request(), sink) }

        assertEquals(DesktopAudioError.PERMISSION_DENIED, error.error)
        assertEquals(0, api.asked)
        assertTrue(api.units.isEmpty())
    }

    @Test
    fun aPackagedApplicationWithoutTheAudioCaptureDescriptionStartsNoTap() = runTest {
        api.missingDescriptions = setOf("NSAudioCaptureUsageDescription")

        val error = assertFailsWith<DesktopAudioException> {
            host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(), sink)
        }

        assertEquals(DesktopAudioError.PERMISSION_DENIED, error.error)
        assertTrue(api.taps.isEmpty())
    }

    @Test
    fun aHostTimeOfAnotherClockIsNotTold() {
        val now = 100_000_000_000L
        assertEquals(now - 1_000_000_000L, trustedHostTime(now - 1_000_000_000L, now))
        assertEquals(now + 1_000_000L, trustedHostTime(now + 1_000_000L, now))
        assertEquals(NO_HOST_TIME, trustedHostTime(now * 41, now))
        assertEquals(NO_HOST_TIME, trustedHostTime(now / 41, now))
    }

    @Test
    fun onlyAnApplicationBundleWithoutTheKeyLacksIt() {
        assertTrue(isApplicationWithout("/Applications/Notes.app/", described = false))
        assertTrue(!isApplicationWithout("/Applications/Notes.app", described = true))
        assertTrue(!isApplicationWithout("/usr/lib/jvm/jdk-25/bin", described = false))
    }

    @Test
    fun aProcessWithItsChildrenCannotBeTapped() = runTest {
        val withChildren = DesktopDeviceAudioTarget.OtherProcess(42L)

        val answer = host().deviceAudioSupport(withChildren)
        val alone = host().deviceAudioSupport(DesktopDeviceAudioTarget.OtherProcess(42L, includeChildren = false))

        assertEquals(DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT, answer.status)
        assertEquals(DesktopDeviceAudioSupport.Status.UNKNOWN, alone.status)
    }

    @Test
    fun deviceAudioIsATapAtItsOwnFormat() = runTest {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(rate = 48_000), sink)

        assertEquals(listOf<DesktopDeviceAudioTarget>(DesktopDeviceAudioTarget.WholeSystem), api.taps)
        assertEquals(DesktopStreamFormat(48_000, 2, DesktopSampleFormat.FLOAT32), stream.format)
        stream.close()
    }

    @Test
    fun aTapWhoseProcedureStopsBeingCalledIsALostDeviceAndSilenceIsNot() = runTest {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(rate = 48_000), sink)
        val unit: FakeUnit = api.units.single()
        stream.start()
        runCurrent()

        repeat(10) {
            unit.capture(0f, 0f)
            tick()
        }
        assertTrue("stop" !in unit.calls)
        repeat(4) { tick() }

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun aTapFollowsTheDefaultOutputWithoutReportingAnInputChange() = runTest {
        api.devices = listOf(device(1, "one"), device(2, "two"))
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.defaultOutput = 2

        tick()

        assertEquals(2, api.taps.size)
        assertEquals(listOf("start", "stop", "dispose"), api.units[0].calls.toList())
        assertEquals(listOf("start"), api.units[1].calls.toList())
        assertTrue(sink.routes.isEmpty())
        stream.close()
    }

    @Test
    fun aCaptureClosedFromItsOwnCallbackKeepsItsConverterUntilTheThreadLeaves() = runTest {
        val stream = host().openCapture(request(rate = 24_000), sink)
        val unit: FakeUnit = api.units.single()
        val converter: HalvingConverter = api.converters.single()
        val disposedInside = LinkedBlockingQueue<Boolean>()
        val streamThread = LinkedBlockingQueue<Thread>()
        sink.onBlock = {
            stream.close()
            streamThread.put(Thread.currentThread())
            disposedInside.put(converter.disposed)
        }
        stream.start()

        unit.capture(0.1f, 0.2f, 0.3f, 0.4f)

        assertEquals(false, disposedInside.next())
        assertEquals(streamThread.next(), converter.disposals.next())
        stream.close()
        assertNull(converter.disposals.peek())
    }

    @Test
    fun aTapThatNoLongerServesIsOpenedAgain() = runTest {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        api.units[0].serves = false

        tick()

        assertEquals(listOf("start", "stop", "dispose"), api.units[0].calls.toList())
        assertEquals(listOf("start"), api.units[1].calls.toList())
        stream.close()
    }

    @Test
    fun anAacFailureCarriesTheSystemCodeAndAFinishedFileTakesNothing() = runTest {
        val writer = host().createAacWriter("unused", 48_000, 1)

        assertEquals(-50L, assertFailsWith<DesktopAudioException> { writer.write(FloatArray(4), 0, 4) }.platformCode)
        writer.finish()
        writer.finish()
        assertFailsWith<DesktopAudioException> { writer.write(FloatArray(4), 0, 4) }
    }

    @Test
    fun disconnectingTheEchoSlotParksUntilTheCycleInsideHasLeft() {
        val parked = Semaphore(0)
        val slot = EchoSlot(parking = { parked.release() })
        val entered = Semaphore(0)
        val leave = Semaphore(0)
        val inside = MacIo { _, _, _ ->
            entered.release()
            leave.acquireUninterruptibly()
        }
        slot.connect(inside)
        val cycle = thread { slot.process(MemorySegment.ofArray(FloatArray(1)), 1, NO_HOST_TIME) }
        assertTrue(entered.tryAcquire(HANG_SECONDS, TimeUnit.SECONDS))
        val disconnecting = thread { slot.disconnect(inside) }

        assertTrue(parked.tryAcquire(HANG_SECONDS, TimeUnit.SECONDS), "disconnect never parked")
        // The cycle is still inside, so the caller cannot have returned.
        assertTrue(disconnecting.isAlive)
        leave.release()

        disconnecting.join(TimeUnit.SECONDS.toMillis(HANG_SECONDS))
        cycle.join(TimeUnit.SECONDS.toMillis(HANG_SECONDS))
        assertTrue(!disconnecting.isAlive && !cycle.isAlive)
    }
}
