@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.formats.decodeFlac
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileError
import io.github.jamal_wia.kmptoolkit.files.FileProtection
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.FileWriter
import io.github.jamal_wia.kmptoolkit.files.WriteOptions
import io.github.jamal_wia.kmptoolkit.files.exists
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.StandardTestDispatcher

class BroadcastFilesTest {

    // timing-hygiene-ignore: TH4 create a directory with a random name that only this test instance uses and deletes
    private val directory: String = NSTemporaryDirectory() + NSUUID().UUIDString
    private val files = FakeFileAccess()
    private val protections: MutableList<FileProtection> = mutableListOf()

    /** Set to make every write after the header of a file fail. */
    private var diskFull: Boolean = false

    /** The fake, noting the protection every file is created with. */
    private val access: FileAccess = object : FileAccess by files {
        override fun createWriter(path: String, options: WriteOptions): FileResult<FileWriter> {
            protections += options.protection
            val created: FileResult<FileWriter> = files.createWriter(path, options)
            return if (created is FileResult.Success) FileResult.Success(full(created.value)) else created
        }
    }

    /** [writer], which stops taking bytes behind the header once the disk is full. */
    private fun full(writer: FileWriter): FileWriter = object : FileWriter by writer {
        override fun append(bytes: ByteArray, offset: Int, length: Int): FileResult<Long> =
            if (diskFull && writer.size > 0) {
                FileResult.Failure(FileError.Io(writer.path))
            } else {
                writer.append(bytes, offset, length)
            }

        override fun writeAt(position: Long, bytes: ByteArray, offset: Int, length: Int): FileResult<Unit> =
            if (diskFull) {
                FileResult.Failure(FileError.Io(writer.path))
            } else {
                writer.writeAt(position, bytes, offset, length)
            }
    }
    private val dispatcher = StandardTestDispatcher()

    init {
        NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
    }

    @AfterTest
    fun delete() {
        NSFileManager.defaultManager.removeItemAtPath(directory, null)
    }

    private fun forwarder(wav: Boolean, flac: Boolean, maxWavDataBytes: Long? = null) =
        BroadcastAudioForwarder(
            BroadcastAudioChannel("group.test"),
            BroadcastOutputs(wav = wav, flac = flac),
            { directory },
            dispatcher,
            { 0L },
            access,
            startMillis = 7,
            maxWavDataBytes = maxWavDataBytes,
        )

    private fun path(name: String): String = "$directory/broadcast/kmptoolkit-audio-$name"

    private fun bytes(name: String): ByteArray = assertNotNull(files.readBytes(path(name), 1L shl 20).getOrNull())

    private fun samples16(wav: ByteArray): List<Int> = (44 until wav.size step 2).map {
        ((wav[it].toInt() and 0xFF) or (wav[it + 1].toInt() shl 8))
    }

    private fun block(sampleRate: Int, vararg samples: Float) = PcmBlock(samples, samples.size, 1, sampleRate)

    /** The total frames STREAMINFO states. */
    private fun flacFrames(flac: ByteArray): Long {
        assertEquals("fLaC", flac.decodeToString(0, 4))
        var total = 0L
        for (index in 21 until 26) total = (total shl 8) or (flac[index].toLong() and 0xFF)
        return total and 0xF_FFFF_FFFFL
    }

    @Test
    fun eachTrack_getsItsOwnWavAndFlac() {
        val forwarder = forwarder(wav = true, flac = true)

        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f, -0.5f))
        forwarder.write(BroadcastTrack.MICROPHONE, block(16_000, 0.25f))
        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.25f))
        forwarder.broadcastFinished()
        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 1f))

        assertContentEquals(listOf(16_384, -16_384, 8_192), samples16(bytes("app-7_p01.wav")))
        assertContentEquals(listOf(8_192), samples16(bytes("mic-7_p01.wav")))
        assertEquals(3L, flacFrames(bytes("app-7_p01.flac")))
        assertEquals(1L, flacFrames(bytes("mic-7_p01.flac")))
        assertEquals(List(4) { FileProtection.CompleteUnlessOpen }, protections)
    }

    @Test
    fun aWavIsReadableWhileTheBroadcastRuns() {
        val forwarder = forwarder(wav = true, flac = false)

        forwarder.write(BroadcastTrack.MICROPHONE, block(48_000, 0.5f))

        val wav: ByteArray = bytes("mic-7_p01.wav")
        assertEquals(2, wav[40].toInt())
        assertContentEquals(listOf(16_384), samples16(wav))
        forwarder.broadcastFinished()
    }

    @Test
    fun aNewFormat_startsANewPart() {
        val forwarder = forwarder(wav = true, flac = false)

        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f))
        forwarder.write(BroadcastTrack.APP_AUDIO, block(44_100, 0.25f))
        forwarder.broadcastFinished()

        assertContentEquals(listOf(16_384), samples16(bytes("app-7_p01.wav")))
        assertContentEquals(listOf(8_192), samples16(bytes("app-7_p02.wav")))
    }

    @Test
    fun aFullWav_goesOnInTheNextPart() {
        val forwarder = forwarder(wav = true, flac = false, maxWavDataBytes = 4)

        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f, 0.5f))
        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.25f))
        forwarder.broadcastFinished()

        assertContentEquals(listOf(16_384, 16_384), samples16(bytes("app-7_p01.wav")))
        assertContentEquals(listOf(8_192), samples16(bytes("app-7_p02.wav")))
    }

    @Test
    fun aWavPartEndsWhereTheFormatCan_whenNoSmallerLimitIsSet() {
        val forwarder = forwarder(wav = true, flac = false)

        for (channels in 1..2) {
            val format = PcmFormat(48_000, channels, SampleFormat.INT16)
            assertEquals(WavCodec.maxDataBytes(format), forwarder.wavLimit(format))
        }
    }

    @Test
    fun wavAndFlacParts_areNumberedOnTheirOwn() {
        val forwarder = forwarder(wav = true, flac = true, maxWavDataBytes = 4)

        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f, 0.5f))
        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.25f))
        forwarder.write(BroadcastTrack.APP_AUDIO, block(44_100, 0.125f))
        forwarder.broadcastFinished()

        assertContentEquals(listOf(4_096), samples16(bytes("app-7_p03.wav")))
        assertContentEquals(intArrayOf(16_384, 16_384, 8_192), decodeFlac(bytes("app-7_p01.flac")).samples)
        assertContentEquals(intArrayOf(4_096), decodeFlac(bytes("app-7_p02.flac")).samples)
        assertEquals(false, files.exists(path("app-7_p03.flac")))
    }

    @Test
    fun aFlacOfAnExtensionThatWasKilled_decodesUpToItsLastWholeFrame() {
        val forwarder = forwarder(wav = false, flac = true)
        val samples = FloatArray(5_000) { (it % 100) / 200f }

        forwarder.write(BroadcastTrack.MICROPHONE, PcmBlock(samples, samples.size, 1, 48_000))
        val cutOff = decodeFlac(bytes("mic-7_p01.flac"))
        forwarder.broadcastFinished()
        val finished = decodeFlac(bytes("mic-7_p01.flac"))

        val expected = IntArray(5_000) { WavCodec.toInteger(samples[it], 32_768.0) }
        assertEquals(0L, cutOff.totalFrames)
        assertContentEquals(expected.copyOf(4_096), cutOff.samples)
        assertEquals(5_000L, finished.totalFrames)
        assertContentEquals(expected, finished.samples)
    }

    @Test
    fun aFileThatCannotBeWritten_leavesTheRingGoingAndIsMarkedInIt() {
        for (kind in listOf("wav", "flac")) {
            diskFull = false
            val forwarder = forwarder(wav = kind == "wav", flac = kind == "flac")
            val ring = "$directory/kmptoolkit-audio-app.ring"
            forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f))
            assertEquals(false, assertNotNull(readRingHeader(ring)).fileFailed, kind)

            diskFull = true
            // FLAC writes by whole frames of 4096.
            val large = FloatArray(4_096) { 0.25f }
            forwarder.write(BroadcastTrack.APP_AUDIO, PcmBlock(large, large.size, 1, 48_000))
            forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.125f))

            val read = assertNotNull(readRing(ring, position = 1))
            assertEquals(4_097, read.samples.size, kind)
            assertEquals(true, read.header.fileFailed, kind)
            forwarder.broadcastFinished()
            files.deleteRecursively("$directory/broadcast")
        }
    }

    @Test
    fun noOutputs_writeNoFile() {
        val forwarder = forwarder(wav = false, flac = false)

        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f))
        forwarder.broadcastFinished()

        assertEquals(false, files.exists(path("app-7_p01.wav")))
    }
}
