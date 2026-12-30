package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private const val OWN_PID: Long = 4_242L

@OptIn(ExperimentalCoroutinesApi::class)
class WinAudioHostTest {

    private val api = FakeWasapi()
    private val sink = RecordingSink()

    private fun TestScope.host() = WinAudioHost(api, backgroundScope, OWN_PID)

    private fun request(
        rate: Int = 16_000,
        channels: Int = 1,
        voice: Set<DesktopVoiceFeature> = emptySet(),
        id: String? = null,
    ) = DesktopStreamRequest(
        DesktopStreamFormat(rate, channels, DesktopSampleFormat.FLOAT32), id, framesPerBuffer = 4, voice = voice,
    )

    private fun TestScope.tick() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    private fun TestScope.started(): Pair<DesktopCaptureStream, FakeCapture> {
        val stream = host().openCapture(request(rate = 48_000), sink)
        stream.start()
        runCurrent()
        return stream to api.captures.next()
    }

    @Test
    fun captureRunsAtTheRequestedRateAndCutsPacketsIntoBlocksWithTheirTimes() = runTest {
        val (stream, client) = started()
        assertEquals(DesktopStreamFormat(48_000, 1, DesktopSampleFormat.FLOAT32), stream.format)

        client.emit(1f, 2f, 3f, timeNanos = 1_000_000L)
        client.emit(4f, 5f, 6f, 7f, 8f, timeNanos = 1_062_500L)

        val first: Block = sink.blocks.next()
        assertEquals(listOf(1f, 2f, 3f, 4f), first.samples)
        assertEquals(1_000_000L, first.timeNanos)
        val second: Block = sink.blocks.next()
        assertEquals(listOf(5f, 6f, 7f, 8f), second.samples)
        // One frame of the second packet belongs to the first block: 20 833 ns at 48 kHz.
        assertEquals(1_062_500L + 20_833L, second.timeNanos)
        stream.close()
    }

    @Test
    fun theSystemConvertsFromTheHardwareRateAlreadyOnTheFirstOpen() = runTest {
        val stream = host().openCapture(request(), sink)

        assertEquals(16_000, stream.format.sampleRate)
        assertEquals(16_000, api.captures.next().sampleRate)
        assertEquals(48_000, stream.deviceSampleRate)
        stream.close()
    }

    @Test
    fun aDiscontinuityCountsTheFramesTheDevicePositionSkipped() = runTest {
        val (stream, client) = started()

        // The first packet carries the flag as well, with nothing before it.
        client.emit(0f, 0f, 0f, 0f, position = 100L, discontinuity = true)
        client.emit(0f, 0f, 0f, 0f, position = 110L, discontinuity = true)

        assertEquals(0L, sink.blocks.next().gapFrames)
        assertEquals(6L, sink.blocks.next().gapFrames)
        stream.close()
    }

    @Test
    fun aDefaultStreamMovesWithTheDefaultDevice() = runTest {
        val (stream, old) = started()
        api.plug(anEndpoint("usb", input = true))
        api.defaultInput.value = "usb"

        tick()

        assertEquals("usb", sink.routes.next())
        val fresh: FakeCapture = api.captures.next()
        assertEquals("usb", fresh.source)
        assertEquals(listOf("reset", "start", "stop", "dispose"), old.calls.toList())
        assertEquals(listOf("start"), fresh.calls.toList())
        stream.close()
    }

    @Test
    fun aNewDefaultOfAnotherRateKeepsTheStreamsFormatAndReportsTheRouteChange() = runTest {
        val stream = host().openCapture(request(channels = 2), sink)
        stream.start()
        runCurrent()
        api.captures.next()
        api.plug(anEndpoint("headset", input = true, rate = 16_000, channels = 1))
        api.defaultInput.value = "headset"

        tick()

        assertEquals("headset", sink.routes.next())
        val fresh: FakeCapture = api.captures.next()
        assertEquals(16_000, fresh.sampleRate)
        assertEquals(2, fresh.channelCount)
        assertEquals(DesktopStreamFormat(16_000, 2, DesktopSampleFormat.FLOAT32), stream.format)
        assertNull(sink.errors.peek())
        stream.close()
    }

    @Test
    fun aSystemCaptureKeepsItsFormatOnAnOutputOfAnotherRate() = runTest {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(channels = 2), sink)
        stream.start()
        runCurrent()
        api.captures.next()
        api.plug(anEndpoint("headset", input = false, rate = 44_100, channels = 1))
        api.defaultOutput.value = "headset"

        tick()

        assertEquals("headset", sink.routes.next())
        val fresh: FakeCapture = api.captures.next()
        assertEquals("headset loopback", fresh.source)
        assertEquals(16_000, fresh.sampleRate)
        assertEquals(2, fresh.channelCount)
        assertNull(sink.errors.peek())
        stream.close()
    }

    @Test
    fun aNewDefaultThatCannotBeOpenedLosesTheCapture() = runTest {
        val (stream, _) = started()
        api.plug(anEndpoint("usb", input = true))
        api.captureRefused.value = true
        api.defaultInput.value = "usb"

        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun whileTheDefaultStaysNoEndpointIsOpenedToBeDescribed() = runTest {
        val (stream, _) = started()
        val before: Int = api.described.value

        repeat(3) { tick() }

        assertEquals(before, api.described.value)
        stream.close()
    }

    @Test
    fun aSystemThatCannotBeAskedForTheDefaultLosesTheStream() = runTest {
        val (stream, _) = started()

        api.broken.value = true
        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun theCancellersPlaybackAndTheCancellerMoveWithTheDefaultOutput() = runTest {
        val stream = host().openCapture(request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), sink)
        stream.start()
        val client: FakeCapture = api.captures.next()
        val first: FakeRender = api.renders.next()
        assertEquals(listOf("reset", "start"), List(2) { client.calls.next() })
        api.plug(anEndpoint("headphones", input = false))
        api.defaultOutput.value = "headphones"

        tick()

        assertEquals(listOf("stop", "start"), List(2) { client.calls.next() })
        val second: FakeRender = api.renders.next()
        assertEquals("headphones", second.source)
        assertEquals(listOf("start", "dispose"), first.calls.toList())
        assertEquals(listOf("start"), second.calls.toList())
        // Each start names the output the silence plays on.
        assertEquals(listOf("speakers", "headphones"), client.references.toList())
        stream.close()
    }

    @Test
    fun aPlaybackThatCouldNotBeOpenedForTheCancellerIsTriedAgain() = runTest {
        api.renderRefused.value = true
        val stream = host().openCapture(request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), sink)
        stream.start()
        runCurrent()
        val client: FakeCapture = api.captures.next()
        assertNull(api.renders.peek())
        api.renderRefused.value = false

        tick()

        val keeper: FakeRender = api.renders.next()
        assertEquals("speakers", keeper.source)
        assertEquals("start", keeper.calls.next())
        assertEquals(listOf("reset", "start"), client.calls.toList())
        stream.close()
    }

    @Test
    fun anInvalidatedDeviceMovesToTheNewDefaultAtOnce() = runTest {
        val (stream, client) = started()
        api.plug(anEndpoint("usb", input = true))
        api.defaultInput.value = "usb"

        client.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST))

        assertEquals("usb", sink.routes.next())
        assertNull(sink.errors.peek())
        stream.close()
    }

    @Test
    fun anInvalidatedDeviceWithNowhereToGoIsLostWithTheSystemCode() = runTest {
        val (stream, client) = started()
        api.unplug("mic")

        client.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = 0x88890004L))

        assertEquals(0x88890004L, sink.errors.next().platformCode)
        stream.close()
    }

    @Test
    fun anInvalidatedDeviceThatStaysIsOpenedAgainAndTheMissingTimeReported() = runTest {
        for (named: String? in listOf(null, "mic")) {
            val stream = host().openCapture(request(rate = 48_000, id = named), sink)
            stream.start()
            runCurrent()
            val old: FakeCapture = api.captures.next()
            old.emit(9f, 9f, 9f, 9f, 1f, 2f, timeNanos = 1_000_000L)
            assertEquals(List(4) { 9f }, sink.blocks.next().samples)
            old.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = 0x88890004L))

            val fresh: FakeCapture = api.captures.next()
            assertEquals("mic", fresh.source)
            // The partial block of the old client goes out before the gap.
            assertEquals(listOf(1f, 2f), sink.blocks.next().samples.take(2))
            // 6 frames from 1 000 000 ns end at 1 125 000 ns; 10 ms later is 480 frames at 48 kHz.
            fresh.emit(3f, 4f, 5f, 6f, timeNanos = 1_125_000L + 10_000_000L)

            assertEquals(480L, sink.restarts.next())
            assertEquals(listOf(3f, 4f, 5f, 6f), sink.blocks.next().samples)
            assertNull(sink.routes.peek())
            assertNull(sink.errors.peek())
            stream.close()
        }
    }

    @Test
    fun aDeviceThatCannotBeOpenedAgainIsRetriedAndThenLost() = runTest {
        val (stream, client) = started()
        val signal: FakeSignal = api.signals.next()
        // The thread sleeps before the failure comes, so that the failure's wake-up is not taken for a retry's.
        signal.awaitSleepOf(EVENT_PERIOD_MILLIS)
        api.captureRefused.value = true

        client.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = 0x88890004L))
        repeat(REOPEN_ATTEMPTS) {
            signal.awaitSleepOf(REOPEN_PAUSE_MILLIS)
            assertNull(sink.errors.peek())
            signal.set()
        }

        assertEquals(0x88890004L, sink.errors.next().platformCode)
        stream.close()
    }

    @Test
    fun aRestartedAudioServiceIsWaitedForEvenWhileTheDeviceCannotBeSeen() = runTest {
        val (stream, client) = started()
        val signal: FakeSignal = api.signals.next()
        api.captureRefused.value = true
        api.unplug("mic")

        client.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = 0x88890010L))
        signal.awaitSleepOf(REOPEN_PAUSE_MILLIS)
        api.plug(anEndpoint("mic", input = true))
        api.captureRefused.value = false
        signal.set()

        assertEquals("mic", api.captures.next().source)
        assertNull(sink.errors.peek())
        stream.close()
    }

    @Test
    fun anInvalidatedPlaybackIsOpenedAgain() = runTest {
        val source = CountingSource()
        val stream = host().openRender(request(), source)
        val old: FakeRender = api.renders.next()
        val signal: FakeSignal = api.signals.next()
        stream.start()
        repeat(2) { old.writes.next() }

        old.failNextWrite = DesktopAudioException(DesktopAudioError.DEVICE_LOST)
        old.take(5)

        val fresh: FakeRender = api.renders.next()
        assertEquals("speakers", fresh.source)
        assertEquals(0L, source.restarts.next())
        assertNull(source.errors.peek())
        assertNull(source.routes.peek())
        stream.close()
    }

    @Test
    fun aDeviceThatIsNotActiveForAWhileIsWaitedForAndOpenedAgain() = runTest {
        for (named: String? in listOf(null, "mic")) {
            api.plug(anEndpoint("usb-$named", input = true))
            val stream = host().openCapture(request(rate = 48_000, id = named), sink)
            stream.start()
            val client: FakeCapture = api.captures.next()
            val signal: FakeSignal = api.signals.next()
            signal.awaitSleepOf(EVENT_PERIOD_MILLIS)
            api.inactive.value = setOf("mic")
            // The system points the default elsewhere while the device is away.
            api.defaultInput.value = "usb-$named"

            client.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST, platformCode = 0x88890004L))
            repeat(3) {
                signal.awaitSleepOf(REOPEN_PAUSE_MILLIS)
                if (it < 2) signal.set()
            }
            api.inactive.value = emptySet()
            api.defaultInput.value = "mic"
            signal.set()

            val fresh: FakeCapture = api.captures.next()
            assertEquals("mic", fresh.source)
            fresh.emit(1f, 2f, 3f, 4f)
            assertEquals(0L, sink.restarts.next())
            assertNull(sink.routes.peek())
            assertNull(sink.errors.peek())
            sink.blocks.next()
            stream.close()
        }
    }

    @Test
    fun aDefaultStreamWhoseDeviceStaysAwayTakesTheNewDefault() = runTest {
        val (stream, client) = started()
        val signal: FakeSignal = api.signals.next()
        signal.awaitSleepOf(EVENT_PERIOD_MILLIS)
        api.plug(anEndpoint("usb", input = true))
        api.inactive.value = setOf("mic")
        api.defaultInput.value = "usb"

        client.fail(DesktopAudioException(DesktopAudioError.DEVICE_LOST))
        repeat(FOLLOW_GRACE_ATTEMPTS) {
            signal.awaitSleepOf(REOPEN_PAUSE_MILLIS)
            assertNull(sink.routes.peek())
            signal.set()
        }

        assertEquals("usb", sink.routes.next())
        assertNull(sink.errors.peek())
        stream.close()
    }

    @Test
    fun aDeviceTheStallWatchFindsAwayIsWaitedForToo() = runTest {
        val stream = host().openCapture(request(rate = 48_000, id = "mic"), sink)
        stream.start()
        val client: FakeCapture = api.captures.next()
        val signal: FakeSignal = api.signals.next()
        signal.awaitSleepOf(EVENT_PERIOD_MILLIS)
        api.inactive.value = setOf("mic")

        tick()
        signal.awaitSleepOf(REOPEN_PAUSE_MILLIS)
        api.inactive.value = emptySet()
        signal.set()

        val fresh: FakeCapture = api.captures.next()
        assertEquals("mic", fresh.source)
        assertNull(sink.errors.peek())
        // The watch guards the new client: silence from it still ends the stream.
        fresh.emit(1f, 2f, 3f, 4f)
        sink.blocks.next()
        repeat(6) { tick() }
        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        assertEquals("dispose", client.calls.last())
        stream.close()
    }

    @Test
    fun onlyAStreamOfACallMayTurnOtherSoundDown() = runTest {
        val host = host()
        val voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)

        val call = host.openRender(request(voice = voice), CountingSource())
        assertTrue(api.renders.next().spec.conversation)
        val music = host.openRender(request(), CountingSource())
        assertEquals(false, api.renders.next().spec.conversation)
        val plain = host.openCapture(request(), sink)
        assertEquals(false, api.captures.next().spec.conversation)

        call.close()
        music.close()
        plain.close()
    }

    @Test
    fun aDeviceThatDeliversNothingForFourSecondsIsLost() = runTest {
        val (stream, client) = started()

        repeat(3) { tick() }
        client.emit(0f, 0f, 0f, 0f)
        sink.blocks.next()
        repeat(4) { tick() }
        assertNull(sink.errors.peek())
        tick()

        assertEquals(DesktopAudioError.DEVICE_LOST, sink.errors.next().error)
        stream.close()
    }

    @Test
    fun aSystemCaptureIsALoopbackKeptRunningBySilenceAndMaySayNothingForLong() = runTest {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(channels = 2), sink)
        stream.start()
        runCurrent()
        val loopback: FakeCapture = api.captures.next()
        val keeper: FakeRender = api.renders.next()

        assertEquals("speakers loopback", loopback.source)
        assertEquals(DesktopStreamFormat(16_000, 2, DesktopSampleFormat.FLOAT32), stream.format)
        assertEquals("speakers", keeper.source)
        assertEquals(List(16) { 0f }, keeper.writes.next())
        repeat(10) {
            // Each round of the thread is progress; wake it and let it finish before the next look.
            loopback.emit(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
            sink.blocks.next()
            tick()
        }

        assertNull(sink.errors.peek())
        stream.close()
        assertEquals(listOf("start", "stop", "dispose"), keeper.calls.toList())
    }

    @Test
    fun aProcessTreeIsCapturedAtTheRequestedRateFromTheBuildThatCan() = runTest {
        val host = host()

        val own = host.openDeviceAudio(DesktopDeviceAudioTarget.OwnProcess, request(), sink)
        val other = host.openDeviceAudio(DesktopDeviceAudioTarget.OtherProcess(7), request(), sink)

        assertEquals("process $OWN_PID", api.captures.next().source)
        assertEquals("process 7", api.captures.next().source)
        assertEquals(16_000, own.format.sampleRate)
        // Only our own process is kept audible by a playback of ours.
        assertEquals("speakers", api.renders.next().source)
        assertNull(api.renders.peek())
        own.close()
        other.close()

        // Below the documented build only trying tells.
        api.build = 20_347
        assertEquals(
            DesktopDeviceAudioSupport.Status.UNKNOWN,
            host.deviceAudioSupport(DesktopDeviceAudioTarget.OwnProcess).status,
        )
        // Only an answer that the system has no such capture is taken for one.
        for ((code: Long, expected: DesktopAudioError) in listOf(
            0x80004001L to DesktopAudioError.UNSUPPORTED_RUNTIME,
            0x80040154L to DesktopAudioError.UNSUPPORTED_RUNTIME,
            0x80070057L to DesktopAudioError.FAILED,
        )) {
            api.captureFailure = DesktopAudioException(DesktopAudioError.FAILED, platformCode = code)
            val failedTry = assertFailsWith<DesktopAudioException> {
                host.openDeviceAudio(DesktopDeviceAudioTarget.OwnProcess, request(), sink)
            }
            assertEquals(expected, failedTry.error)
        }
        api.captureFailure = null

        api.build = 19_040
        assertEquals(
            DesktopDeviceAudioSupport(DesktopDeviceAudioSupport.Status.OS_VERSION_TOO_OLD, "10.0.19041"),
            host.deviceAudioSupport(DesktopDeviceAudioTarget.OwnProcess),
        )
        assertEquals(
            DesktopDeviceAudioSupport.Status.SUPPORTED,
            host.deviceAudioSupport(DesktopDeviceAudioTarget.WholeSystem).status,
        )
        val refused = assertFailsWith<DesktopAudioException> {
            host.openDeviceAudio(DesktopDeviceAudioTarget.OwnProcess, request(), sink)
        }
        assertEquals(DesktopAudioError.UNSUPPORTED_RUNTIME, refused.error)
    }

    @Test
    fun theSilenceOfAnotherProcessIsHandedOverAsZerosOfTheSameLength() = runTest {
        val stream = host().openDeviceAudio(DesktopDeviceAudioTarget.OtherProcess(7), request(rate = 48_000), sink)
        val start: Long = api.now.value
        stream.start()
        val client: FakeCapture = api.captures.next()
        val signal: FakeSignal = api.signals.next()

        // 48 frames of silence are older than the lag.
        api.now.value = start + FILL_LAG_NANOS + 1_000_000L
        signal.set()
        repeat(12) {
            val block: Block = sink.blocks.next()
            assertEquals(List(4) { 0f }, block.samples)
            assertEquals(start + it * 4 * 1_000_000_000L / 48_000, block.timeNanos)
        }
        // A packet 30 ms after the zeros ended: 1440 frames of silence come before it.
        client.emit(1f, 2f, 3f, 4f, timeNanos = start + 31_000_000L)
        repeat(360) { assertEquals(List(4) { 0f }, sink.blocks.next().samples) }

        assertEquals(listOf(1f, 2f, 3f, 4f), sink.blocks.next().samples)
        assertNull(sink.errors.peek())
        stream.close()
    }

    @Test
    fun oneProcessWithoutItsChildrenIsRefusedNotWidened() = runTest {
        val host = host()
        val alone = DesktopDeviceAudioTarget.OtherProcess(7, includeChildren = false)

        assertEquals(DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT, host.deviceAudioSupport(alone).status)
        val refused = assertFailsWith<DesktopAudioException> { host.openDeviceAudio(alone, request(), sink) }

        assertEquals(DesktopAudioError.PLATFORM_CANNOT, refused.error)
        assertNull(api.captures.peek())
    }

    @Test
    fun voiceProcessingIsMonoAtARateOfTheDspAndEchoCancellationKeepsAPlayback() = runTest {
        val echo = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)
        val host = host()

        val asked = host.openCapture(request(rate = 22_050, channels = 2, voice = echo), sink)
        val other = host.openCapture(request(rate = 48_000, voice = setOf(DesktopVoiceFeature.GAIN_CONTROL)), sink)

        assertEquals(DesktopStreamFormat(22_050, 1, DesktopSampleFormat.FLOAT32), asked.format)
        assertEquals(mapOf(DesktopVoiceFeature.ECHO_CANCELLATION to true), asked.applied.value)
        assertEquals(16_000, other.format.sampleRate)
        assertEquals("speakers", api.renders.next().source)
        assertNull(api.renders.peek())
        assertEquals(3, host.voiceFeatures(null).size)
        api.voiceCapture = false
        assertTrue(host.voiceFeatures(null).isEmpty())
        asked.close()
        other.close()
    }

    @Test
    fun onlyAPlainMicrophoneIsAskedForRaw() = runTest {
        val host = host()

        val plain = host.openCapture(request(), sink)
        assertTrue(api.captures.next().spec.raw)
        val voice = host.openCapture(request(voice = setOf(DesktopVoiceFeature.NOISE_SUPPRESSION)), sink)
        assertEquals(false, api.captures.next().spec.raw)
        val system = host.openDeviceAudio(DesktopDeviceAudioTarget.WholeSystem, request(), sink)
        assertEquals(false, api.captures.next().spec.raw)

        plain.close()
        voice.close()
        system.close()
    }

    @Test
    fun aConversationTakesTheDevicesForCallsAndSaysSo() = runTest {
        api.plug(anEndpoint("headset", input = true))
        api.plug(anEndpoint("earpiece", input = false))
        api.callInput.value = "headset"
        api.callOutput.value = "earpiece"
        val host = host()

        val talk = host.openCapture(request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), sink)
        assertEquals("headset", api.captures.next().source)
        assertEquals("earpiece", api.renders.next().source)
        talk.start()
        assertEquals("headset", sink.routes.next())

        val heard = CountingSource()
        val answer = host.openRender(request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), heard)
        val playback: FakeRender = api.renders.next()
        assertEquals("earpiece", playback.source)
        answer.start()
        assertEquals("earpiece", heard.routes.next())
        repeat(2) { playback.writes.next() }
        answer.stop()
        // A second run says it again, and nothing of the full buffer counts as played by saying so.
        answer.start()
        assertEquals("earpiece", heard.routes.next())
        answer.stop()
        assertEquals(0L, answer.playedFrames.value)

        val plain = host.openCapture(request(), sink)
        assertEquals("mic", api.captures.next().source)
        talk.close()
        answer.close()
        plain.close()
    }

    @Test
    fun playbackFillsTheBufferAndCountsWhatTheDeviceTook() = runTest {
        val source = CountingSource()
        val stream = host().openRender(request(), source)
        val client: FakeRender = api.renders.next()
        assertEquals(DesktopStreamFormat(16_000, 1, DesktopSampleFormat.FLOAT32), stream.format)
        assertEquals(3L, stream.latencyFrames)
        stream.start()

        assertEquals(List(4) { 1f }, client.writes.next())
        assertEquals(List(4) { 2f }, client.writes.next())
        client.take(5)
        assertEquals(List(4) { 3f }, client.writes.next())
        stream.stop()
        // 12 handed over, 7 of them still in the buffer.
        assertEquals(5L, stream.playedFrames.value)

        stream.flush()
        assertEquals(12L, stream.playedFrames.value)
        assertEquals(listOf("start", "stop", "reset"), client.calls.toList())
        stream.close()
    }

    @Test
    fun aFlushOfARunningPlaybackDiscardsTheBufferOnItsThread() = runTest {
        val source = CountingSource()
        val stream = host().openRender(request(), source)
        val client: FakeRender = api.renders.next()
        stream.start()
        repeat(2) { client.writes.next() }

        stream.flush()

        assertEquals(List(4) { 3f }, client.writes.next())
        assertEquals(List(4) { 4f }, client.writes.next())
        assertEquals(listOf("start", "stop", "reset", "start"), client.calls.toList())
        stream.stop()
        assertEquals(8L, stream.playedFrames.value)
        stream.close()
    }

    @Test
    fun aStreamClosedFromItsCallbackIsReleasedByItsThreadAfterwards() = runTest {
        val (stream, client) = started()
        val signal: FakeSignal = api.signals.next()
        sink.during = {
            stream.close()
            assertTrue("dispose" !in client.calls)
        }

        client.emit(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)

        signal.closed.next()
        assertEquals(listOf("reset", "start", "stop", "stop", "dispose"), client.calls.toList())
        assertEquals(1, sink.blocks.size)
        stream.close()
    }

    @Test
    fun aRefusedStartStartsNothingAndCarriesTheCode() = runTest {
        val stream = host().openCapture(request(voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION)), sink)
        val client: FakeCapture = api.captures.next()
        val keeper: FakeRender = api.renders.next()
        client.startFailure = DesktopAudioException(DesktopAudioError.BUSY, platformCode = 5L)

        val error = assertFailsWith<DesktopAudioException> { stream.start() }

        assertEquals(5L, error.platformCode)
        assertEquals(listOf("start", "stop"), keeper.calls.toList())
        stream.close()
    }

    @Test
    fun anUnknownDeviceOrOneOfTheWrongDirectionIsNotOpened() = runTest {
        val host = host()

        for (id: String in listOf("gone", "speakers")) {
            val error = assertFailsWith<DesktopAudioException> { host.openCapture(request(id = id), sink) }
            assertEquals(DesktopAudioError.DEVICE_NOT_FOUND, error.error)
        }
        assertNull(api.captures.peek())
    }

    @Test
    fun aacTakesOnlyTheRatesOfTheEncoderAndTheNearestBitRate() = runTest {
        val host = host()

        for ((rate: Int, channels: Int) in listOf(16_000 to 1, 48_000 to 6)) {
            val error = assertFailsWith<DesktopAudioException> { host.createAacWriter("a", rate, channels) }
            assertEquals(DesktopAudioError.UNSUPPORTED_FORMAT, error.error)
        }
        host.createAacWriter("a", 44_100, 1)
        host.createAacWriter("b", 48_000, 2, bitRate = 320_000)
        val writer = host.createAacWriter("c", 48_000, 1, bitRate = 96_000)

        assertEquals(
            listOf(listOf<Any>("a", 44_100, 1, 16_000), listOf("b", 48_000, 2, 24_000), listOf("c", 48_000, 1, 12_000)),
            api.aacRequests,
        )
        assertTrue(host.aacAvailable())
        api.aacEncoder = false
        assertEquals(false, host.aacAvailable())
        api.aacFile.writeResult = 0x80004005.toInt()
        val failed = assertFailsWith<DesktopAudioException> { writer.write(FloatArray(4), 0, 4) }
        assertEquals(0x80004005L, failed.platformCode)
        writer.finish()
        writer.finish()
        assertEquals(1, api.aacFile.closes)
        assertFailsWith<DesktopAudioException> { writer.write(FloatArray(4), 0, 4) }
    }

    @Test
    fun whatTheSystemSaysIsReadIntoTheSeamsTypes() {
        assertEquals(DesktopAudioError.PERMISSION_DENIED, audioError(E_ACCESSDENIED, opening = true))
        assertEquals(DesktopAudioError.BUSY, audioError(AUDCLNT_E_DEVICE_IN_USE, opening = true))
        assertEquals(DesktopAudioError.DEVICE_NOT_FOUND, audioError(AUDCLNT_E_DEVICE_INVALIDATED, opening = true))
        assertEquals(DesktopAudioError.DEVICE_LOST, audioError(AUDCLNT_E_DEVICE_INVALIDATED, opening = false))
        assertEquals(DesktopAudioError.DEVICE_LOST, audioError(AUDCLNT_E_SERVICE_NOT_RUNNING, opening = false))
        assertEquals(DesktopAudioError.DEVICE_LOST, audioError(AUDCLNT_E_ENDPOINT_CREATE_FAILED, opening = false))
        assertEquals(DesktopPermission.DENIED, consent(machine = "Allow", user = "Allow", desktopApps = "Deny"))
        assertEquals(DesktopPermission.GRANTED, consent(machine = null, user = "Allow", desktopApps = null))
        assertEquals(DesktopPermission.UNKNOWN, consent(machine = "Allow", user = null, desktopApps = null))
        assertEquals(DesktopDeviceKind.BLUETOOTH, windowsDeviceKind("BTHHFENUM", 5, input = true))
        assertEquals(DesktopDeviceKind.USB, windowsDeviceKind("USB", 4, input = true))
        assertEquals(DesktopDeviceKind.VIRTUAL, windowsDeviceKind("ROOT", 1, input = true))
        assertEquals(DesktopDeviceKind.BUILT_IN, windowsDeviceKind("HDAUDIO", 1, input = true))
        assertEquals(DesktopDeviceKind.WIRED, windowsDeviceKind("HDAUDIO", 3, input = true))
        assertEquals(DesktopDeviceKind.LINE_IN, windowsDeviceKind("HDAUDIO", 2, input = true))
        assertEquals(DesktopDeviceKind.UNKNOWN, windowsDeviceKind(null, null, input = true))
        // What is part of the machine is built in or on its jack, whatever bus found it.
        for (bus: String in listOf("ACP", "SOUNDWIRE", "SWD")) {
            assertEquals(DesktopDeviceKind.BUILT_IN, windowsDeviceKind(bus, 4, input = true, inMachine = true), bus)
            assertEquals(DesktopDeviceKind.WIRED, windowsDeviceKind(bus, 5, input = true, inMachine = true), bus)
        }
        assertEquals(DesktopDeviceKind.UNKNOWN, windowsDeviceKind("ACP", 4, input = true))
        assertEquals(DesktopDeviceKind.VIRTUAL, windowsDeviceKind("ROOT", 4, input = true, inMachine = true))
        assertEquals(DesktopDeviceKind.USB, windowsDeviceKind("USB", 4, input = true, inMachine = true))
        // The same form factor on an output is a line out, which the kinds do not name.
        assertEquals(DesktopDeviceKind.UNKNOWN, windowsDeviceKind("HDAUDIO", 2, input = false))
        assertEquals(0x3F, speakerMask(6))
        assertEquals(0x63F, speakerMask(8))
        assertEquals(DesktopAudioError.UNSUPPORTED_RUNTIME, aacError(0xC00D5212.toInt()))
        assertEquals(DesktopAudioError.FAILED, aacError(0x80004005.toInt()))
    }
}
