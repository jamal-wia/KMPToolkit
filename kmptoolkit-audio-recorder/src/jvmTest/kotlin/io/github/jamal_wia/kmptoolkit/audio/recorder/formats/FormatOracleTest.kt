@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.formats

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac.FlacEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.OggPageWriter
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusHead
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.opusTags
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.openWavWriter
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.getOrNull
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.getOrNull
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import java.io.ByteArrayInputStream
import java.io.File
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioSystem
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The files of the writers as the JDK reads them. The same files stay under `build/format-oracle`, so that they can
 * also be checked by hand with a reference decoder.
 */
class FormatOracleTest {
    private val out: File = File("build/format-oracle").apply { mkdirs() }
    private val files: FakeFileAccess = FakeFileAccess().also { it.createDirectory("/r") }

    private fun keep(name: String): ByteArray {
        val bytes: ByteArray = checkNotNull(files.readBytes("/r/$name", 1L shl 24).getOrNull())
        File(out, name).writeBytes(bytes)
        return bytes
    }

    @Test
    fun theJdkReadsWhatTheWriterWrote() {
        val random = Random(5)
        for ((name, sampleFormat, channels) in listOf(
            Triple("i16", SampleFormat.INT16, 1),
            Triple("i24", SampleFormat.INT24, 2),
        )) {
            var value = 0f
            val samples = FloatArray(20_000 * channels) {
                value = (value + (random.nextFloat() - 0.5f) / 20).coerceIn(-0.9f, 0.9f)
                value
            }
            val format = PcmFormat(16_000, channels, sampleFormat)
            val wav = checkNotNull(openWavWriter(files, "/r/$name.wav", format).getOrNull())
            wav.write(samples)
            wav.finish()
            val read: AudioFileFormat = AudioSystem.getAudioFileFormat(ByteArrayInputStream(keep("$name.wav")))
            assertEquals(20_000, read.frameLength)
            assertEquals(channels, read.format.channels)
            assertEquals(16_000f, read.format.sampleRate)

            files.writeAtomically("/r/$name.flac", ByteArray(0))
            val writer = checkNotNull(files.openWriter("/r/$name.flac").getOrNull())
            val encoder = (FlacEncoder.open(writer, format, 8) as EncoderResult.Success).value
            encoder.encode(samples, 0, 20_000)
            encoder.finish()
            writer.close()
            keep("$name.flac")
        }
        files.writeAtomically("/r/opus.ogg", ByteArray(0))
        val writer = checkNotNull(files.openWriter("/r/opus.ogg").getOrNull())
        val ogg = OggPageWriter(writer, 7)
        ogg.writePacket(opusHead(1, 312, 48_000), 0, flush = true)
        ogg.writePacket(opusTags("kt"), 0, flush = true)
        // One packet of 20 ms of silence.
        ogg.writePacket(byteArrayOf(0xF8.toByte(), 0xFF.toByte(), 0xFE.toByte()), 960, endOfStream = true)
        writer.close()
        keep("opus.ogg")
    }
}
