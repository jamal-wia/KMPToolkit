@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileAccess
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

    /** The fake, noting the protection every file is created with. */
    private val access: FileAccess = object : FileAccess by files {
        override fun createWriter(path: String, options: WriteOptions): FileResult<FileWriter> {
            protections += options.protection
            return files.createWriter(path, options)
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

    private fun forwarder(wav: Boolean, flac: Boolean, maxWavDataBytes: Long = Long.MAX_VALUE) =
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
    fun noOutputs_writeNoFile() {
        val forwarder = forwarder(wav = false, flac = false)

        forwarder.write(BroadcastTrack.APP_AUDIO, block(48_000, 0.5f))
        forwarder.broadcastFinished()

        assertEquals(false, files.exists(path("app-7_p01.wav")))
    }
}
