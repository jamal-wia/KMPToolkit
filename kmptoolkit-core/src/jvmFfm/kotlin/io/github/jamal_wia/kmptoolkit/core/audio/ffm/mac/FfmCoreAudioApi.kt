package io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_FLOAT
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private const val SYSTEM_OBJECT: Int = 1
private const val UTF8: Int = 0x08000100
private const val NUMBER_SINT32: Int = 3

/** The UID of the aggregate a tap runs on starts with this. */
private const val TAP_UID_PREFIX: String = "io.github.jamal-wia.kmptoolkit.tap."

/** The unit hands over or takes at most this many frames in one IO cycle. */
internal const val MAX_FRAMES_PER_SLICE: Int = 8192

/** `OSType` of four characters. */
internal fun fourCc(code: String): Int = code.fold(0) { value, character -> (value shl 8) or character.code }

/** What the transport and the data source say a device is. */
internal fun deviceKind(transport: Int, dataSource: Int): DesktopDeviceKind = when (transport) {
    fourCc("bltn") -> when (dataSource) {
        // The headphone jack of a built-in device, with or without a microphone.
        fourCc("emic"), fourCc("hdpn") -> DesktopDeviceKind.WIRED
        fourCc("line") -> DesktopDeviceKind.LINE_IN
        else -> DesktopDeviceKind.BUILT_IN
    }
    fourCc("usb ") -> DesktopDeviceKind.USB
    fourCc("blue"), fourCc("blea") -> DesktopDeviceKind.BLUETOOTH
    fourCc("virt"), fourCc("grup") -> DesktopDeviceKind.VIRTUAL
    else -> DesktopDeviceKind.UNKNOWN
}

private const val HOST_CLOCK_TOLERANCE_NANOS: Long = 2_000_000_000L

/**
 * [hostNanos] when it is on the clock of [nowNanos], else [NO_HOST_TIME]: a translated JVM may read another timebase
 * than the one the system counts its host time in.
 */
internal fun trustedHostTime(hostNanos: Long, nowNanos: Long): Long =
    if (hostNanos - nowNanos in -HOST_CLOCK_TOLERANCE_NANOS..HOST_CLOCK_TOLERANCE_NANOS) hostNanos else NO_HOST_TIME

/** Whether the bundle at [path] is an application that does not say what it uses. */
internal fun isApplicationWithout(path: String, described: Boolean): Boolean =
    !described && path.trimEnd('/').endsWith(".app")

/** Latency in frames of a device that runs at [deviceRate], counted at the [rate] of a stream. */
internal fun atRate(frames: Long, rate: Int, deviceRate: Int): Long =
    if (deviceRate > 0) frames * rate / deviceRate else frames

/**
 * The devices to set on a unit, as element to device. The voice-processing unit runs both of its elements: the input
 * device belongs on element 1 and the output, which is what it cancels, on element 0.
 */
internal fun currentDevices(spec: MacUnitSpec): List<Pair<Int, Int>> = when {
    spec.voice.isEmpty() -> listOf(0 to spec.device)
    spec.echoDevice == 0 -> listOf(1 to spec.device)
    else -> listOf(1 to spec.device, 0 to spec.echoDevice)
}

/** [CoreAudioApi] over `java.lang.foreign`: CoreAudio, AudioToolbox, CoreFoundation and the Objective-C runtime. */
internal class FfmCoreAudioApi : CoreAudioApi {

    private val coreAudio = MacLibrary("/System/Library/Frameworks/CoreAudio.framework/CoreAudio")
    private val toolbox = MacLibrary("/System/Library/Frameworks/AudioToolbox.framework/AudioToolbox")
    private val cf = MacLibrary("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")

    // HAL
    private val propertySize = coreAudio.call("AudioObjectGetPropertyDataSize", JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
    private val propertyData = coreAudio.call("AudioObjectGetPropertyData", JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val setData = coreAudio.call("AudioObjectSetPropertyData", JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)
    private val createIoProc = coreAudio.call("AudioDeviceCreateIOProcID", JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val destroyIoProc = coreAudio.call("AudioDeviceDestroyIOProcID", JAVA_INT, JAVA_INT, ADDRESS)
    private val startDevice = coreAudio.call("AudioDeviceStart", JAVA_INT, JAVA_INT, ADDRESS)
    private val stopDevice = coreAudio.call("AudioDeviceStop", JAVA_INT, JAVA_INT, ADDRESS)

    // Units
    private val findComponent = toolbox.call("AudioComponentFindNext", ADDRESS, ADDRESS, ADDRESS)
    private val newInstance = toolbox.call("AudioComponentInstanceNew", JAVA_INT, ADDRESS, ADDRESS)
    private val disposeInstance = toolbox.call("AudioComponentInstanceDispose", JAVA_INT, ADDRESS)
    private val setUnit = toolbox.call("AudioUnitSetProperty", JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT)
    private val getUnit = toolbox.call("AudioUnitGetProperty", JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS)
    private val initializeUnit = toolbox.call("AudioUnitInitialize", JAVA_INT, ADDRESS)
    private val uninitializeUnit = toolbox.call("AudioUnitUninitialize", JAVA_INT, ADDRESS)
    private val startUnit = toolbox.call("AudioOutputUnitStart", JAVA_INT, ADDRESS)
    private val stopUnit = toolbox.call("AudioOutputUnitStop", JAVA_INT, ADDRESS)
    private val renderUnit = toolbox.call("AudioUnitRender", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS)

    // Converters
    private val newConverter = toolbox.call("AudioConverterNew", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val fillConverter = toolbox.call("AudioConverterFillComplexBuffer", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    private val resetConverter = toolbox.call("AudioConverterReset", JAVA_INT, ADDRESS)
    private val disposeConverter = toolbox.call("AudioConverterDispose", JAVA_INT, ADDRESS)

    // Files
    private val createFile = toolbox.call("ExtAudioFileCreateWithURL", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS)
    private val setFile = toolbox.call("ExtAudioFileSetProperty", JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS)
    private val getFile = toolbox.call("ExtAudioFileGetProperty", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
    private val writeFile = toolbox.call("ExtAudioFileWrite", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)
    private val disposeFile = toolbox.call("ExtAudioFileDispose", JAVA_INT, ADDRESS)
    private val setConverter = toolbox.call("AudioConverterSetProperty", JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS)

    // CoreFoundation
    private val release = cf.run("CFRelease", ADDRESS)
    private val createString = cf.call("CFStringCreateWithCString", ADDRESS, ADDRESS, ADDRESS, JAVA_INT)
    private val readString = cf.call("CFStringGetCString", JAVA_BYTE, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT)
    private val createNumber = cf.call("CFNumberCreate", ADDRESS, ADDRESS, JAVA_LONG, ADDRESS)
    private val createArray = cf.call("CFArrayCreate", ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS)
    private val createDictionary = cf.call("CFDictionaryCreate", ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS)
    private val dictionaryValue = cf.call("CFDictionaryGetValue", ADDRESS, ADDRESS, ADDRESS)
    private val typeId = cf.call("CFGetTypeID", JAVA_LONG, ADDRESS)
    private val numberTypeId = cf.call("CFNumberGetTypeID", JAVA_LONG)
    private val numberValue = cf.call("CFNumberGetValue", JAVA_BYTE, ADDRESS, JAVA_LONG, ADDRESS)
    private val createUrl = cf.call("CFURLCreateFromFileSystemRepresentation", ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_BYTE)

    private val mainBundle = cf.call("CFBundleGetMainBundle", ADDRESS)
    private val bundleUrl = cf.call("CFBundleCopyBundleURL", ADDRESS, ADDRESS)
    private val urlPath = cf.call("CFURLGetFileSystemRepresentation", JAVA_BYTE, ADDRESS, JAVA_BYTE, ADDRESS, JAVA_LONG)
    private val bundleValue = cf.call("CFBundleGetValueForInfoDictionaryKey", ADDRESS, ADDRESS, ADDRESS)

    private val objc: MacObjectiveC by lazy { MacObjectiveC() }

    /** Host ticks to nanoseconds, the clock of `System.nanoTime` on macOS. */
    private val timebase: Pair<Long, Long> = Arena.ofConfined().use { arena ->
        val info: MemorySegment = arena.allocate(8L, 4L)
        MacLibrary("/usr/lib/libSystem.B.dylib").call("mach_timebase_info", JAVA_INT, ADDRESS).invokeWithArguments(info)
        info.get(JAVA_INT, 0).toLong() to info.get(JAVA_INT, 4).toLong()
    }

    // region HAL properties

    private fun address(arena: Arena, selector: String, scope: String): MemorySegment =
        arena.allocate(12L, 4L).also {
            it.set(JAVA_INT, 0, fourCc(selector))
            it.set(JAVA_INT, 4, fourCc(scope))
            it.set(JAVA_INT, 8, 0)
        }

    /** The bytes of a property, `null` when the object does not answer it. */
    private fun property(
        arena: Arena,
        target: Int,
        selector: String,
        scope: String = "glob",
        qualifier: MemorySegment = MemorySegment.NULL,
    ): MemorySegment? {
        val address: MemorySegment = address(arena, selector, scope)
        val qualifierSize: Int = qualifier.byteSize().toInt()
        val size: MemorySegment = arena.allocate(JAVA_INT)
        if (propertySize.invokeWithArguments(target, address, qualifierSize, qualifier, size) as Int != 0) return null
        val bytes: Int = size.get(JAVA_INT, 0)
        if (bytes <= 0) return null
        val data: MemorySegment = arena.allocate(bytes.toLong(), 8L)
        if (propertyData.invokeWithArguments(target, address, qualifierSize, qualifier, size, data) as Int != 0) {
            return null
        }
        return data.asSlice(0, size.get(JAVA_INT, 0).toLong())
    }

    private fun intProperty(target: Int, selector: String, scope: String = "glob"): Int? = Arena.ofConfined().use {
        property(it, target, selector, scope)?.takeIf { data -> data.byteSize() >= 4 }?.get(JAVA_INT, 0)
    }

    private fun stringProperty(target: Int, selector: String): String? = Arena.ofConfined().use { arena ->
        val data: MemorySegment = property(arena, target, selector) ?: return null
        val string: MemorySegment = data.get(ADDRESS, 0)
        if (string == MemorySegment.NULL) return null
        try {
            text(arena, string)
        } finally {
            release.invokeWithArguments(string)
        }
    }

    private fun text(arena: Arena, string: MemorySegment): String? {
        val buffer: MemorySegment = arena.allocate(1024L)
        val read: Byte = readString.invokeWithArguments(string, buffer, buffer.byteSize(), UTF8) as Byte
        return if (read.toInt() == 0) null else buffer.getString(0)
    }

    /** Input streams of a device, one buffer each in its IO cycles; `null` when it does not tell. */
    private fun inputStreams(handle: Int): Int? = Arena.ofConfined().use { arena ->
        property(arena, handle, "slay", "inpt")?.get(JAVA_INT, 0)
    }

    /** Channels of all streams of one direction: the `AudioBufferList` of the stream configuration. */
    private fun channels(handle: Int, scope: String): Int = Arena.ofConfined().use { arena ->
        val list: MemorySegment = property(arena, handle, "slay", scope) ?: return 0
        (0 until list.get(JAVA_INT, 0)).sumOf { list.get(JAVA_INT, 8L + it * 16L) }
    }

    override fun deviceHandles(): List<Int> = Arena.ofConfined().use { arena ->
        property(arena, SYSTEM_OBJECT, "dev#")?.toArray(JAVA_INT)?.toList().orEmpty()
    }

    override fun describe(handle: Int): MacDevice? {
        val id: String = stringProperty(handle, "uid ") ?: return null
        val inputs: Int = channels(handle, "inpt")
        val outputs: Int = channels(handle, "outp")
        if (inputs == 0 && outputs == 0) return null
        val direction: String = if (inputs > 0) "inpt" else "outp"
        val rate: Int = nominalRate(handle)
        val rates: List<Int> = Arena.ofConfined().use { arena ->
            val ranges: MemorySegment? = property(arena, handle, "nsr#")
            // AudioValueRange pairs; a range is told by both ends.
            ranges?.toArray(JAVA_DOUBLE)?.map { it.toInt() }?.distinct()?.sorted().orEmpty()
        }
        val transport: Int = intProperty(handle, "tran") ?: 0
        val hidden: Boolean =
            id.startsWith(TAP_UID_PREFIX) || transport == fourCc("grup") && isPrivateAggregate(handle)
        val device = DesktopDevice(
            id = id,
            name = stringProperty(handle, "lnam") ?: id,
            isInput = inputs > 0,
            isOutput = outputs > 0,
            kind = deviceKind(transport, intProperty(handle, "ssrc", direction) ?: 0),
            isDefaultInput = handle == defaultDevice(input = true),
            isDefaultOutput = handle == defaultDevice(input = false),
            sampleRates = rates,
            maxChannelCount = maxOf(inputs, outputs),
        )
        return MacDevice(handle, device, rate, inputs, hidden)
    }

    /** What the composition of an aggregate device says under `private`. */
    internal fun isPrivateAggregate(handle: Int): Boolean = Arena.ofConfined().use { arena ->
        val data: MemorySegment = property(arena, handle, "acom") ?: return false
        val composition: MemorySegment = data.get(ADDRESS, 0)
        if (composition == MemorySegment.NULL) return false
        try {
            val value: MemorySegment = withString("private") {
                dictionaryValue.invokeWithArguments(composition, it) as MemorySegment
            }
            if (value == MemorySegment.NULL) return false
            if (typeId.invokeWithArguments(value) as Long != numberTypeId.invokeWithArguments() as Long) return false
            val number: MemorySegment = arena.allocate(JAVA_INT)
            numberValue.invokeWithArguments(value, NUMBER_SINT32.toLong(), number)
            number.get(JAVA_INT, 0) != 0
        } finally {
            // The caller of a composition releases it.
            release.invokeWithArguments(composition)
        }
    }

    override fun defaultDevice(input: Boolean): Int = intProperty(SYSTEM_OBJECT, if (input) "dIn " else "dOut") ?: 0

    override fun isAlive(handle: Int): Boolean = intProperty(handle, "livn") == 1

    /** Device latency, safety offset, IO buffer and stream latency, in frames at [rate]. */
    private fun latency(device: Int, input: Boolean, rate: Int): Long {
        val scope: String = if (input) "inpt" else "outp"
        val ofDevice: Long = listOf("ltnc", "saft", "fsiz").sumOf { (intProperty(device, it, scope) ?: 0).toLong() }
        val stream: Int? = streams(device, scope).firstOrNull()
        val ofStream: Long = (stream?.let { intProperty(it, "ltnc") } ?: 0).toLong()
        return atRate(ofDevice + ofStream, rate, nominalRate(device))
    }

    private fun ioFrames(device: Int, input: Boolean, rate: Int): Int {
        val frames: Long = (intProperty(device, "fsiz", if (input) "inpt" else "outp") ?: 0).toLong()
        return atRate(frames, rate, nominalRate(device)).toInt().coerceAtMost(MAX_FRAMES_PER_SLICE)
    }

    private fun streams(device: Int, scope: String): List<Int> = Arena.ofConfined().use { arena ->
        property(arena, device, "stm#", scope)?.toArray(JAVA_INT)?.toList().orEmpty()
    }

    private fun nominalRate(device: Int): Int = Arena.ofConfined().use {
        property(it, device, "nsrt")?.get(JAVA_DOUBLE, 0)?.toInt() ?: 0
    }

    // endregion

    private fun failed(status: Int): Nothing {
        val error: DesktopAudioError = when (status) {
            // kAudioFormatUnsupportedDataFormatError and kAudioUnitErr_FormatNotSupported.
            fourCc("fmt?"), -10868 -> DesktopAudioError.UNSUPPORTED_FORMAT
            // kAudioDevicePermissionsError: another process holds the device.
            fourCc("!hog") -> DesktopAudioError.BUSY
            fourCc("!dev") -> DesktopAudioError.DEVICE_NOT_FOUND
            else -> DesktopAudioError.FAILED
        }
        throw DesktopAudioException(error, platformCode = status.toLong())
    }

    // Callers only handle DesktopAudioException; a failed lookup or a bad handle must not slip past them.
    private fun asDesktopFailure(error: Throwable): Throwable =
        if (error is Exception && error !is DesktopAudioException) {
            DesktopAudioException(DesktopAudioError.FAILED, error)
        } else {
            error
        }

    private fun checked(status: Any?) {
        if (status as Int != 0) failed(status)
    }

    /** An interleaved 32-bit float `AudioStreamBasicDescription`. */
    private fun floatFormat(arena: Arena, sampleRate: Int, channelCount: Int): MemorySegment =
        arena.allocate(40L, 8L).also {
            it.set(JAVA_DOUBLE, 0, sampleRate.toDouble())
            it.set(JAVA_INT, 8, fourCc("lpcm"))
            it.set(JAVA_INT, 12, 1 or 8) // float, packed
            it.set(JAVA_INT, 16, 4 * channelCount)
            it.set(JAVA_INT, 20, 1)
            it.set(JAVA_INT, 24, 4 * channelCount)
            it.set(JAVA_INT, 28, channelCount)
            it.set(JAVA_INT, 32, 32)
        }

    private fun hostNanos(timestamp: MemorySegment): Long {
        if (timestamp == MemorySegment.NULL) return NO_HOST_TIME
        val stamp: MemorySegment = timestamp.reinterpret(64L)
        // kAudioTimeStampHostTimeValid
        if (stamp.get(JAVA_INT, 56) and 2 == 0) return NO_HOST_TIME
        return trustedHostTime(stamp.get(JAVA_LONG, 8) * timebase.first / timebase.second, System.nanoTime())
    }

    override fun openUnit(spec: MacUnitSpec, io: MacIo): MacUnit {
        val arena: Arena = Arena.ofShared()
        var instance: MemorySegment = MemorySegment.NULL
        try {
            val voice: Boolean = spec.voice.isNotEmpty()
            val description: MemorySegment = arena.allocate(20L, 4L)
            description.set(JAVA_INT, 0, fourCc("auou"))
            description.set(JAVA_INT, 4, fourCc(if (voice) "vpio" else "ahal"))
            description.set(JAVA_INT, 8, fourCc("appl"))
            val component = findComponent.invokeWithArguments(MemorySegment.NULL, description) as MemorySegment
            if (component == MemorySegment.NULL) throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_RUNTIME)
            val holder: MemorySegment = arena.allocate(ADDRESS)
            checked(newInstance.invokeWithArguments(component, holder))
            instance = holder.get(ADDRESS, 0)
            val unit = Unit(arena, instance, spec, io)
            unit.configure()
            return unit
        } catch (error: Throwable) {
            if (instance != MemorySegment.NULL) disposeInstance.invokeWithArguments(instance)
            arena.close()
            throw asDesktopFailure(error)
        }
    }

    /** A HAL output unit, or the voice-processing unit: element 0 is the output, element 1 the input. */
    private inner class Unit(
        private val arena: Arena,
        private val instance: MemorySegment,
        private val spec: MacUnitSpec,
        private val io: MacIo,
    ) : MacUnit {
        override val sampleRate: Int = spec.sampleRate
        override val channelCount: Int = spec.channelCount
        override val latencyFrames: Long = latency(spec.device, spec.input, spec.sampleRate)
        override val ioFrames: Int = ioFrames(spec.device, spec.input, spec.sampleRate)

        private val voice: Boolean = spec.voice.isNotEmpty()

        override val echoDevice: Int = spec.echoDevice
        private val echoRate: Int = spec.echo?.sampleRate ?: sampleRate
        override val echoLatencyFrames: Long =
            if (voice && spec.echoDevice != 0) latency(spec.echoDevice, input = false, echoRate) else 0L
        override val echoIoFrames: Int =
            if (voice && spec.echoDevice != 0) ioFrames(spec.echoDevice, input = false, echoRate) else 0

        /** What fills the output element: the playback of a voice unit's [MacEcho], or the stream itself. */
        private val rendering: MacIo = spec.echo?.io ?: io

        // Preallocated: the input procedure renders into them.
        private val samples: MemorySegment = arena.allocate(MAX_FRAMES_PER_SLICE * channelCount * 4L, 16L)
        private val buffers: MemorySegment = arena.allocate(24L, 8L)

        private fun set(property: Int, scope: Int, element: Int, data: MemorySegment) {
            checked(setUnit.invokeWithArguments(instance, property, scope, element, data, data.byteSize().toInt()))
        }

        private fun set(property: Int, scope: Int, element: Int, value: Int) {
            set(property, scope, element, arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, value) })
        }

        /** Sets a global property the unit may refuse, on an older system for one. */
        private fun offer(property: Int, data: MemorySegment) {
            setUnit.invokeWithArguments(instance, property, SCOPE_GLOBAL, 0, data, data.byteSize().toInt())
        }

        private fun get(property: Int): Int? {
            val data: MemorySegment = arena.allocate(JAVA_INT)
            val size: MemorySegment = arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, 4) }
            val status = getUnit.invokeWithArguments(instance, property, SCOPE_GLOBAL, 0, data, size) as Int
            return if (status == 0) data.get(JAVA_INT, 0) else null
        }

        private fun callback(method: String): MemorySegment {
            val stub: MemorySegment = upcall(
                arena, this, Unit::class.java, method,
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
            )
            return arena.allocate(16L, 8L).also { it.set(ADDRESS, 0, stub) }
        }

        fun configure() {
            val format: MemorySegment = floatFormat(arena, sampleRate, channelCount)
            // The voice unit always runs both elements and takes no EnableIO.
            if (!voice) {
                set(PROPERTY_ENABLE_IO, SCOPE_INPUT, 1, if (spec.input) 1 else 0)
                set(PROPERTY_ENABLE_IO, SCOPE_OUTPUT, 0, if (spec.input) 0 else 1)
            }
            for ((element: Int, device: Int) in currentDevices(spec)) {
                set(PROPERTY_CURRENT_DEVICE, SCOPE_GLOBAL, element, device)
            }
            set(PROPERTY_MAXIMUM_FRAMES, SCOPE_GLOBAL, 0, MAX_FRAMES_PER_SLICE)
            if (spec.input) {
                set(PROPERTY_STREAM_FORMAT, SCOPE_OUTPUT, 1, format)
                set(PROPERTY_INPUT_CALLBACK, SCOPE_GLOBAL, 0, callback("onInput"))
                if (voice) {
                    // The output element plays the echo reference, or silence.
                    val echo: MacEcho? = spec.echo
                    val played: MemorySegment =
                        if (echo == null) format else floatFormat(arena, echo.sampleRate, echo.channelCount)
                    set(PROPERTY_STREAM_FORMAT, SCOPE_INPUT, 0, played)
                    set(PROPERTY_RENDER_CALLBACK, SCOPE_INPUT, 0, callback(if (echo == null) "onSilence" else "onRender"))
                    val gain: Int = if (DesktopVoiceFeature.GAIN_CONTROL in spec.voice) 1 else 0
                    // Best effort, like the ducking below: applied() reads back what the unit really does.
                    offer(PROPERTY_VOICE_GAIN, arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, gain) })
                    // From macOS 14 the unit lowers other applications' sound unless told the minimum:
                    // { mEnableAdvancedDucking = false, mDuckingLevel = kAUVoiceIOOtherAudioDuckingLevelMin }.
                    offer(
                        PROPERTY_VOICE_DUCKING,
                        arena.allocate(8L, 4L).also { it.set(JAVA_INT, 4, DUCKING_LEVEL_MIN) },
                    )
                }
            } else {
                set(PROPERTY_STREAM_FORMAT, SCOPE_INPUT, 0, format)
                set(PROPERTY_RENDER_CALLBACK, SCOPE_INPUT, 0, callback("onRender"))
            }
            checked(initializeUnit.invokeWithArguments(instance))
        }

        /** `AURenderCallback` of the input: the sound has to be pulled out of the unit. */
        @Suppress("unused", "UNUSED_PARAMETER")
        fun onInput(client: MemorySegment, flags: MemorySegment, time: MemorySegment, bus: Int, frames: Int, data: MemorySegment): Int =
            guarded {
                if (frames > MAX_FRAMES_PER_SLICE) {
                    io.lost(frames)
                    return@guarded
                }
                buffers.set(JAVA_INT, 0, 1)
                buffers.set(JAVA_INT, 8, channelCount)
                buffers.set(JAVA_INT, 12, frames * channelCount * 4)
                buffers.set(ADDRESS, 16, samples)
                val status = renderUnit.invokeExact(instance, flags, time, 1, frames, buffers) as Int
                if (status == 0) io.process(samples, frames, hostNanos(time)) else io.refused(frames)
            }

        @Suppress("unused", "UNUSED_PARAMETER")
        fun onRender(client: MemorySegment, flags: MemorySegment, time: MemorySegment, bus: Int, frames: Int, data: MemorySegment): Int =
            guarded(onFailure = { silence(data) }) {
                val list: MemorySegment = data.reinterpret(24L)
                rendering.process(list.get(ADDRESS, 16).reinterpret(list.get(JAVA_INT, 12).toLong()), frames, hostNanos(time))
            }

        @Suppress("unused", "UNUSED_PARAMETER")
        fun onSilence(client: MemorySegment, flags: MemorySegment, time: MemorySegment, bus: Int, frames: Int, data: MemorySegment): Int =
            guarded { silence(data) }

        /** Fills the one buffer of an output `AudioBufferList` with silence. */
        private fun silence(data: MemorySegment) {
            val list: MemorySegment = data.reinterpret(24L)
            list.get(ADDRESS, 16).reinterpret(list.get(JAVA_INT, 12).toLong()).fill(0)
        }

        override fun start(): Int = startUnit.invokeWithArguments(instance) as Int

        override fun stop() {
            stopUnit.invokeWithArguments(instance)
        }

        override fun dispose() {
            stopUnit.invokeWithArguments(instance)
            uninitializeUnit.invokeWithArguments(instance)
            disposeInstance.invokeWithArguments(instance)
            arena.close()
        }

        override fun applied(): Map<DesktopVoiceFeature, Boolean> {
            if (!voice) return emptyMap()
            val result: MutableMap<DesktopVoiceFeature, Boolean> = mutableMapOf()
            get(PROPERTY_VOICE_BYPASS)?.let {
                result[DesktopVoiceFeature.ECHO_CANCELLATION] = it == 0
                result[DesktopVoiceFeature.NOISE_SUPPRESSION] = it == 0
            }
            get(PROPERTY_VOICE_GAIN)?.let { result[DesktopVoiceFeature.GAIN_CONTROL] = it != 0 }
            return result
        }
    }

    override fun createRateConverter(inputRate: Int, outputRate: Int, channelCount: Int): MacRateConverter {
        val arena: Arena = Arena.ofShared()
        try {
            val result: MemorySegment = arena.allocate(ADDRESS)
            val status = newConverter.invokeWithArguments(
                floatFormat(arena, inputRate, channelCount),
                floatFormat(arena, outputRate, channelCount),
                result,
            ) as Int
            if (status != 0) {
                throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_FORMAT, platformCode = status.toLong())
            }
            return Converter(arena, result.get(ADDRESS, 0), inputRate, outputRate, channelCount)
        } catch (error: Throwable) {
            arena.close()
            throw asDesktopFailure(error)
        }
    }

    /**
     * `AudioConverterFillComplexBuffer` asks for its input on the calling thread, so the upcall never runs on the
     * real-time thread. The converter keeps a pointer into what it was given until it asks again, so every call here
     * drains it until it does.
     */
    private inner class Converter(
        private val arena: Arena,
        private val converter: MemorySegment,
        private val inputRate: Int,
        private val outputRate: Int,
        private val channelCount: Int,
    ) : MacRateConverter {
        private val frameBytes: Long = channelCount * 4L
        private var inputArena: Arena = Arena.ofShared()
        private var input: MemorySegment = MemorySegment.NULL
        private val output: MemorySegment = arena.allocate(CONVERTED_FRAMES * frameBytes, 16L)
        private val list: MemorySegment = arena.allocate(24L, 8L)
        private val size: MemorySegment = arena.allocate(JAVA_INT)
        private var pending: Int = 0
        private var ending: Boolean = false

        private val source: MemorySegment = upcall(
            arena, this, Converter::class.java, "onInput",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
        )

        /** `AudioConverterComplexInputDataProc`: all there is at once, then "no more for now" or the end. */
        @Suppress("unused", "UNUSED_PARAMETER")
        fun onInput(
            self: MemorySegment,
            packets: MemorySegment,
            data: MemorySegment,
            descriptions: MemorySegment,
            client: MemorySegment,
        ): Int = try {
            val count: MemorySegment = packets.reinterpret(4L)
            if (pending == 0) {
                count.set(JAVA_INT, 0, 0)
                if (ending) 0 else NO_MORE_FOR_NOW
            } else {
                val buffers: MemorySegment = data.reinterpret(24L)
                buffers.set(JAVA_INT, 0, 1)
                buffers.set(JAVA_INT, 8, channelCount)
                buffers.set(JAVA_INT, 12, (pending * frameBytes).toInt())
                buffers.set(ADDRESS, 16, input)
                count.set(JAVA_INT, 0, pending)
                pending = 0
                0
            }
        } catch (_: Throwable) {
            -1
        }

        override fun convert(samples: FloatArray, frames: Int): FloatArray {
            val bytes: Long = frames * frameBytes
            if (input.byteSize() < bytes) {
                inputArena.close()
                inputArena = Arena.ofShared()
                input = inputArena.allocate(bytes, 16L)
            }
            MemorySegment.copy(samples, 0, input, JAVA_FLOAT, 0L, frames * channelCount)
            pending = frames
            return drain(frames.toLong() * outputRate / inputRate)
        }

        override fun flush(): FloatArray {
            ending = true
            return drain(0L)
        }

        private fun drain(expected: Long): FloatArray {
            var result = FloatArray(((expected + CONVERTED_FRAMES) * channelCount).toInt())
            var filled = 0
            while (true) {
                size.set(JAVA_INT, 0, CONVERTED_FRAMES)
                list.set(JAVA_INT, 0, 1)
                list.set(JAVA_INT, 8, channelCount)
                list.set(JAVA_INT, 12, (CONVERTED_FRAMES * frameBytes).toInt())
                list.set(ADDRESS, 16, output)
                val status = fillConverter.invokeWithArguments(
                    converter, source, MemorySegment.NULL, size, list, MemorySegment.NULL,
                ) as Int
                if (status != 0 && status != NO_MORE_FOR_NOW) {
                    throw DesktopAudioException(DesktopAudioError.FAILED, platformCode = status.toLong())
                }
                val count: Int = size.get(JAVA_INT, 0) * channelCount
                if (filled + count > result.size) result = result.copyOf((filled + count) * 2)
                MemorySegment.copy(output, JAVA_FLOAT, 0L, result, filled, count)
                filled += count
                if (status == NO_MORE_FOR_NOW || count == 0) return result.copyOf(filled)
            }
        }

        override fun reset() {
            pending = 0
            ending = false
            resetConverter.invokeWithArguments(converter)
        }

        override fun dispose() {
            disposeConverter.invokeWithArguments(converter)
            inputArena.close()
            arena.close()
        }
    }

    // region process taps

    override fun openTap(target: DesktopDeviceAudioTarget, io: MacIo): MacUnit {
        val arena: Arena = Arena.ofShared()
        var tap = 0
        var aggregate = 0
        try {
            val processes: List<Int> = when (target) {
                DesktopDeviceAudioTarget.WholeSystem -> listOfNotNull(processObject(ProcessHandle.current().pid()))
                DesktopDeviceAudioTarget.OwnProcess -> listOf(requiredProcess(ProcessHandle.current().pid()))
                is DesktopDeviceAudioTarget.OtherProcess -> listOf(requiredProcess(target.pid))
            }
            val holder: MemorySegment = arena.allocate(JAVA_INT)
            val tapUid: String = objc.pooled {
                val description: MemorySegment = objc.tapDescription(
                    numbers(arena, processes),
                    excluding = target == DesktopDeviceAudioTarget.WholeSystem,
                )
                try {
                    val uid: String = text(arena, objc.uuidString(description))
                        ?: throw DesktopAudioException(DesktopAudioError.FAILED)
                    // Looked up here: these two exist from macOS 14.2 only.
                    checked(
                        coreAudio.call("AudioHardwareCreateProcessTap", JAVA_INT, ADDRESS, ADDRESS)
                            .invokeWithArguments(description, holder),
                    )
                    uid
                } finally {
                    objc.release(description)
                }
            }
            tap = holder.get(JAVA_INT, 0)
            val output: Int = defaultDevice(input = false)
            aggregate = createAggregate(arena, tapUid, output)
            val description: MemorySegment = property(arena, tap, "tfmt")
                ?: throw DesktopAudioException(DesktopAudioError.FAILED)
            val format: TapFormat = tapFormat(description)
                ?: throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_FORMAT)
            val total: Int = inputStreams(aggregate) ?: throw DesktopAudioException(DesktopAudioError.FAILED)
            val buffers: Int = tapStreamCount(total, inputStreams(output) ?: 0)
                ?: throw DesktopAudioException(DesktopAudioError.FAILED)
            val unit = Tap(arena, tap, aggregate, format, total, buffers, io)
            unit.create()
            return unit
        } catch (error: Throwable) {
            destroyTap(tap, aggregate)
            arena.close()
            throw asDesktopFailure(error)
        }
    }

    private fun currentTapFormat(tap: Int): TapFormat? = Arena.ofConfined().use { arena ->
        property(arena, tap, "tfmt")?.let(::tapFormat)
    }

    private fun processObject(pid: Long): Int? = Arena.ofConfined().use { arena ->
        val qualifier: MemorySegment = arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, pid.toInt()) }
        property(arena, SYSTEM_OBJECT, "id2p", qualifier = qualifier)?.get(JAVA_INT, 0)?.takeIf { it != 0 }
    }

    // A process has an audio object only while it uses audio.
    private fun requiredProcess(pid: Long): Int =
        processObject(pid) ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)

    private fun string(value: String, arena: Arena): MemorySegment =
        createString.invokeWithArguments(MemorySegment.NULL, arena.allocateFrom(value), UTF8) as MemorySegment

    private fun number(arena: Arena, value: Int): MemorySegment {
        val holder: MemorySegment = arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, value) }
        return createNumber.invokeWithArguments(MemorySegment.NULL, NUMBER_SINT32.toLong(), holder) as MemorySegment
    }

    private fun pointers(arena: Arena, values: List<MemorySegment>): MemorySegment =
        arena.allocate(8L * maxOf(values.size, 1), 8L).also { array ->
            values.forEachIndexed { index, value -> array.setAtIndex(ADDRESS, index.toLong(), value) }
        }

    // The created objects are released with their container: the callbacks retain what they hold.
    private fun array(arena: Arena, values: List<MemorySegment>): MemorySegment {
        val result = createArray.invokeWithArguments(
            MemorySegment.NULL, pointers(arena, values), values.size.toLong(), cf.symbol("kCFTypeArrayCallBacks"),
        ) as MemorySegment
        values.forEach { release.invokeWithArguments(it) }
        return result
    }

    private fun dictionary(arena: Arena, entries: List<Pair<String, MemorySegment>>): MemorySegment {
        val keys: List<MemorySegment> = entries.map { string(it.first, arena) }
        val result = createDictionary.invokeWithArguments(
            MemorySegment.NULL,
            pointers(arena, keys),
            pointers(arena, entries.map { it.second }),
            entries.size.toLong(),
            cf.symbol("kCFTypeDictionaryKeyCallBacks"),
            cf.symbol("kCFTypeDictionaryValueCallBacks"),
        ) as MemorySegment
        keys.forEach { release.invokeWithArguments(it) }
        entries.forEach { release.invokeWithArguments(it.second) }
        return result
    }

    private fun numbers(arena: Arena, values: List<Int>): MemorySegment = array(arena, values.map { number(arena, it) })

    /**
     * A private aggregate of the output [device] and the tap [tapUid], which has an input the tapped sound arrives on.
     * Without a tap it is the output alone.
     */
    internal fun createAggregate(arena: Arena, tapUid: String?, device: Int): Int {
        val output: String = stringProperty(device, "uid ")
            ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
        val taps: List<Pair<String, MemorySegment>> = if (tapUid == null) {
            emptyList()
        } else {
            val entry = dictionary(arena, listOf("uid" to string(tapUid, arena), "drift" to number(arena, 1)))
            listOf("taps" to array(arena, listOf(entry)))
        }
        val description: MemorySegment = dictionary(
            arena,
            listOf(
                "uid" to string("$TAP_UID_PREFIX${UUID.randomUUID()}", arena),
                "name" to string("kmptoolkit tap", arena),
                "private" to number(arena, 1),
                "master" to string(output, arena),
                "subdevices" to array(arena, listOf(dictionary(arena, listOf("uid" to string(output, arena))))),
            ) + taps,
        )
        val holder: MemorySegment = arena.allocate(JAVA_INT)
        try {
            checked(
                coreAudio.call("AudioHardwareCreateAggregateDevice", JAVA_INT, ADDRESS, ADDRESS)
                    .invokeWithArguments(description, holder),
            )
        } finally {
            release.invokeWithArguments(description)
        }
        return holder.get(JAVA_INT, 0)
    }

    internal fun destroyTap(tap: Int, aggregate: Int) {
        if (aggregate != 0) {
            coreAudio.call("AudioHardwareDestroyAggregateDevice", JAVA_INT, JAVA_INT).invokeWithArguments(aggregate)
        }
        if (tap != 0) coreAudio.call("AudioHardwareDestroyProcessTap", JAVA_INT, JAVA_INT).invokeWithArguments(tap)
    }

    /** The IO procedure on the aggregate device of a tap. */
    private inner class Tap(
        private val arena: Arena,
        private val tap: Int,
        private val aggregate: Int,
        private val format: TapFormat,
        /** Input streams of the aggregate, of which the last [tapStreams] are the tap's. */
        private val inputStreams: Int,
        private val tapStreams: Int,
        private val io: MacIo,
    ) : MacUnit {
        override val sampleRate: Int = format.sampleRate
        override val channelCount: Int = format.channelCount
        override val latencyFrames: Long = 0L
        private val input: TapInput = TapInput(format, tapStreams, arena)
        private var procedure: MemorySegment = MemorySegment.NULL

        fun create() {
            val stub: MemorySegment = upcall(
                arena, this, Tap::class.java, "onDevice",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
            )
            val holder: MemorySegment = arena.allocate(ADDRESS)
            checked(createIoProc.invokeWithArguments(aggregate, stub, MemorySegment.NULL, holder))
            procedure = holder.get(ADDRESS, 0)
            useTapStreamsOnly()
        }

        // The default output may have inputs of its own (a headset), which the aggregate would otherwise record.
        private fun useTapStreamsOnly() {
            if (inputStreams <= tapStreams) return
            val usage: MemorySegment = streamUsage(arena, procedure, inputStreams, tapStreams)
            checked(
                setData.invokeWithArguments(
                    aggregate, address(arena, "suse", "inpt"), 0, MemorySegment.NULL, usage.byteSize().toInt(), usage,
                ),
            )
        }

        /** `AudioDeviceIOProc`. */
        @Suppress("unused", "UNUSED_PARAMETER")
        fun onDevice(
            device: Int,
            now: MemorySegment,
            data: MemorySegment,
            inputTime: MemorySegment,
            output: MemorySegment,
            outputTime: MemorySegment,
            client: MemorySegment,
        ): Int = guarded {
            if (data == MemorySegment.NULL) return@guarded
            val frames: Int = input.read(data)
            if (frames > 0) io.process(input.samples, frames, hostNanos(inputTime))
        }

        override val serves: Boolean
            get() = isAlive(aggregate) && currentTapFormat(tap)?.let {
                it.sampleRate == format.sampleRate && it.channelCount == format.channelCount
            } == true

        override fun start(): Int = startDevice.invokeWithArguments(aggregate, procedure) as Int

        override fun stop() {
            stopDevice.invokeWithArguments(aggregate, procedure)
        }

        override fun dispose() {
            stop()
            destroyIoProc.invokeWithArguments(aggregate, procedure)
            destroyTap(tap, aggregate)
            arena.close()
        }
    }

    // endregion

    override fun microphoneAuthorization(): Int = withString("soun") { objc.authorizationStatus(it) }

    override fun lacksUsageDescription(key: String): Boolean = Arena.ofConfined().use { arena ->
        val bundle = mainBundle.invokeWithArguments() as MemorySegment
        if (bundle == MemorySegment.NULL) return false
        val url = bundleUrl.invokeWithArguments(bundle) as MemorySegment
        if (url == MemorySegment.NULL) return false
        val buffer: MemorySegment = arena.allocate(4096L)
        val read = try {
            urlPath.invokeWithArguments(url, 1.toByte(), buffer, buffer.byteSize()) as Byte
        } finally {
            release.invokeWithArguments(url)
        }
        // A Get call: the value is the bundle's own and is not released.
        val described: Boolean = withString(key) {
            bundleValue.invokeWithArguments(bundle, it) as MemorySegment != MemorySegment.NULL
        }
        read.toInt() != 0 && isApplicationWithout(buffer.getString(0), described)
    }

    override fun requestMicrophone(done: (Boolean) -> kotlin.Unit) {
        withString("soun") { objc.requestAccess(it, done) }
    }

    private fun <T> withString(value: String, use: (MemorySegment) -> T): T = Arena.ofConfined().use { arena ->
        val string: MemorySegment = string(value, arena)
        try {
            use(string)
        } finally {
            release.invokeWithArguments(string)
        }
    }

    // region AAC

    override fun createAacFile(path: String, sampleRate: Int, channelCount: Int, bitRate: Int?): MacAacFile {
        Arena.ofConfined().use { arena ->
            val bytes: MemorySegment = arena.allocateFrom(path)
            val url = createUrl.invokeWithArguments(MemorySegment.NULL, bytes, bytes.byteSize() - 1, 0.toByte()) as MemorySegment
            // CFRelease(NULL) ends the process.
            if (url == MemorySegment.NULL) throw DesktopAudioException(DesktopAudioError.FAILED)
            val output: MemorySegment = arena.allocate(40L, 8L)
            output.set(JAVA_DOUBLE, 0, sampleRate.toDouble())
            output.set(JAVA_INT, 8, fourCc("aac "))
            output.set(JAVA_INT, 28, channelCount)
            val holder: MemorySegment = arena.allocate(ADDRESS)
            try {
                // kAudioFileFlags_EraseFile
                checked(createFile.invokeWithArguments(url, fourCc("m4af"), output, MemorySegment.NULL, 1, holder))
            } finally {
                release.invokeWithArguments(url)
            }
            val file: MemorySegment = holder.get(ADDRESS, 0)
            try {
                val client: MemorySegment = floatFormat(arena, sampleRate, channelCount)
                checked(setFile.invokeWithArguments(file, fourCc("cfmt"), 40, client))
                if (bitRate != null) setBitRate(arena, file, bitRate)
            } catch (error: Throwable) {
                disposeFile.invokeWithArguments(file)
                // The call erased or made the file; without its format it is not an .m4a.
                Files.deleteIfExists(Path.of(path))
                throw asDesktopFailure(error)
            }
            return AacFile(file, channelCount)
        }
    }

    private fun setBitRate(arena: Arena, file: MemorySegment, bitRate: Int) {
        val holder: MemorySegment = arena.allocate(ADDRESS)
        val size: MemorySegment = arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, 8) }
        checked(getFile.invokeWithArguments(file, fourCc("acnv"), size, holder))
        val value: MemorySegment = arena.allocate(JAVA_INT).also { it.set(JAVA_INT, 0, bitRate) }
        checked(setConverter.invokeWithArguments(holder.get(ADDRESS, 0), fourCc("brat"), 4, value))
        // A null configuration makes the file take up the converter's new settings.
        val none: MemorySegment = arena.allocate(ADDRESS)
        checked(setFile.invokeWithArguments(file, fourCc("accf"), 8, none))
    }

    private inner class AacFile(private val file: MemorySegment, private val channelCount: Int) : MacAacFile {
        override fun write(samples: FloatArray, offset: Int, frames: Int): Int = Arena.ofConfined().use { arena ->
            val count: Int = frames * channelCount
            val data: MemorySegment = arena.allocate(count * 4L, 16L)
            MemorySegment.copy(samples, offset, data, JAVA_FLOAT, 0L, count)
            val list: MemorySegment = arena.allocate(24L, 8L)
            list.set(JAVA_INT, 0, 1)
            list.set(JAVA_INT, 8, channelCount)
            list.set(JAVA_INT, 12, count * 4)
            list.set(ADDRESS, 16, data)
            writeFile.invokeWithArguments(file, frames, list) as Int
        }

        override fun close(): Int = disposeFile.invokeWithArguments(file) as Int
    }

    // endregion

    internal companion object {
        private const val SCOPE_GLOBAL = 0
        private const val SCOPE_INPUT = 1
        private const val SCOPE_OUTPUT = 2
        private const val PROPERTY_STREAM_FORMAT = 8
        private const val PROPERTY_MAXIMUM_FRAMES = 14
        private const val PROPERTY_RENDER_CALLBACK = 23
        private const val PROPERTY_CURRENT_DEVICE = 2000
        private const val PROPERTY_ENABLE_IO = 2003
        private const val PROPERTY_INPUT_CALLBACK = 2005
        private const val PROPERTY_VOICE_BYPASS = 2100
        private const val PROPERTY_VOICE_GAIN = 2101
        private const val PROPERTY_VOICE_DUCKING = 2108
        private const val DUCKING_LEVEL_MIN = 10

        /** Output frames taken from a converter in one call. */
        private const val CONVERTED_FRAMES = 4096

        /** Our own status: the converter hands out what it has and can be fed again later. */
        private val NO_MORE_FOR_NOW: Int = fourCc("more")

        /** Runs an upcall body: a `Throwable` that escapes one ends the process. */
        private inline fun guarded(onFailure: () -> kotlin.Unit = {}, body: () -> kotlin.Unit): Int = try {
            body()
            0
        } catch (_: Throwable) {
            try {
                onFailure()
            } catch (_: Throwable) {
                // Nothing more can be done on the real-time thread.
            }
            -1
        }

        private fun upcall(
            arena: Arena,
            receiver: Any,
            type: Class<*>,
            name: String,
            descriptor: FunctionDescriptor,
        ): MemorySegment {
            val method: MethodType = descriptor.toMethodType()
            val handle: MethodHandle = MethodHandles.lookup().findVirtual(type, name, method).bindTo(receiver)
            return NATIVE_LINKER.upcallStub(handle, descriptor, arena)
        }
    }
}
