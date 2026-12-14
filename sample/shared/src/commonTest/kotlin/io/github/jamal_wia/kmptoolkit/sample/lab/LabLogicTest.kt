package io.github.jamal_wia.kmptoolkit.sample.lab

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioProcessor
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val MONO_16: PcmFormat = PcmFormat(sampleRate = 16_000, channelCount = 1, sampleFormat = SampleFormat.INT16)
private val NO_PROCESSOR: AudioProcessor = AudioProcessor { }

private fun chunk(startFrame: Long, vararg values: Int, dropped: Long = 0): AudioChunk = AudioChunk(
    recordingId = RecordingId("test"),
    track = 0,
    samples = FloatArray(values.size) { values[it] / 32768f },
    channelCount = 1,
    sampleRate = 16_000,
    startFrame = startFrame,
    droppedFrames = dropped,
    captureTimeNanos = null,
)

private fun wav(vararg values: Int): ByteArray {
    val header: ByteArray = WavCodec.header(MONO_16, values.size * 2L)
    val data = ByteArray(values.size * 2) { index: Int ->
        (values[index / 2] shr (8 * (index % 2))).toByte()
    }
    return header + data
}

class StreamCheckTest {
    @Test
    fun chunksAcrossTwoSplitPartsCompareWithTheSameValues() {
        val check = StreamCheck()
        check.add(chunk(0, 1, -2, 3))
        check.add(chunk(3, -32768, 32767, 0, dropped = 5))

        val verdict: StreamVerdict = check.compare(
            listOf(WavPart(0, 0, wav(1, -2, 3, -32768)), WavPart(0, 4, wav(32767, 0))),
            MONO_16,
        )

        assertEquals(StreamVerdict(compared = 2, mismatched = 0, notInFile = 0, droppedFrames = 5), verdict)
        assertTrue(verdict.matches)
    }

    @Test
    fun aDifferentValueAndAMissingPositionAreReported() {
        val check = StreamCheck()
        check.add(chunk(0, 1, 2))
        check.add(chunk(2, 3, 4))

        val verdict: StreamVerdict = check.compare(listOf(WavPart(0, 0, wav(1, 5, 3))), MONO_16)

        assertEquals(StreamVerdict(compared = 1, mismatched = 1, notInFile = 1, droppedFrames = 0), verdict)
        assertFalse(verdict.matches)
    }

    @Test
    fun anEmptyStreamDoesNotMatch() {
        assertFalse(StreamCheck().compare(emptyList(), MONO_16).matches)
    }

    @Test
    fun twentyFourBitValuesKeepTheirSign() {
        val target = FloatArray(2)
        decodeSamples(
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0x40),
            0,
            target,
            0,
            2,
            PcmFormat(sampleRate = 48_000, channelCount = 1, sampleFormat = SampleFormat.INT24),
        )
        assertContentEquals(floatArrayOf(-1f / 8388608f, 0.5f), target)
    }

    @Test
    fun theFrequencyOfAToneIsFoundAndSilenceHasNone() {
        val tone = FloatArray(1600) { sin(2.0 * PI * 1000 * it / 16_000 + 0.1).toFloat() }
        val found: Float = assertNotNull(dominantFrequency(tone, 1, 16_000))
        assertTrue(found > 990f && found < 1010f, "found $found")
        assertNull(dominantFrequency(FloatArray(1600), 1, 16_000))
    }
}

class LabSettingsTest {
    @Test
    fun theDefaultFormIsARowA1Request() {
        val request: RecordingRequest = LabSettings().toRequest(null, NO_PROCESSOR)

        assertEquals(16_000, request.format.sampleRate)
        assertEquals(SampleFormat.INT16, request.format.sampleFormat)
        assertNotNull(request.outputs.stream)
        assertEquals(listOf("wav"), request.outputs.files.map { it.id.value })
        assertNull(request.split)
    }

    @Test
    fun combinedSourcesAndSplitComeFromTheForm() {
        val request: RecordingRequest = LabSettings(source = SourceMode.COMBINED_MIXED, splitSeconds = "30")
            .toRequest(AudioSources.deviceAudio(DeviceAudioScope.System), NO_PROCESSOR)

        assertTrue(request.sources.layout is TrackLayout.Mixed)
        assertEquals(30.seconds, request.split?.maxDuration)
    }

    @Test
    fun aFieldThatCannotMakeARequestIsRefused() {
        assertFailsWith<IllegalArgumentException> { LabSettings(chunkMillis = "x").toRequest(null, NO_PROCESSOR) }
        assertFailsWith<IllegalArgumentException> {
            LabSettings(source = SourceMode.DEVICE).toRequest(null, NO_PROCESSOR)
        }
        assertFailsWith<IllegalArgumentException> {
            LabSettings(input = InputChoice.DEVICE).toRequest(null, NO_PROCESSOR)
        }
    }
}

class ChecklistTest {
    @Test
    fun resultsSurviveARoundTrip() {
        val entries: Map<String, ChecklistEntry> = mapOf("A1" to ChecklistEntry(Verdict.FAIL, "gap\tat\n3 s"))

        val (device, read) = Checklist.decode(Checklist.encode("Pixel 8, 15", entries))

        assertEquals("Pixel 8, 15", device)
        assertEquals(mapOf("A1" to ChecklistEntry(Verdict.FAIL, "gap at 3 s")), read)
    }

    @Test
    fun theReportHoldsEveryDeviceRowOnce() {
        val report: String = Checklist.report("iOS", "iPhone", mapOf("I17" to ChecklistEntry(Verdict.PASS)))

        assertEquals(Checklist.rows.size, Checklist.rows.map { it.id }.distinct().size)
        // Each platform numbers its rows from 1 without holes, so a lost row shows without a total to keep by hand.
        val numbers: Map<Char, List<Int>> = Checklist.rows.groupBy(
            keySelector = { it.id.first() },
            valueTransform = { it.id.drop(1).takeWhile(Char::isDigit).toInt() },
        )
        assertEquals(setOf('A', 'I', 'M', 'W', 'L'), numbers.keys)
        for ((platform, found) in numbers) {
            assertEquals((1..found.max()).toList(), found.distinct().sorted(), "rows of ")
        }
        val reported: List<String> = report.lines().filter { '|' in it }.map { it.substringBefore(' ') }
        assertEquals(Checklist.rows.map { it.id }, reported)
        assertTrue(report.lines().any { it.startsWith("I17 | PASS |") })
        assertTrue(report.lines().any { it.startsWith("A1 | - |") })
    }
}

class LabSettingsCaptureOptionsTest {
    @Test
    fun theDefaultFormAsksForNoPlaybackPolicyAndNoCaptureOption() {
        val request: RecordingRequest = LabSettings(otherApps = OtherAppsAudio.MIX).toRequest(null, NO_PROCESSOR)

        assertNull(request.playback)
        assertFalse(request.privacySensitive)
        assertNull(request.attributionTag)
    }

    @Test
    fun theChosenPolicyAndCaptureOptionsReachTheRequest() {
        val settings = LabSettings(
            builtInOutput = BuiltInOutput.EARPIECE,
            otherApps = OtherAppsAudio.DUCK,
            privacySensitive = true,
            attributionTag = " audioLab ",
        )

        val request: RecordingRequest = settings.toRequest(null, NO_PROCESSOR)

        assertEquals(PlaybackPolicy(BuiltInOutput.EARPIECE, OtherAppsAudio.DUCK), request.playback)
        assertTrue(request.privacySensitive)
        assertEquals("audioLab", request.attributionTag)
    }

    @Test
    fun aBlankAttributionTagIsNoTag() {
        assertNull(LabSettings(attributionTag = "   ").toRequest(null, NO_PROCESSOR).attributionTag)
    }
}
