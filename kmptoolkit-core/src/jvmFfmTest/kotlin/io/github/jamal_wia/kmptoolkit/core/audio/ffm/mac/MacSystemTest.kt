package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.NativeAudioHosts
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * The real bindings, as far as they can be exercised without a microphone, a sound or a permission prompt: they skip on
 * any other operating system.
 */
class MacSystemTest {

    private fun onMac() = assumeTrue(System.getProperty("os.name").startsWith("Mac"))

    @Test
    fun everySymbolTheBindingsUseIsThere() {
        onMac()
        FfmCoreAudioApi()
        val coreAudio = MacLibrary("/System/Library/Frameworks/CoreAudio.framework/CoreAudio")
        listOf(
            "AudioHardwareCreateProcessTap",
            "AudioHardwareDestroyProcessTap",
            "AudioHardwareCreateAggregateDevice",
            "AudioHardwareDestroyAggregateDevice",
        ).forEach { coreAudio.symbol(it) }
    }

    @Test
    fun devicesAreDescribedAndThePermissionIsReadWithoutAsking() {
        onMac()
        val api = FfmCoreAudioApi()
        api.deviceHandles().mapNotNull(api::describe).forEach {
            assertTrue(it.device.id.isNotEmpty())
            assertTrue(it.device.isInput || it.device.isOutput)
        }
        assertTrue(api.microphoneAuthorization() in AUTHORIZATION_NOT_DETERMINED..AUTHORIZATION_AUTHORIZED)
    }

    @Test
    fun aTestJvmIsNotAnApplicationWithoutDescriptions() {
        onMac()
        assertFalse(FfmCoreAudioApi().lacksUsageDescription("NSMicrophoneUsageDescription"))
    }

    @Test
    fun aPrivateAggregateSaysSoInItsComposition() {
        onMac()
        val api = FfmCoreAudioApi()
        val output: Int = api.defaultDevice(input = false)
        assumeTrue(output != 0)
        val aggregate: Int = java.lang.foreign.Arena.ofConfined().use { api.createAggregate(it, null, output) }
        try {
            assertTrue(api.isPrivateAggregate(aggregate))
            assertFalse(api.isPrivateAggregate(output))
        } finally {
            api.destroyTap(0, aggregate)
        }
    }

    @Test
    fun theProviderGivesTheNativeHostOnMac() {
        onMac()
        assertEquals(DesktopAudioRuntime.NATIVE_MACOS, NativeAudioHosts().create("Mac OS X")?.runtime)
    }

    @Test
    fun aHandBuiltBlockCallsBack() {
        onMac()
        // Called the way the system calls a block: its third pointer is the function, the block its first argument.
        val called = AtomicBoolean()
        java.lang.foreign.Arena.ofConfined().use { arena ->
            val block = MacObjectiveC().booleanBlock(arena) { called.set(it) }
            val invoke = block.get(java.lang.foreign.ValueLayout.ADDRESS, 16)
            NATIVE_LINKER.downcallHandle(
                invoke,
                java.lang.foreign.FunctionDescriptor.ofVoid(
                    java.lang.foreign.ValueLayout.ADDRESS,
                    java.lang.foreign.ValueLayout.JAVA_BYTE,
                ),
            ).invokeWithArguments(block, 1.toByte())
        }
        assertTrue(called.get())
    }

    @Test
    fun theSystemConverterKeepsToneAndTimingAtAThirdOfTheRate() {
        onMac()
        val converter: MacRateConverter = FfmCoreAudioApi().createRateConverter(48_000, 16_000, 2)
        try {
            repeat(2) {
                // One second of 1 kHz on the left, a step half way through on the right.
                val input = FloatArray(48_000 * 2) { index ->
                    val frame = index / 2
                    when {
                        index % 2 == 0 -> sin(2 * PI * 1_000 * frame / 48_000).toFloat() * 0.5f
                        frame >= 24_000 -> 0.5f
                        else -> 0f
                    }
                }
                var output = FloatArray(0)
                var at = 0
                while (at < 48_000) {
                    val frames = minOf(480, 48_000 - at)
                    output += converter.convert(input.copyOfRange(at * 2, (at + frames) * 2), frames)
                    at += frames
                }
                val streamed: Int = output.size / 2
                output += converter.flush()
                val total: Int = output.size / 2

                // The converter holds a little back until the end, and gives all of it then.
                assertTrue(streamed in 15_800..16_000, "streamed $streamed")
                assertTrue(total in 15_990..16_010, "total $total")
                val rising = (101 until 15_900).count { output[(it - 1) * 2] < 0f && output[it * 2] >= 0f }
                assertTrue(rising in 986..989, "rising $rising")
                // No delay: the step of input frame 24000 comes out at output frame 8000.
                val step = (0 until total).first { output[it * 2 + 1] >= 0.25f }
                assertTrue(step in 7_998..8_002, "step at $step")
                converter.reset()
            }
        } finally {
            converter.dispose()
        }
    }

    @Test
    fun aacIsWrittenAsAPlayableFile() {
        onMac()
        val file: File = File.createTempFile("kmptoolkit", ".m4a")
        try {
            val output: MacAacFile = FfmCoreAudioApi().createAacFile(file.path, 48_000, 1, 96_000)
            val block = FloatArray(4_800) { (sin(it * 2 * Math.PI * 1_000 / 48_000) * 0.5).toFloat() }
            repeat(10) { assertEquals(0, output.write(block, 0, block.size)) }
            assertEquals(0, output.close())

            val bytes: ByteArray = file.readBytes()
            val head = String(bytes, 0, 12, Charsets.ISO_8859_1)
            assertTrue("ftyp" in head, head)
            // The index atom is written only when the file is completed.
            assertTrue("moov" in String(bytes, Charsets.ISO_8859_1))
        } finally {
            file.delete()
        }
    }
}
