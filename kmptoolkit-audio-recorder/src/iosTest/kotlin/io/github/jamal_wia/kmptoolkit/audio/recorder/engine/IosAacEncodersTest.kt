@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioFile
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUnlessOpen
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IosAacEncodersTest {

    // timing-hygiene-ignore: TH4 create a file with a random name that only this test instance writes and deletes
    private val path: String = NSTemporaryDirectory() + NSUUID().UUIDString + ".m4a"
    private val format = PcmFormat(16_000, 1, SampleFormat.FLOAT32)
    private val second = FloatArray(16_000) { (sin(2 * PI * 440 * it / 16_000) * 0.5).toFloat() }

    @AfterTest
    fun delete() {
        NSFileManager.defaultManager.removeItemAtPath(path, null)
    }

    private fun open(): AudioEncoder = assertIs<EncoderResult.Success<AudioEncoder>>(
        // The default 128 kbit/s is more than the encoder offers at 16 kHz mono.
        IosAacEncoders.open(Codec.Aac(), format, EncoderTarget.Path(path)),
    ).value

    @Test
    fun encodedSecond_readsBackAsOneSecond() {
        val encoder = open()
        assertIs<EncoderResult.Success<Unit>>(encoder.encode(second, 0, 8_000))
        assertIs<EncoderResult.Success<Unit>>(encoder.encode(second, 8_000, 8_000))
        assertIs<EncoderResult.Success<Unit>>(encoder.finish())

        val file = AVAudioFile(forReading = NSURL.fileURLWithPath(path), error = null)
        assertEquals(16_000.0, file.fileFormat.sampleRate)
        // AAC pads by whole packets at both ends.
        assertTrue(file.length in 16_000L..20_096L, "length ${file.length}")
    }

    @Test
    fun theBitRate_isPerChannel() {
        val stereo = PcmFormat(48_000, 2, SampleFormat.FLOAT32)
        val encoder = assertIs<IosAacEncoderPort.M4aEncoder>(
            assertIs<EncoderResult.Success<AudioEncoder>>(
                IosAacEncoders.open(Codec.Aac(bitRate = 64_000), stereo, EncoderTarget.Path(path)),
            ).value,
        )

        assertEquals(128_000, encoder.bitRate)
        encoder.abandon()
    }

    @Test
    fun theClassIsSetAgainOnTheOpenFile_andAFileThatStaysUnprotectedIsNotKept() {
        for (accepted in listOf(true, false)) {
            val asked: MutableList<String?> = mutableListOf()
            val encoders = IosAacEncoderPort(
                object : IosFileProtection {
                    override fun protectionOf(path: String): String? = null

                    override fun protect(path: String, protection: String?): Boolean {
                        asked += protection
                        return accepted
                    }
                },
            )

            val opened = encoders.open(Codec.Aac(), format, EncoderTarget.Path(path))

            assertEquals(listOf<String?>(NSFileProtectionCompleteUnlessOpen), asked)
            if (accepted) {
                assertIs<EncoderResult.Success<AudioEncoder>>(opened).value.abandon()
            } else {
                assertIs<EncoderResult.Failure>(opened)
                assertTrue(!NSFileManager.defaultManager.fileExistsAtPath(path))
            }
        }
    }

    @Test
    fun abandon_removesTheFile_andNothingIsAcceptedAfterwards() {
        val encoder = open()
        encoder.encode(second, 0, 8_000)
        encoder.abandon()
        encoder.abandon()

        assertTrue(!NSFileManager.defaultManager.fileExistsAtPath(path))
        assertIs<EncoderResult.Failure>(encoder.encode(second, 0, 100))
    }

    @Test
    fun onlyAacAtItsRates_isSupported() {
        assertIs<Support.No>(IosAacEncoders.support(Codec.Flac(), format))
        assertIs<Support.No>(IosAacEncoders.support(Codec.Aac(), PcmFormat(96_000, 1, SampleFormat.FLOAT32)))
        assertEquals(Support.Supported, IosAacEncoders.support(Codec.Aac(), format))
    }
}
