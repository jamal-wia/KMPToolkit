package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.NativeAudioHosts
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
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
