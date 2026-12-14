@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DesktopEncoderPortTest {

    private fun support(runtime: DesktopAudioRuntime, rate: Int, channels: Int = 1): Support =
        DesktopEncoderPort(FakeDesktopAudioHost(runtime))
            .support(Codec.Aac(64_000), PcmFormat(rate, channels, SampleFormat.INT16))

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))

    @Test
    fun `aac is offered by the native hosts at the rates their encoders take`() {
        assertEquals(Support.Supported, support(DesktopAudioRuntime.NATIVE_MACOS, 16_000, 2))
        assertEquals(Support.Supported, support(DesktopAudioRuntime.NATIVE_WINDOWS, 48_000))
        assertEquals(no(UnsupportedCode.COMBINATION_NOT_OFFERED), support(DesktopAudioRuntime.NATIVE_WINDOWS, 16_000))
        assertEquals(no(UnsupportedCode.COMBINATION_NOT_OFFERED), support(DesktopAudioRuntime.NATIVE_MACOS, 48_000, 6))
        assertEquals(no(UnsupportedCode.PLATFORM_CANNOT), support(DesktopAudioRuntime.NATIVE_LINUX, 48_000))
        assertEquals(no(UnsupportedCode.UNSUPPORTED_RUNTIME), support(DesktopAudioRuntime.JAVA_SOUND_ONLY, 48_000))
    }

    @Test
    fun `a system without the aac encoder says so in advance`() {
        val host = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_WINDOWS).apply { aacEncoder = false }
        val answer: Support = DesktopEncoderPort(host).support(Codec.Aac(64_000), PcmFormat(48_000, 1, SampleFormat.INT16))

        assertEquals(no(UnsupportedCode.PLATFORM_CANNOT), answer)
    }

    @Test
    fun `the encoder asks the host for a file at the bit rate of all channels`() {
        val host = FakeDesktopAudioHost(DesktopAudioRuntime.NATIVE_MACOS)
        val format = PcmFormat(48_000, 2, SampleFormat.INT16)

        val opened = DesktopEncoderPort(host).open(Codec.Aac(64_000), format, EncoderTarget.Path("take.m4a"))
        val encoder: AudioEncoder = assertIs<EncoderResult.Success<AudioEncoder>>(opened).value
        encoder.encode(FloatArray(20), 0, 10)
        encoder.finish()

        assertEquals(listOf<Pair<String, Int?>>("take.m4a" to 128_000), host.aacFiles)
        assertEquals(10, host.aacFrames)
    }
}
