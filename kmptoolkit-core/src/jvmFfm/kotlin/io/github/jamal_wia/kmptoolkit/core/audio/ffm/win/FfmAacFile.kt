package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import java.lang.foreign.Arena
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.io.IOException
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.roundToInt

/** `MF_VERSION`, and `MFSTARTUP_LITE`: no network sources. */
private const val MF_VERSION: Int = 0x00020070
private const val MF_STARTUP_LITE: Int = 1

private const val MAJOR_TYPE: String = "48eba18e-f8c9-4687-bf11-0a74c9f96a8f"
private const val SUBTYPE: String = "f7e34c9a-42e8-4714-b74b-cb29d72c35e5"
private const val CHANNELS: String = "37e48bf5-645e-4c5b-89de-ada9e29b696a"
private const val SAMPLES_PER_SECOND: String = "5faeeae7-0290-4c31-9e8a-c534f68d9dba"
private const val BYTES_PER_SECOND: String = "1aab75c8-cfef-451c-ab95-ac034b8e1731"
private const val BLOCK_ALIGNMENT: String = "322de230-9eeb-43bd-ab7a-ff412251541d"
private const val BITS_PER_SAMPLE: String = "f2deb57f-40fa-4764-aa33-ed4f2d1ff669"
private const val AUDIO: String = "73647561-0000-0010-8000-00AA00389B71"
private const val AAC: String = "00001610-0000-0010-8000-00AA00389B71"
private const val PCM: String = "00000001-0000-0010-8000-00AA00389B71"

private const val HNS_PER_SECOND: Long = 10_000_000L

/** The frames one AAC packet holds. */
private const val AAC_FRAME: Int = 1_024

private const val AUDIO_ENCODERS: String = "91c64bd0-f91e-4d8c-9276-db248279d975"
private const val MFT_ENUM_ALL: Int = 0x3F

// A GUID passed by value.
private val GUID_LAYOUT: MemoryLayout =
    MemoryLayout.structLayout(INT, SHORT, SHORT, MemoryLayout.sequenceLayout(8, ValueLayout.JAVA_BYTE))

private object MediaFoundation {
    private val platform = WinLibrary("mfplat.dll")
    private val readWrite = WinLibrary("mfreadwrite.dll")

    private val startup: MethodHandle by lazy { platform.handle("MFStartup", INT, INT, INT) }
    val mediaType: MethodHandle by lazy { platform.handle("MFCreateMediaType", INT, PTR) }
    val sample: MethodHandle by lazy { platform.handle("MFCreateSample", INT, PTR) }
    val memoryBuffer: MethodHandle by lazy { platform.handle("MFCreateMemoryBuffer", INT, INT, PTR) }
    val sinkWriter: MethodHandle by lazy {
        readWrite.handle("MFCreateSinkWriterFromURL", INT, PTR, PTR, PTR, PTR)
    }

    private val enumerate: MethodHandle by lazy {
        platform.handle("MFTEnumEx", INT, GUID_LAYOUT, INT, PTR, PTR, PTR, PTR)
    }

    /** How many encoders answer for AAC output. @throws DesktopAudioException without Media Foundation. */
    fun aacEncoders(): Int {
        initialize()
        return Arena.ofConfined().use { arena ->
            val output: MemorySegment = arena.allocate(32, 4) // MFT_REGISTER_TYPE_INFO
            MemorySegment.copy(arena.guid(AUDIO), 0, output, 0, 16)
            MemorySegment.copy(arena.guid(AAC), 0, output, 16, 16)
            val activates: MemorySegment = arena.out()
            val count: MemorySegment = arena.allocate(INT)
            val result: Int = try {
                enumerate.invokeWithArguments(
                    arena.guid(AUDIO_ENCODERS), MFT_ENUM_ALL, NULL, output, activates, count,
                ) as Int
            } catch (error: LinkageError) {
                throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME, error)
            }
            if (result < 0) return@use 0
            val found: Int = count.get(INT, 0)
            val array: MemorySegment = activates.pointer()
            val entries: MemorySegment = array.reinterpret(found * PTR.byteSize())
            for (i in 0 until found) release(entries.getAtIndex(PTR, i.toLong()))
            if (array != NULL) Win32.free(array)
            found
        }
    }

    private val started: Unit by lazy {
        check(startup.invokeWithArguments(MF_VERSION, MF_STARTUP_LITE) as Int)
        Unit
    }

    /** An edition of Windows without the media features has no Media Foundation. */
    fun initialize() {
        Win32.initialize()
        try {
            // Every entry point is looked up here, so that a missing library is one answer wherever it is missing.
            mediaType
            sample
            memoryBuffer
            sinkWriter
            started
        } catch (error: IllegalArgumentException) {
            throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME, error)
        } catch (error: LinkageError) {
            throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME, error)
        }
    }
}

internal fun aacEncoderPresent(): Boolean = try {
    MediaFoundation.aacEncoders() > 0
} catch (_: DesktopAudioException) {
    false
}

/** `MF_E_TOPO_CODEC_NOT_FOUND`: there is no AAC encoder on this system. */
private const val MF_E_TOPO_CODEC_NOT_FOUND: Int = 0xC00D5212.toInt()

/** What a failed call of the sink writer means. */
internal fun aacError(result: Int): DesktopAudioError = if (result == MF_E_TOPO_CODEC_NOT_FOUND) {
    DesktopAudioError.UNSUPPORTED_RUNTIME
} else {
    audioError(result, opening = true)
}

private fun checkAac(result: Int) {
    if (result < 0) throw DesktopAudioException(aacError(result), platformCode = result.toLong() and 0xFFFFFFFFL)
}

/**
 * An AAC-LC `.m4a` file written by the Media Foundation sink writer, from 16-bit PCM. A file that could not be set up
 * is not left behind.
 */
internal fun openAacFile(path: String, sampleRate: Int, channelCount: Int, bytesPerSecond: Int): WinAacFile {
    MediaFoundation.initialize()
    val file: Path = Path.of(path)
    if (Files.isDirectory(file)) throw DesktopAudioException(DesktopAudioError.FAILED)
    try {
        Files.deleteIfExists(file)
    } catch (error: IOException) {
        throw DesktopAudioException(DesktopAudioError.FAILED, error)
    }
    return try {
        sinkWriter(path, sampleRate, channelCount, bytesPerSecond)
    } catch (error: DesktopAudioException) {
        try {
            Files.deleteIfExists(file)
        } catch (suppressed: IOException) {
            error.addSuppressed(suppressed)
        }
        throw error
    }
}

private fun sinkWriter(path: String, sampleRate: Int, channelCount: Int, bytesPerSecond: Int): WinAacFile =
    Arena.ofConfined().use { arena ->
        val out: MemorySegment = arena.out()
        checkAac(MediaFoundation.sinkWriter.invokeWithArguments(arena.wide(path), NULL, NULL, out) as Int)
        val writer: MemorySegment = out.pointer()
        var target: MemorySegment = NULL
        var source: MemorySegment = NULL
        try {
            target = audioType(arena, AAC, sampleRate, channelCount)
            number(arena, target, BYTES_PER_SECOND, bytesPerSecond)
            val stream: MemorySegment = arena.allocate(INT)
            checkAac(comCall(writer, 3, target, stream))
            source = audioType(arena, PCM, sampleRate, channelCount)
            number(arena, source, BLOCK_ALIGNMENT, channelCount * 2)
            number(arena, source, BYTES_PER_SECOND, sampleRate * channelCount * 2)
            checkAac(comCall(writer, 4, stream.get(INT, 0), source, NULL))
            checkAac(comCall(writer, 5))
            SinkWriterFile(writer, stream.get(INT, 0), sampleRate, channelCount)
        } catch (error: DesktopAudioException) {
            release(writer)
            throw error
        } finally {
            release(target)
            release(source)
        }
    }

private fun audioType(arena: Arena, subtype: String, sampleRate: Int, channelCount: Int): MemorySegment {
    val out: MemorySegment = arena.out()
    check(MediaFoundation.mediaType.invokeWithArguments(out) as Int)
    val type: MemorySegment = out.pointer()
    check(comCall(type, 24, arena.guid(MAJOR_TYPE), arena.guid(AUDIO)))
    check(comCall(type, 24, arena.guid(SUBTYPE), arena.guid(subtype)))
    number(arena, type, BITS_PER_SAMPLE, 16)
    number(arena, type, SAMPLES_PER_SECOND, sampleRate)
    number(arena, type, CHANNELS, channelCount)
    return type
}

private fun number(arena: Arena, attributes: MemorySegment, key: String, value: Int) {
    check(comCall(attributes, 21, arena.guid(key), value))
}

private class SinkWriterFile(
    private val writer: MemorySegment,
    private val stream: Int,
    private val sampleRate: Int,
    private val channelCount: Int,
) : WinAacFile {
    private var written: Long = 0
    private var closed: Boolean = false

    override fun write(samples: FloatArray, offset: Int, frames: Int): Int = Arena.ofConfined().use { arena ->
        val bytes: Int = frames * channelCount * 2
        val out: MemorySegment = arena.out()
        var buffer: MemorySegment = NULL
        var sample: MemorySegment = NULL
        try {
            var result: Int = MediaFoundation.memoryBuffer.invokeWithArguments(bytes, out) as Int
            if (result < 0) return@use result
            buffer = out.pointer()
            val data: MemorySegment = arena.out()
            result = comCall(buffer, 3, data, NULL, NULL)
            if (result < 0) return@use result
            val pcm: MemorySegment = data.pointer().reinterpret(bytes.toLong())
            for (i in 0 until frames * channelCount) {
                val value: Int = (samples[offset + i] * 32_768f).roundToInt().coerceIn(-32_768, 32_767)
                pcm.set(ValueLayout.JAVA_SHORT_UNALIGNED, i * 2L, value.toShort())
            }
            comCall(buffer, 4)
            comCall(buffer, 6, bytes)
            result = MediaFoundation.sample.invokeWithArguments(out) as Int
            if (result < 0) return@use result
            sample = out.pointer()
            comCall(sample, 42, buffer)
            comCall(sample, 36, written * HNS_PER_SECOND / sampleRate)
            comCall(sample, 38, frames * HNS_PER_SECOND / sampleRate)
            written += frames
            comCall(writer, 6, stream, sample)
        } finally {
            release(sample)
            release(buffer)
        }
    }

    override fun close(): Int {
        if (closed) return 0
        closed = true
        // The MPEG-4 sink refuses to finalize a file without a sample, so one that got no sound gets one frame of
        // silence and is playable, as the empty file of another platform is.
        var result: Int = if (written == 0L) write(FloatArray(AAC_FRAME * channelCount), 0, AAC_FRAME) else 0
        if (result >= 0) result = comCall(writer, 11)
        release(writer)
        return result
    }
}
