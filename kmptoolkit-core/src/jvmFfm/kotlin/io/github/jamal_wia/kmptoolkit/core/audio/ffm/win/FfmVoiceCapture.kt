package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

private const val CLSID_VOICE_CAPTURE: String = "745057c7-f353-4f2d-a7ee-58434477730e"
private const val IID_MEDIA_OBJECT: String = "d8ad0f58-5494-4102-97c5-ec798e59bcf4"
private const val IID_PROPERTY_STORE: String = "886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"
private const val VOICE_PROPERTIES: String = "6f52c567-0360-4bd2-9617-ccbf1421c939"

// MFPKEY_WMAAECMA_* (wmcodecdsp.h).
private const val SYSTEM_MODE: Int = 2
private const val SOURCE_MODE: Int = 3
private const val DEVICE_INDEXES: Int = 4
private const val FEATURE_MODE: Int = 5
private const val NOISE_SUPPRESSION: Int = 8
private const val GAIN_CONTROL: Int = 9

private const val MODE_ECHO_CANCELLATION: Int = 0
private const val MODE_NOISE_AND_GAIN: Int = 5

private const val VOICE_POLL_MILLIS: Int = 10

private const val VT_I4: Short = 3
private const val VT_BOOL: Short = 11
private const val VARIANT_TRUE: Int = 0xFFFF

internal const val DEFAULT_DEVICE: Int = 0xFFFF

/** `WMAAECMA_E_NO_ACTIVE_RENDER_STREAM`: nothing plays on the output the echo canceller listens to. */
internal const val AEC_E_NO_ACTIVE_RENDER_STREAM: Int = 0x87CC000A.toInt()

/** `DMO_OUTPUT_DATA_BUFFERF_INCOMPLETE`: more output is waiting. */
private const val INCOMPLETE: Int = 0x01000000

/**
 * The Voice Capture DSP, a DMO in source mode: it opens the devices itself and gives 16-bit mono. [api] tells the
 * positions of the devices it counts in.
 */
internal class FfmVoiceCapture(private val api: FfmWasapiApi, private val com: ComThread) {

    fun present(): Boolean = try {
        Arena.ofConfined().use { release(Win32.create(it, CLSID_VOICE_CAPTURE, IID_MEDIA_OBJECT)) }
        true
    } catch (_: DesktopAudioException) {
        false
    }

    fun open(spec: WinClientSpec): WinCaptureClient {
        val source: WinSource.Endpoint = spec.source as WinSource.Endpoint
        val microphone: Int = api.endpointIds(input = true).indexOf(source.id)
        if (microphone < 0) throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        return create(spec, microphone, source.id)
    }

    /**
     * A DSP set up for the capture device at [microphone] ([DEFAULT_DEVICE] for the default one) and the default
     * output. It opens no device until it is started. With [microphoneId] the positions of the devices are looked up
     * again before every start, since they move when a device comes or goes.
     */
    fun create(spec: WinClientSpec, microphone: Int, microphoneId: String? = null): VoiceCaptureClient =
        Arena.ofConfined().use { arena ->
            val dmo: MemorySegment = Win32.create(arena, CLSID_VOICE_CAPTURE, IID_MEDIA_OBJECT)
            var store: MemorySegment = NULL
            try {
                val out: MemorySegment = arena.out()
                check(comCall(dmo, 0, arena.guid(IID_PROPERTY_STORE), out))
                store = out.pointer()
                configure(arena, store, microphone, spec)
                check(comCall(dmo, 9, 0, mediaType(arena, spec.sampleRate), 0))
                val applied: Map<DesktopVoiceFeature, Boolean> = readBack(arena, store, spec.voice)
                // The DSP keeps its property store for as long as it lives.
                VoiceCaptureClient(
                    FfmVoiceDmo(dmo, store, spec.sampleRate, com, ::selectDevices),
                    spec.sampleRate,
                    applied,
                    microphoneId?.let { VoiceDevices(it) { input -> com.run { api.endpointIds(input) } } },
                )
            } catch (error: DesktopAudioException) {
                release(store)
                release(dmo)
                throw error
            }
        }

    /** The speaker in the high half, the microphone in the low one; [DEFAULT_DEVICE] is the default. */
    private fun selectDevices(store: MemorySegment, speaker: Int, microphone: Int): Int =
        Arena.ofConfined().use { arena ->
            val variant: MemorySegment = arena.allocate(24, 8)
            variant.set(SHORT, 0, VT_I4)
            variant.set(INT, 8, (speaker shl 16) or microphone)
            comCall(store, 6, key(arena, DEVICE_INDEXES), variant)
        }

    private fun configure(arena: Arena, store: MemorySegment, microphone: Int, spec: WinClientSpec) {
        val echo: Boolean = DesktopVoiceFeature.ECHO_CANCELLATION in spec.voice
        set(arena, store, SOURCE_MODE, VT_BOOL, VARIANT_TRUE)
        set(arena, store, SYSTEM_MODE, VT_I4, if (echo) MODE_ECHO_CANCELLATION else MODE_NOISE_AND_GAIN)
        check(selectDevices(store, DEFAULT_DEVICE, microphone))
        set(arena, store, FEATURE_MODE, VT_BOOL, VARIANT_TRUE)
        val noise: Boolean = DesktopVoiceFeature.NOISE_SUPPRESSION in spec.voice
        set(arena, store, NOISE_SUPPRESSION, VT_I4, if (noise) 1 else 0)
        val gain: Boolean = DesktopVoiceFeature.GAIN_CONTROL in spec.voice
        set(arena, store, GAIN_CONTROL, VT_BOOL, if (gain) VARIANT_TRUE else 0)
    }

    private fun readBack(
        arena: Arena,
        store: MemorySegment,
        wanted: Set<DesktopVoiceFeature>,
    ): Map<DesktopVoiceFeature, Boolean> = buildMap {
        get(arena, store, SYSTEM_MODE)?.let { put(DesktopVoiceFeature.ECHO_CANCELLATION, it == MODE_ECHO_CANCELLATION) }
        get(arena, store, NOISE_SUPPRESSION)?.let { put(DesktopVoiceFeature.NOISE_SUPPRESSION, it != 0) }
        get(arena, store, GAIN_CONTROL)?.let { put(DesktopVoiceFeature.GAIN_CONTROL, it != 0) }
    }.filter { (feature, on) -> on || feature in wanted }

    private fun key(arena: Arena, id: Int): MemorySegment {
        val key: MemorySegment = arena.allocate(20, 4)
        MemorySegment.copy(arena.guid(VOICE_PROPERTIES), 0, key, 0, 16)
        key.set(INT, 16, id)
        return key
    }

    private fun set(arena: Arena, store: MemorySegment, id: Int, type: Short, value: Int) {
        val variant: MemorySegment = arena.allocate(24, 8)
        variant.set(SHORT, 0, type)
        if (type == VT_BOOL) variant.set(SHORT, 8, value.toShort()) else variant.set(INT, 8, value)
        check(comCall(store, 6, key(arena, id), variant))
    }

    private fun get(arena: Arena, store: MemorySegment, id: Int): Int? {
        val variant: MemorySegment = arena.allocate(24, 8)
        if (comCall(store, 5, key(arena, id), variant) < 0) return null
        return when (variant.get(SHORT, 0)) {
            VT_BOOL -> variant.get(SHORT, 8).toInt()
            VT_I4 -> variant.get(INT, 8)
            else -> null
        }
    }

    /** A `DMO_MEDIA_TYPE` for 16-bit mono PCM. */
    private fun mediaType(arena: Arena, sampleRate: Int): MemorySegment {
        val wave: MemorySegment = arena.allocate(18, 8)
        wave.set(ValueLayout.JAVA_SHORT_UNALIGNED, 0, 1)
        wave.set(ValueLayout.JAVA_SHORT_UNALIGNED, 2, 1)
        wave.set(ValueLayout.JAVA_INT_UNALIGNED, 4, sampleRate)
        wave.set(ValueLayout.JAVA_INT_UNALIGNED, 8, sampleRate * 2)
        wave.set(ValueLayout.JAVA_SHORT_UNALIGNED, 12, 2)
        wave.set(ValueLayout.JAVA_SHORT_UNALIGNED, 14, 16)
        val type: MemorySegment = arena.allocate(88, 8)
        MemorySegment.copy(arena.guid("73647561-0000-0010-8000-00AA00389B71"), 0, type, 0, 16) // audio
        MemorySegment.copy(arena.guid("00000001-0000-0010-8000-00AA00389B71"), 0, type, 16, 16) // PCM
        type.set(INT, 32, 1) // fixed size samples
        type.set(INT, 40, 2) // sample size
        MemorySegment.copy(arena.guid("05589f81-c356-11ce-bf01-00aa0055595a"), 0, type, 44, 16) // WaveFormatEx
        type.set(INT, 72, 18)
        type.set(PTR, 80, wave)
        return type
    }
}

private const val IID_UNKNOWN: String = "00000000-0000-0000-C000-000000000046"
private const val IID_MEDIA_BUFFER: String = "59eff8b9-938c-4a26-82f2-95cb84cdc837"

/** The one output buffer the DSP writes to: an `IMediaBuffer` of this process. */
internal class MediaBuffer(private val arena: Arena, capacity: Int) {
    val data: MemorySegment = arena.allocate(capacity.toLong(), 8)
    private val capacityBytes: Int = capacity
    private val accepted: List<ByteArray> =
        listOf(IID_UNKNOWN, IID_MEDIA_BUFFER).map { arena.guid(it).toArray(ValueLayout.JAVA_BYTE) }

    // Written by the DSP inside ProcessOutput, read by the same thread after it.
    var length: Int = 0

    val pointer: MemorySegment

    init {
        val int: Class<*> = Int::class.javaPrimitiveType!!
        val segment: Class<*> = MemorySegment::class.java
        val functions: List<MemorySegment> = listOf(
            stub("query", MethodType.methodType(int, segment, segment, segment), FunctionDescriptor.of(INT, PTR, PTR, PTR)),
            stub("count", MethodType.methodType(int, segment), FunctionDescriptor.of(INT, PTR)),
            stub("count", MethodType.methodType(int, segment), FunctionDescriptor.of(INT, PTR)),
            stub("setLength", MethodType.methodType(int, segment, int), FunctionDescriptor.of(INT, PTR, INT)),
            stub("maxLength", MethodType.methodType(int, segment, segment), FunctionDescriptor.of(INT, PTR, PTR)),
            stub(
                "bufferAndLength",
                MethodType.methodType(int, segment, segment, segment),
                FunctionDescriptor.of(INT, PTR, PTR, PTR),
            ),
        )
        val table: MemorySegment = arena.allocate(PTR, functions.size.toLong())
        functions.forEachIndexed { i, function -> table.setAtIndex(PTR, i.toLong(), function) }
        pointer = arena.allocate(PTR)
        pointer.set(PTR, 0, table)
    }

    private fun stub(name: String, type: MethodType, descriptor: FunctionDescriptor): MemorySegment =
        LINKER.upcallStub(
            MethodHandles.lookup().findVirtual(MediaBuffer::class.java, name, type).bindTo(this),
            descriptor,
            arena,
        )

    // An exception that leaves an upcall ends the process.
    @Suppress("unused")
    fun query(self: MemorySegment, id: MemorySegment, out: MemorySegment): Int = try {
        val asked: ByteArray = id.reinterpret(16).toArray(ValueLayout.JAVA_BYTE)
        val known: Boolean = accepted.any { it.contentEquals(asked) }
        out.reinterpret(PTR.byteSize()).set(PTR, 0, if (known) self else NULL)
        if (known) 0 else E_NOINTERFACE
    } catch (_: Throwable) {
        E_NOINTERFACE
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    fun count(self: MemorySegment): Int = 1

    @Suppress("unused", "UNUSED_PARAMETER")
    fun setLength(self: MemorySegment, value: Int): Int {
        length = value.coerceIn(0, capacityBytes)
        return 0
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    fun maxLength(self: MemorySegment, out: MemorySegment): Int = try {
        out.reinterpret(4).set(INT, 0, capacityBytes)
        0
    } catch (_: Throwable) {
        E_NOINTERFACE
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    fun bufferAndLength(self: MemorySegment, buffer: MemorySegment, size: MemorySegment): Int = try {
        if (buffer != NULL) buffer.reinterpret(PTR.byteSize()).set(PTR, 0, data)
        if (size != NULL) size.reinterpret(4).set(INT, 0, length)
        0
    } catch (_: Throwable) {
        E_NOINTERFACE
    }
}

/** What one `ProcessOutput` gave: its `HRESULT`, the frames it wrote and whether more are waiting. */
internal class VoiceOutput(val result: Int, val frames: Int = 0, val more: Boolean = false)

/** The microphone of a voice capture, and the active endpoints of a direction in the order the DSP counts in. */
internal class VoiceDevices(val microphone: String, val endpoints: (input: Boolean) -> List<String>)

/** The calls on a set-up voice capture DSP. */
internal interface VoiceDmo {
    /** The devices, by position among the active ones; only while the streaming resources are free. */
    fun select(speaker: Int, microphone: Int): Int

    /** `AllocateStreamingResources`: the DSP opens its devices and captures from here. */
    fun allocate(): Int

    /** `FreeStreamingResources`: the devices are let go of. */
    fun free()

    /** `ProcessOutput`, with what it gave converted into [floats]. */
    fun process(floats: MemorySegment): VoiceOutput

    fun dispose()
}

private class FfmVoiceDmo(
    private val dmo: MemorySegment,
    private val store: MemorySegment,
    sampleRate: Int,
    private val com: ComThread,
    private val selectDevices: (store: MemorySegment, speaker: Int, microphone: Int) -> Int,
) : VoiceDmo {
    private val arena: Arena = Arena.ofShared()
    private val buffer = MediaBuffer(arena, sampleRate * 2) // one second
    private val output: MemorySegment = arena.allocate(32, 8)
    private val status: MemorySegment = arena.allocate(INT)

    // The DSP opens its devices here, so this must not run in a single-threaded apartment either.
    override fun allocate(): Int = com.run { comCall(dmo, 18) }

    override fun free() {
        com.run { comCall(dmo, 19) }
    }

    override fun select(speaker: Int, microphone: Int): Int = com.run { selectDevices(store, speaker, microphone) }

    override fun process(floats: MemorySegment): VoiceOutput {
        buffer.length = 0
        output.fill(0)
        output.set(PTR, 0, buffer.pointer)
        val result: Int = comCall(dmo, 22, 0, 1, output, status)
        if (result < 0) return VoiceOutput(result)
        val frames: Int = buffer.length / 2
        for (i in 0 until frames) {
            val value: Short = buffer.data.getAtIndex(ValueLayout.JAVA_SHORT, i.toLong())
            floats.setAtIndex(ValueLayout.JAVA_FLOAT, i.toLong(), value / 32_768f)
        }
        return VoiceOutput(result, frames, output.get(INT, 8) and INCOMPLETE != 0)
    }

    override fun dispose() {
        release(store)
        release(dmo)
        arena.close()
    }
}

/**
 * The capture client over a [VoiceDmo]. The DSP holds the microphone only from [start] to [stop]. It gives no capture
 * time that is known to be in the `System.nanoTime` domain and no count of lost frames, so neither is reported.
 */
internal class VoiceCaptureClient(
    private val dmo: VoiceDmo,
    override val sampleRate: Int,
    private val applied: Map<DesktopVoiceFeature, Boolean>,
    private val devices: VoiceDevices? = null,
) : WinCaptureClient {
    /** The output the echo canceller listens to, the one the silent playback runs on. */
    private var reference: String? = null
    override val channelCount: Int = 1

    // The DSP has no event of its own and the canceller's queue has to be drained often.
    override val pollMillis: Int = VOICE_POLL_MILLIS

    private val arena: Arena = Arena.ofShared()
    private val floats: MemorySegment = arena.allocate(sampleRate.toLong() * Float.SIZE_BYTES, 4)
    private var allocated: Boolean = false

    override fun applied(): Map<DesktopVoiceFeature, Boolean> = applied

    override fun listenTo(outputId: String?) {
        reference = outputId
    }

    override fun start() {
        if (allocated) return
        devices?.let(::select)
        check(dmo.allocate(), opening = false)
        allocated = true
    }

    // The default speaker is left to the DSP only where there is no output to name: it may take another one than the
    // silent playback does.
    private fun select(devices: VoiceDevices) {
        val microphone: Int = devices.endpoints(true).indexOf(devices.microphone)
        if (microphone < 0) throw DesktopAudioException(DesktopAudioError.DEVICE_LOST)
        val speaker: Int = reference?.let { devices.endpoints(false).indexOf(it) }?.takeIf { it >= 0 } ?: DEFAULT_DEVICE
        check(dmo.select(speaker, microphone), opening = false)
    }

    override fun stop() {
        if (!allocated) return
        allocated = false
        dmo.free()
    }

    override fun read(packets: WinPackets) {
        do {
            val output: VoiceOutput = dmo.process(floats)
            // The canceller has nothing to listen to right now: no sound this round. If that lasts, the stall watch
            // ends the capture like any other that delivers nothing.
            if (output.result == AEC_E_NO_ACTIVE_RENDER_STREAM) return
            check(output.result, opening = false)
            var more: Boolean = output.more
            if (output.frames > 0) {
                more = packets.packet(floats, output.frames, null, null, false) && more
            }
        } while (more)
    }

    override fun dispose() {
        stop()
        dmo.dispose()
        arena.close()
    }
}
