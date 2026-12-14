package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopRenderSource
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.NativeAudioHosts
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/** A hang bound only. */
private const val HANG_SECONDS: Long = 60L

/**
 * The real bindings; they skip on any other operating system. All but the lookup of the entry points measure the
 * system and its hardware, so they run only with `KMPTOOLKIT_AUDIO_DEVICE_TESTS=true`. No test opens a microphone.
 */
class WinSystemTest {

    private fun onWindows() = assumeTrue(System.getProperty("os.name").startsWith("Windows"))

    private fun withDevices() {
        onWindows()
        // timing-hygiene-ignore: TH5 host opt-in of the tier that measures this machine's audio hardware
        assumeTrue(System.getenv("KMPTOOLKIT_AUDIO_DEVICE_TESTS") == "true")
    }

    private fun host(): DesktopAudioHost = checkNotNull(NativeAudioHosts().create("Windows 11"))

    @Test
    fun everyEntryPointTheBindingsUseIsThere() {
        onWindows()
        mapOf(
            "ole32.dll" to listOf("CoGetApartmentType", "CoIncrementMTAUsage", "CoCreateInstance", "CoTaskMemFree", "PropVariantClear"),
            "kernel32.dll" to listOf("CreateEventW", "SetEvent", "WaitForSingleObject", "CloseHandle"),
            "advapi32.dll" to listOf("RegGetValueW"),
            "mmdevapi.dll" to listOf("ActivateAudioInterfaceAsync"),
            "mfplat.dll" to listOf("MFStartup", "MFCreateMediaType", "MFCreateSample", "MFCreateMemoryBuffer"),
            "mfreadwrite.dll" to listOf("MFCreateSinkWriterFromURL"),
        ).forEach { (name, symbols) ->
            val library = WinLibrary(name)
            symbols.forEach { library.symbol(it) }
        }
    }

    @Test
    fun devicesThePermissionAndTheBuildAreRead() {
        withDevices()
        val api = FfmWasapiApi()

        api.endpoints().forEach {
            assertTrue(it.device.id.isNotEmpty())
            assertTrue(it.device.isInput != it.device.isOutput)
            assertTrue(it.mixRate >= 8_000 && it.mixChannels >= 1, "$it.mixRate")
            assertTrue(api.isActive(it.device.id))
            println("endpoint ${it.device} ${it.mixRate} Hz ${it.mixChannels} ch")
        }
        assertTrue(api.osBuild() >= 10_000)
        println("build ${api.osBuild()}, permission ${api.microphonePermission()}")
        assertEquals(DesktopAudioRuntime.NATIVE_WINDOWS, host().runtime)
    }

    // No test opens a microphone; an output client has the same method, so the binding runs on it.
    @Test
    fun theClientPropertiesReachTheClient() {
        withDevices()
        val api = FfmWasapiApi()
        val output: String = checkNotNull(api.defaultEndpointId(false))

        // Without the option every endpoint accepts them, which shows the call is the right one.
        assertEquals(0, api.clientPropertiesResult(output, raw = false))
        println("raw option on the default output: ${Integer.toHexString(api.clientPropertiesResult(output, raw = true))}")
    }

    // The process id comes from the slot two before the opt-out, so it shows the slots are counted right.
    @Test
    fun theDuckingOptOutReachesTheSession() {
        withDevices()
        val api = FfmWasapiApi()
        val output: WinEndpoint = checkNotNull(api.endpoint(checkNotNull(api.defaultEndpointId(false)), input = false))

        val (process: Long, result: Int) = api.duckingOptOutResult(output.device.id, output.mixRate, output.mixChannels)

        assertEquals(ProcessHandle.current().pid(), process)
        assertEquals(0, result)
    }

    @Test
    fun theVoiceCaptureDspTakesTheSettingsAndTellsThemBack() {
        withDevices()
        val voice = FfmVoiceCapture(FfmWasapiApi(), ComThread(Win32::singleThreaded))
        val present: Boolean = voice.present()
        println("voice capture DSP present: $present")
        assumeTrue(present)

        // Set up for the default devices and never started, so no device is opened.
        val client: VoiceCaptureClient = voice.create(
            WinClientSpec(
                WinSource.Endpoint("default"), input = true, sampleRate = 16_000, channelCount = 1, bufferFrames = 8_000,
                voice = setOf(DesktopVoiceFeature.ECHO_CANCELLATION, DesktopVoiceFeature.NOISE_SUPPRESSION),
            ),
            microphone = DEFAULT_DEVICE,
        )
        val applied = client.applied()
        client.dispose()

        assertEquals(true, applied[DesktopVoiceFeature.ECHO_CANCELLATION])
        assertEquals(true, applied[DesktopVoiceFeature.NOISE_SUPPRESSION])
    }

    @Test
    fun aacIsWrittenAsAPlayableFile() {
        withDevices()
        val file: File = File.createTempFile("kmptoolkit", ".m4a")
        try {
            val writer = host().createAacWriter(file.path, 48_000, 1, 96_000)
            val block = FloatArray(4_800) { (sin(it * 2 * Math.PI * 1_000 / 48_000) * 0.5).toFloat() }
            repeat(10) { writer.write(block, 0, block.size) }
            writer.finish()

            val bytes: ByteArray = file.readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue("ftyp" in text.take(12), text.take(12))
            assertTrue("moov" in text)
            // One second at 96 kbit/s.
            assertTrue(bytes.size in 8_000..24_000, "${bytes.size}")
        } finally {
            file.delete()
        }
    }

    @Test
    fun theAacEncoderOfThisSystemIsFound() {
        withDevices()
        assertTrue(host().aacAvailable())
    }

    @Test
    fun anAacFileThatGotNoSoundIsStillAPlayableFile() {
        withDevices()
        val file: File = File.createTempFile("kmptoolkit", ".m4a")
        try {
            val writer = host().createAacWriter(file.path, 48_000, 1, 96_000)
            writer.finish()

            val text = String(file.readBytes(), Charsets.ISO_8859_1)
            assertTrue("ftyp" in text.take(12), text.take(12))
            assertTrue("moov" in text)
        } finally {
            file.delete()
        }
    }

    @Test
    fun anAacFileThatCannotBeSetUpFailsAndLeavesNothing() {
        withDevices()
        val directory: File = java.nio.file.Files.createTempDirectory("kmptoolkit").toFile()
        try {
            val missing = File(directory, "none/sound.m4a")

            assertFailsWith<DesktopAudioException> { host().createAacWriter(missing.path, 48_000, 1) }
            assertFailsWith<DesktopAudioException> { host().createAacWriter(directory.path, 48_000, 1) }

            assertTrue(directory.isDirectory)
            assertTrue(directory.list().orEmpty().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aThreadWithoutAnApartmentIsNotTakenForSingleThreaded() {
        onWindows()
        assertEquals(false, Win32.singleThreaded())
    }

    @Test
    fun silenceIsPlayed() {
        withDevices()
        val played = CountDownLatch(1) // low-level-sync: blocking-thread - the test thread waits for the stream thread
        val errors: MutableList<DesktopAudioException> = java.util.Collections.synchronizedList(mutableListOf())
        var asked = 0
        val stream = host().openRender(
            DesktopStreamRequest(DesktopStreamFormat(16_000, 1, DesktopSampleFormat.FLOAT32)),
            object : DesktopRenderSource {
                override fun read(buffer: FloatArray, frames: Int): Int {
                    asked += frames
                    if (asked >= 16_000) played.countDown()
                    return 0
                }

                override fun onError(error: DesktopAudioException) {
                    errors.add(error)
                    played.countDown()
                }
            },
        )
        stream.start()
        assertTrue(played.await(HANG_SECONDS, TimeUnit.SECONDS), "nothing was asked for")
        stream.stop()
        assertEquals(emptyList(), errors)
        assertTrue(stream.playedFrames.value > 0)
        println("played ${stream.playedFrames.value}, latency ${stream.latencyFrames}")
        stream.close()
    }

    @Test
    fun theSystemSoundIsCapturedWhileNothingElsePlays() {
        withDevices()
        capture(DesktopDeviceAudioTarget.WholeSystem)
    }

    @Test
    fun theSoundOfThisProcessIsCaptured() {
        withDevices()
        capture(DesktopDeviceAudioTarget.OwnProcess)
    }

    // Counts what arrives and keeps none of it.
    private fun capture(target: DesktopDeviceAudioTarget) {
        // One latch for the first run and one for the run after a stop.
        val first = CountDownLatch(50) // low-level-sync: blocking-thread - as above
        val second = CountDownLatch(50) // low-level-sync: blocking-thread - as above
        val enough: java.util.concurrent.atomic.AtomicReference<CountDownLatch> = // low-level-sync: blocking-thread - read by the stream thread
            java.util.concurrent.atomic.AtomicReference(first)
        val errors: MutableList<DesktopAudioException> = java.util.Collections.synchronizedList(mutableListOf())
        val host: DesktopAudioHost = host()
        // A process that plays nothing may be given nothing: give it a playback of its own.
        val output = host.openRender(
            DesktopStreamRequest(DesktopStreamFormat(48_000, 2, DesktopSampleFormat.FLOAT32)),
            object : DesktopRenderSource {
                override fun read(buffer: FloatArray, frames: Int): Int = 0

                override fun onError(error: DesktopAudioException) = Unit
            },
        )
        output.start()
        val stream: DesktopCaptureStream = host.openDeviceAudio(
            target,
            DesktopStreamRequest(DesktopStreamFormat(48_000, 2, DesktopSampleFormat.FLOAT32)),
            object : DesktopCaptureSink {
                override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                    enough.get().countDown()
                }

                override fun onError(error: DesktopAudioException) {
                    errors.add(error)
                }
            },
        )
        stream.start()
        val arrived: Boolean = first.await(HANG_SECONDS, TimeUnit.SECONDS)
        stream.stop()
        enough.set(second)
        stream.start()
        val resumed: Boolean = second.await(HANG_SECONDS, TimeUnit.SECONDS)
        stream.close()
        output.close()
        assertNull(errors.firstOrNull())
        assertTrue(arrived, "$target delivered ${50 - first.count} blocks")
        assertTrue(resumed, "$target delivered ${50 - second.count} blocks after a stop")
    }
}
