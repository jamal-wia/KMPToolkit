package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val CLSCTX_ALL: Int = 0x17
private const val STGM_READ: Int = 0
private const val VT_BOOL_PROPERTY: Short = 11
private const val VT_CLSID: Short = 72
private const val STREAM_RAW: Int = 1
private const val CATEGORY_OTHER: Int = 0
private const val DEVICE_STATE_ACTIVE: Int = 1
private const val RENDER: Int = 0
private const val CAPTURE: Int = 1
private const val CONSOLE: Int = 0
private const val COMMUNICATIONS: Int = 2

private const val SHARED: Int = 0
private const val LOOPBACK: Int = 0x00020000
private const val EVENT_CALLBACK: Int = 0x00040000
private const val SRC_DEFAULT_QUALITY: Int = 0x08000000
private const val AUTO_CONVERT: Int = 0x80000000.toInt()

private const val BUFFER_DISCONTINUITY: Int = 1
private const val BUFFER_SILENT: Int = 2
private const val BUFFER_TIMESTAMP_ERROR: Int = 4

private const val WAVE_FORMAT_IEEE_FLOAT: Int = 3
private const val WAVE_FORMAT_EXTENSIBLE: Int = 0xFFFE

private const val VT_BLOB: Short = 65
private const val PROPVARIANT_BYTES: Long = 24

private const val ACTIVATION_PROCESS_LOOPBACK: Int = 1
private const val INCLUDE_PROCESS_TREE: Int = 0

private const val HNS_PER_SECOND: Long = 10_000_000L
private const val NANOS_PER_HNS: Long = 100L

/** A bound on the system's answer to an activation, so that a call that never completes cannot hang the caller. */
private const val ACTIVATION_LIMIT_MILLIS: Int = 10_000

private const val HKEY_CURRENT_USER: Long = -0x7fffffffL
private const val HKEY_LOCAL_MACHINE: Long = -0x7ffffffeL
private const val RRF_RT_REG_SZ: Int = 0x2
private const val CONSENT: String =
    "Software\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\microphone"

/** The process-wide COM and Win32 entry points. */
internal object Win32 {
    private val ole32 = WinLibrary("ole32.dll")
    private val kernel32 = WinLibrary("kernel32.dll")
    private val advapi32 = WinLibrary("advapi32.dll")
    private val mmdevapi = WinLibrary("mmdevapi.dll")

    private val incrementMta: MethodHandle by lazy { ole32.handle("CoIncrementMTAUsage", INT, PTR) }
    private val apartmentType: MethodHandle by lazy { ole32.handle("CoGetApartmentType", INT, PTR, PTR) }
    private val createInstance: MethodHandle by lazy {
        ole32.handle("CoCreateInstance", INT, PTR, PTR, INT, PTR, PTR)
    }
    private val taskMemFree: MethodHandle by lazy { ole32.handle("CoTaskMemFree", null, PTR) }
    private val propVariantClear: MethodHandle by lazy { ole32.handle("PropVariantClear", INT, PTR) }
    private val createEvent: MethodHandle by lazy { kernel32.handle("CreateEventW", PTR, PTR, INT, INT, PTR) }
    private val setEvent: MethodHandle by lazy { kernel32.handle("SetEvent", INT, PTR) }
    private val waitForSingleObject: MethodHandle by lazy { kernel32.handle("WaitForSingleObject", INT, PTR, INT) }
    private val closeHandle: MethodHandle by lazy { kernel32.handle("CloseHandle", INT, PTR) }
    private val regGetValue: MethodHandle by lazy {
        advapi32.handle("RegGetValueW", INT, PTR, PTR, PTR, INT, PTR, PTR, PTR)
    }
    private val activateAsync: MethodHandle by lazy {
        mmdevapi.handle("ActivateAudioInterfaceAsync", INT, PTR, PTR, PTR, PTR, PTR)
    }

    // One multithreaded apartment for the process: every thread without an apartment of its own is then in it.
    private val apartment: Unit by lazy {
        Arena.ofConfined().use { check(incrementMta.invokeWithArguments(it.out()) as Int) }
        Unit
    }

    fun initialize(): Unit = apartment

    /** Whether the calling thread is in a single-threaded apartment. */
    fun singleThreaded(): Boolean = Arena.ofConfined().use { arena ->
        val type: MemorySegment = arena.allocate(INT)
        val qualifier: MemorySegment = arena.allocate(INT)
        val result: Int = apartmentType.invokeWithArguments(type, qualifier) as Int
        // APTTYPE_STA and APTTYPE_MAINSTA; a thread with no apartment at all gets an error and is not in one.
        result >= 0 && type.get(INT, 0).let { it == 0 || it == 3 }
    }

    fun create(arena: Arena, classId: String, interfaceId: String): MemorySegment {
        initialize()
        val out: MemorySegment = arena.out()
        check(
            createInstance.invokeWithArguments(arena.guid(classId), NULL, CLSCTX_ALL, arena.guid(interfaceId), out) as Int,
        )
        return out.pointer()
    }

    fun free(memory: MemorySegment) {
        taskMemFree.invokeWithArguments(memory)
    }

    fun clear(variant: MemorySegment) {
        propVariantClear.invokeWithArguments(variant)
    }

    /** An auto-reset event, not set. */
    fun event(): MemorySegment = (createEvent.invokeWithArguments(NULL, 0, 0, NULL) as MemorySegment)
        .also { if (it == NULL) throw DesktopAudioException(DesktopAudioError.FAILED) }

    fun set(event: MemorySegment) {
        setEvent.invokeWithArguments(event)
    }

    /** 0 when [event] was set within [millis]. */
    fun await(event: MemorySegment, millis: Int): Int = waitForSingleObject.invokeWithArguments(event, millis) as Int

    fun close(handle: MemorySegment) {
        closeHandle.invokeWithArguments(handle)
    }

    /** The text value [name] of the key [path] under the predefined key [root], `null` when there is none. */
    fun registryText(root: Long, path: String, name: String): String? = Arena.ofConfined().use { arena ->
        val data: MemorySegment = arena.allocate(512)
        val size: MemorySegment = arena.allocateFrom(INT, 512)
        val result: Int = regGetValue.invokeWithArguments(
            MemorySegment.ofAddress(root), arena.wide(path), arena.wide(name), RRF_RT_REG_SZ, NULL, data, size,
        ) as Int
        if (result == 0) data.getString(0, Charsets.UTF_16LE) else null
    }

    fun activate(
        path: MemorySegment,
        interfaceId: MemorySegment,
        params: MemorySegment,
        handler: MemorySegment,
        operation: MemorySegment,
    ): Int = activateAsync.invokeWithArguments(path, interfaceId, params, handler, operation) as Int
}

private class EventSignal : WinSignal {
    val handle: MemorySegment = Win32.event()

    override fun set(): Unit = Win32.set(handle)

    override fun await(millis: Int) {
        Win32.await(handle, millis)
    }

    override fun close(): Unit = Win32.close(handle)
}

/** One completion handler of `ActivateAudioInterfaceAsync`: a COM object of this process with its own event. */
private class ActivationHandler(val pointer: MemorySegment, val event: MemorySegment)

/**
 * The completion handlers. They live as long as the process, so that a completion that comes late finds its own one.
 * Activations that wait at the same time have different ones.
 */
private object Activation {
    private val iids: List<String> = listOf(
        "00000000-0000-0000-C000-000000000046", // IUnknown
        "41D949AB-9862-444A-80F6-C261334DA5EB", // IActivateAudioInterfaceCompletionHandler
        "94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90", // IAgileObject
    )

    private val handlers: MutableMap<Long, ActivationHandler> = ConcurrentHashMap()

    val slots: ActivationSlots<ActivationHandler> = ActivationSlots {
        val pointer: MemorySegment = Arena.global().allocate(PTR)
        pointer.set(PTR, 0, table)
        ActivationHandler(pointer, Win32.event()).also { handlers[pointer.address()] = it }
    }

    private val accepted: List<ByteArray> by lazy {
        Arena.ofConfined().use { arena -> iids.map { arena.guid(it).toArray(ValueLayout.JAVA_BYTE) } }
    }

    private val table: MemorySegment by lazy {
        val pointer: Class<MemorySegment> = MemorySegment::class.java
        val int: Class<*> = Int::class.javaPrimitiveType!!
        val query: MemorySegment = stub(
            "query",
            MethodType.methodType(int, pointer, pointer, pointer),
            java.lang.foreign.FunctionDescriptor.of(INT, PTR, PTR, PTR),
        )
        val count: MemorySegment = stub(
            "count",
            MethodType.methodType(int, pointer),
            java.lang.foreign.FunctionDescriptor.of(INT, PTR),
        )
        val completed: MemorySegment = stub(
            "completed",
            MethodType.methodType(int, pointer, pointer),
            java.lang.foreign.FunctionDescriptor.of(INT, PTR, PTR),
        )
        val functions: MemorySegment = Arena.global().allocate(PTR, 4)
        listOf(query, count, count, completed).forEachIndexed { i, function ->
            functions.setAtIndex(PTR, i.toLong(), function)
        }
        functions
    }

    private fun stub(
        name: String,
        type: MethodType,
        descriptor: java.lang.foreign.FunctionDescriptor,
    ): MemorySegment = LINKER.upcallStub(
        MethodHandles.lookup().findVirtual(Activation::class.java, name, type).bindTo(this),
        descriptor,
        Arena.global(),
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

    @Suppress("unused")
    fun completed(self: MemorySegment, operation: MemorySegment): Int = try {
        handlers[self.address()]?.let { handler ->
            if (!slots.completed(handler) { Win32.set(handler.event) }) {
                discard(operation.reinterpret(PTR.byteSize()))
                slots.recycle(handler)
            }
        }
        0
    } catch (_: Throwable) {
        0
    }

    /** Releases the client of an activation nobody waits for any more. */
    private fun discard(operation: MemorySegment) {
        Arena.ofConfined().use { arena ->
            val result: MemorySegment = arena.allocate(INT)
            val activated: MemorySegment = arena.out()
            if (comCall(operation, 3, result, activated) >= 0 && result.get(INT, 0) >= 0) release(activated.pointer())
        }
    }
}

/** [WasapiApi] on the system's COM interfaces. Windows 10 or newer. */
internal class FfmWasapiApi : WasapiApi {

    private val enumerator: MemorySegment by lazy {
        Arena.ofConfined().use { arena ->
            Win32.create(arena, "BCDE0395-E52F-467C-8E3D-C4579291692E", "A95664D2-9614-4F35-A746-DE8DB63617E6")
        }
    }

    private val com = ComThread(Win32::singleThreaded)

    private val voice = FfmVoiceCapture(this, com)

    override fun signal(): WinSignal = EventSignal()

    override fun endpoints(): List<WinEndpoint> = com.run {
        val defaultInput: String? = defaultEndpointId(true)
        val defaultOutput: String? = defaultEndpointId(false)
        listOf(true to CAPTURE, false to RENDER).flatMap { (input, flow) ->
            eachDevice(flow) { arena, device -> describe(arena, device, input, defaultInput, defaultOutput) }
        }
    }

    override fun endpoint(id: String, input: Boolean): WinEndpoint? = com.run { describeOne(id, input) }

    private fun describeOne(id: String, input: Boolean): WinEndpoint? {
        if (id !in endpointIds(input)) return null
        val defaultInput: String? = if (input) defaultEndpointId(true) else null
        val defaultOutput: String? = if (input) null else defaultEndpointId(false)
        return Arena.ofConfined().use { arena ->
            val out: MemorySegment = arena.out()
            if (comCall(enumerator, 5, arena.wide(id), out) < 0) return@use null
            val device: MemorySegment = out.pointer()
            try {
                describe(arena, device, input, defaultInput, defaultOutput)
            } catch (_: DesktopAudioException) {
                null // it went away while it was read
            } finally {
                release(device)
            }
        }
    }

    /** The ids of the active endpoints of one direction, in the system's order, which the voice capture DSP counts in. */
    fun endpointIds(input: Boolean): List<String> =
        eachDevice(if (input) CAPTURE else RENDER) { arena, device -> idOf(arena, device) }

    private fun <T : Any> eachDevice(flow: Int, read: (Arena, MemorySegment) -> T?): List<T> =
        Arena.ofConfined().use { arena ->
            val out: MemorySegment = arena.out()
            check(comCall(enumerator, 3, flow, DEVICE_STATE_ACTIVE, out))
            val collection: MemorySegment = out.pointer()
            try {
                val count: MemorySegment = arena.allocate(INT)
                check(comCall(collection, 3, count))
                (0 until count.get(INT, 0)).mapNotNull { index ->
                    val item: MemorySegment = arena.out()
                    if (comCall(collection, 4, index, item) < 0) return@mapNotNull null
                    val device: MemorySegment = item.pointer()
                    try {
                        read(arena, device)
                    } catch (_: DesktopAudioException) {
                        null // it went away while it was read
                    } finally {
                        release(device)
                    }
                }
            } finally {
                release(collection)
            }
        }

    private fun idOf(arena: Arena, device: MemorySegment): String {
        val out: MemorySegment = arena.out()
        check(comCall(device, 5, out))
        val text: MemorySegment = out.pointer()
        return text.wideString().also { Win32.free(text) }
    }

    private fun describe(
        arena: Arena,
        device: MemorySegment,
        input: Boolean,
        defaultInput: String?,
        defaultOutput: String?,
    ): WinEndpoint {
        val id: String = idOf(arena, device)
        val store: MemorySegment = arena.out()
        check(comCall(device, 4, STGM_READ, store))
        val properties: MemorySegment = store.pointer()
        val name: String?
        val enumeratorName: String?
        val formFactor: Int?
        val builtIn: Boolean
        try {
            name = text(arena, properties, "a45c254e-df1c-4efd-8020-67d146a850e0", 14)
            enumeratorName = text(arena, properties, "a45c254e-df1c-4efd-8020-67d146a850e0", 24)
            formFactor = number(arena, properties, "1da5d803-d492-4edd-8c23-e0c0ffee7f0e", 0)
            builtIn = inMachineContainer(arena, properties)
        } finally {
            release(properties)
        }
        val client: MemorySegment = activate(arena, device)
        val rate: Int
        val channels: Int
        try {
            val format: MemorySegment = arena.out()
            check(comCall(client, 8, format))
            val mix: MemorySegment = format.pointer().reinterpret(18)
            channels = mix.get(ValueLayout.JAVA_SHORT_UNALIGNED, 2).toInt()
            rate = mix.get(ValueLayout.JAVA_INT_UNALIGNED, 4)
            Win32.free(format.pointer())
        } finally {
            release(client)
        }
        return WinEndpoint(
            DesktopDevice(
                id = id,
                name = name ?: id,
                isInput = input,
                isOutput = !input,
                kind = windowsDeviceKind(enumeratorName, formFactor, input, builtIn),
                isDefaultInput = input && id == defaultInput,
                isDefaultOutput = !input && id == defaultOutput,
                sampleRates = listOf(rate),
                maxChannelCount = channels,
            ),
            rate,
            channels,
        )
    }

    private fun property(arena: Arena, store: MemorySegment, set: String, id: Int): MemorySegment? {
        val key: MemorySegment = arena.allocate(20, 4)
        MemorySegment.copy(arena.guid(set), 0, key, 0, 16)
        key.set(INT, 16, id)
        val value: MemorySegment = arena.allocate(PROPVARIANT_BYTES, 8)
        return value.takeIf { comCall(store, 5, key, value) >= 0 }
    }

    private fun text(arena: Arena, store: MemorySegment, set: String, id: Int): String? {
        val value: MemorySegment = property(arena, store, set, id) ?: return null
        val text: String? = if (value.get(SHORT, 0).toInt() == 31) value.get(PTR, 8).wideString() else null
        Win32.clear(value)
        return text
    }

    private fun number(arena: Arena, store: MemorySegment, set: String, id: Int): Int? {
        val value: MemorySegment = property(arena, store, set, id) ?: return null
        return if (value.get(SHORT, 0).toInt() == 19) value.get(INT, 8) else null
    }

    // DEVPKEY_Device_ContainerId: the machine's own container holds what is part of it, whatever bus found it.
    private fun inMachineContainer(arena: Arena, store: MemorySegment): Boolean {
        val value: MemorySegment = property(arena, store, "8c7ed206-3f8a-4827-b3ab-ae9e1faefc6c", 2) ?: return false
        if (value.get(SHORT, 0) != VT_CLSID) return false
        val container: MemorySegment = value.get(PTR, 8).reinterpret(16)
        val machine: MemorySegment = arena.guid("00000000-0000-0000-FFFF-FFFFFFFFFFFF")
        val same: Boolean = container.toArray(ValueLayout.JAVA_BYTE)
            .contentEquals(machine.toArray(ValueLayout.JAVA_BYTE))
        Win32.clear(value)
        return same
    }

    private fun activate(arena: Arena, device: MemorySegment): MemorySegment {
        val out: MemorySegment = arena.out()
        check(comCall(device, 3, arena.guid(IID_AUDIO_CLIENT), CLSCTX_ALL, NULL, out))
        return out.pointer()
    }

    override fun defaultEndpointId(input: Boolean, communications: Boolean): String? = com.run {
        Win32.initialize()
        Arena.ofConfined().use { arena ->
            val out: MemorySegment = arena.out()
            val role: Int = if (communications) COMMUNICATIONS else CONSOLE
            if (comCall(enumerator, 4, if (input) CAPTURE else RENDER, role, out) < 0) return@use null
            val device: MemorySegment = out.pointer()
            try {
                idOf(arena, device)
            } finally {
                release(device)
            }
        }
    }

    private fun device(arena: Arena, id: String): MemorySegment {
        val out: MemorySegment = arena.out()
        check(comCall(enumerator, 5, arena.wide(id), out))
        return out.pointer()
    }

    override fun isActive(id: String): Boolean = com.run { active(id) }

    override fun exists(id: String): Boolean = com.run {
        Arena.ofConfined().use { arena ->
            val out: MemorySegment = arena.out()
            val found: Boolean = comCall(enumerator, 5, arena.wide(id), out) >= 0
            if (found) release(out.pointer())
            found
        }
    }

    private fun active(id: String): Boolean = Arena.ofConfined().use { arena ->
        val out: MemorySegment = arena.out()
        if (comCall(enumerator, 5, arena.wide(id), out) < 0) return@use false
        val device: MemorySegment = out.pointer()
        try {
            val state: MemorySegment = arena.allocate(INT)
            comCall(device, 6, state) >= 0 && state.get(INT, 0) == DEVICE_STATE_ACTIVE
        } finally {
            release(device)
        }
    }

    override fun openCapture(spec: WinClientSpec, signal: WinSignal): WinCaptureClient = com.run {
        capture(spec, signal)
    }

    private fun capture(spec: WinClientSpec, signal: WinSignal): WinCaptureClient {
        if (spec.voice.isNotEmpty()) return voice.open(spec)
        var raw: Boolean = spec.raw
        val client: MemorySegment = if (raw) {
            try {
                initialized(spec, signal as EventSignal) { raw = it }
            } catch (_: DesktopAudioException) {
                // A device that will not take a raw stream is opened as any other, and says nothing of its processing.
                raw = false
                initialized(spec, signal as EventSignal)
            }
        } else {
            initialized(spec, signal as EventSignal)
        }
        return try {
            val applied: Map<DesktopVoiceFeature, Boolean> = if (raw) RAW_PROCESSING else emptyMap()
            WasapiCaptureClient(client, service(client, "C8ADBD64-E71E-48a0-A4DE-185C395CD317"), spec, applied)
        } catch (error: DesktopAudioException) {
            release(client)
            throw error
        }
    }

    override fun openRender(spec: WinClientSpec, signal: WinSignal?): WinRenderClient = com.run {
        render(spec, signal)
    }

    private fun render(spec: WinClientSpec, signal: WinSignal?): WinRenderClient {
        val client: MemorySegment = initialized(spec, signal as EventSignal?)
        return try {
            WasapiRenderClient(client, service(client, "F294ACFC-3146-4483-A7BF-ADDCA7C260E2"), spec)
        } catch (error: DesktopAudioException) {
            release(client)
            throw error
        }
    }

    /** A client ready to start; [onRaw], when given, asks for a raw stream and says whether the device took that. */
    private fun initialized(
        spec: WinClientSpec,
        signal: EventSignal?,
        onRaw: ((Boolean) -> Unit)? = null,
    ): MemorySegment {
        Win32.initialize()
        return Arena.ofConfined().use { arena ->
            val source: WinSource = spec.source
            val client: MemorySegment = when (source) {
                is WinSource.Endpoint -> {
                    val device: MemorySegment = device(arena, source.id)
                    try {
                        activate(arena, device).also { client ->
                            onRaw?.invoke(rawSupported(arena, device) && requestRaw(arena, client))
                        }
                    } finally {
                        release(device)
                    }
                }
                is WinSource.Process -> processClient(arena, source.pid)
            }
            try {
                var flags: Int = AUTO_CONVERT or SRC_DEFAULT_QUALITY
                if (source is WinSource.Process || source is WinSource.Endpoint && source.loopback) {
                    flags = flags or LOOPBACK
                }
                if (signal != null) flags = flags or EVENT_CALLBACK
                val duration: Long = spec.bufferFrames * HNS_PER_SECOND / spec.sampleRate
                check(comCall(client, 3, SHARED, flags, duration, 0L, format(arena, spec), NULL))
                if (signal != null) check(comCall(client, 13, signal.handle))
                // Refused by nothing that matters: the stream then ducks as it would have.
                if (!spec.conversation) withSession(arena, client) { setDuckingPreference(it) }
                client
            } catch (error: DesktopAudioException) {
                release(client)
                throw error
            }
        }
    }

    // PKEY_Devices_AudioDevice_RawProcessingSupported.
    private fun rawSupported(arena: Arena, device: MemorySegment): Boolean {
        val store: MemorySegment = arena.out()
        if (comCall(device, 4, STGM_READ, store) < 0) return false
        val properties: MemorySegment = store.pointer()
        try {
            val value: MemorySegment = property(arena, properties, "8943b373-388c-4395-b557-bc6dbaffafdb", 2)
                ?: return false
            return value.get(SHORT, 0) == VT_BOOL_PROPERTY && value.get(SHORT, 8).toInt() != 0
        } finally {
            release(properties)
        }
    }

    private fun requestRaw(arena: Arena, client: MemorySegment): Boolean =
        setClientProperties(arena, client, STREAM_RAW) >= 0

    // IAudioClient2::SetClientProperties, before Initialize; the HRESULT.
    private fun setClientProperties(arena: Arena, client: MemorySegment, options: Int): Int {
        val out: MemorySegment = arena.out()
        val queried: Int = comCall(client, 0, arena.guid("726778CD-F60A-4eda-82DE-E47610CD78AA"), out)
        if (queried < 0) return queried
        val second: MemorySegment = out.pointer()
        try {
            val properties: MemorySegment = arena.allocate(16, 4) // AudioClientProperties
            properties.set(INT, 0, 16)
            properties.set(INT, 4, 0) // not offloaded
            properties.set(INT, 8, CATEGORY_OTHER)
            properties.set(INT, 12, options)
            return comCall(second, 16, properties)
        } finally {
            release(second)
        }
    }

    /**
     * Runs [block] on the `IAudioSessionControl2` of an initialized [client] and returns its answer, or the `HRESULT`
     * that refused the interface.
     */
    private fun withSession(arena: Arena, client: MemorySegment, block: (MemorySegment) -> Int): Int {
        val out: MemorySegment = arena.out()
        val served: Int = comCall(client, 14, arena.guid("f4b1a599-7266-4319-a8ca-e70acb11e8cd"), out)
        if (served < 0) return served
        val session: MemorySegment = out.pointer()
        try {
            val second: MemorySegment = arena.out()
            val queried: Int = comCall(session, 0, arena.guid("bfb7ff88-7239-4fc9-8fa2-07c950be9c6d"), second)
            if (queried < 0) return queried
            val extended: MemorySegment = second.pointer()
            try {
                return block(extended)
            } finally {
                release(extended)
            }
        } finally {
            release(session)
        }
    }

    // IAudioSessionControl2::SetDuckingPreference(TRUE): opt out. Slot 16: after IAudioSessionControl's twelve come
    // GetSessionIdentifier, GetSessionInstanceIdentifier, GetProcessId and IsSystemSoundsSession.
    private fun setDuckingPreference(session: MemorySegment): Int = comCall(session, 16, 1)

    /**
     * For the binding's test, on a stream of the output [id] that is never started: the process id its session reports
     * (`GetProcessId`, two slots before `SetDuckingPreference`) and the `HRESULT` of the opt-out.
     */
    internal fun duckingOptOutResult(id: String, sampleRate: Int, channelCount: Int): Pair<Long, Int> = com.run {
        val client: MemorySegment = initialized(
            WinClientSpec(WinSource.Endpoint(id), false, sampleRate, channelCount, sampleRate / 10),
            signal = null,
        )
        try {
            Arena.ofConfined().use { arena ->
                val process: MemorySegment = arena.allocate(INT)
                check(withSession(arena, client) { comCall(it, 14, process) })
                process.get(INT, 0).toLong() to withSession(arena, client) { setDuckingPreference(it) }
            }
        } finally {
            release(client)
        }
    }

    /**
     * What setting the client properties with [raw] on a client of the device [id] answers, whatever the device says
     * it supports: an `HRESULT`.
     */
    internal fun clientPropertiesResult(id: String, raw: Boolean): Int = com.run {
        Win32.initialize()
        Arena.ofConfined().use { arena ->
            val device: MemorySegment = device(arena, id)
            val client: MemorySegment = try {
                activate(arena, device)
            } finally {
                release(device)
            }
            try {
                setClientProperties(arena, client, if (raw) STREAM_RAW else 0)
            } finally {
                release(client)
            }
        }
    }

    private fun format(arena: Arena, spec: WinClientSpec): MemorySegment {
        val extensible: Boolean = spec.channelCount > 2
        val format: MemorySegment = arena.allocate(40, 8)
        val frameBytes: Int = spec.channelCount * Float.SIZE_BYTES
        val tag: Int = if (extensible) WAVE_FORMAT_EXTENSIBLE else WAVE_FORMAT_IEEE_FLOAT
        format.set(ValueLayout.JAVA_SHORT_UNALIGNED, 0, tag.toShort())
        format.set(ValueLayout.JAVA_SHORT_UNALIGNED, 2, spec.channelCount.toShort())
        format.set(ValueLayout.JAVA_INT_UNALIGNED, 4, spec.sampleRate)
        format.set(ValueLayout.JAVA_INT_UNALIGNED, 8, spec.sampleRate * frameBytes)
        format.set(ValueLayout.JAVA_SHORT_UNALIGNED, 12, frameBytes.toShort())
        format.set(ValueLayout.JAVA_SHORT_UNALIGNED, 14, 32)
        format.set(ValueLayout.JAVA_SHORT_UNALIGNED, 16, if (extensible) 22 else 0)
        if (extensible) {
            format.set(ValueLayout.JAVA_SHORT_UNALIGNED, 18, 32)
            format.set(ValueLayout.JAVA_INT_UNALIGNED, 20, speakerMask(spec.channelCount))
            MemorySegment.copy(arena.guid("00000003-0000-0010-8000-00aa00389b71"), 0, format, 24, 16)
        }
        return format
    }

    private fun processClient(arena: Arena, pid: Long): MemorySegment {
        val activation: MemorySegment = arena.allocate(12, 4)
        activation.set(INT, 0, ACTIVATION_PROCESS_LOOPBACK)
        activation.set(INT, 4, pid.toInt())
        activation.set(INT, 8, INCLUDE_PROCESS_TREE)
        val variant: MemorySegment = arena.allocate(PROPVARIANT_BYTES, 8)
        variant.set(SHORT, 0, VT_BLOB)
        variant.set(INT, 8, activation.byteSize().toInt())
        variant.set(PTR, 16, activation)
        val handler: ActivationHandler = Activation.slots.take()
        val operation: MemorySegment = arena.out()
        val started: Int = Win32.activate(
            arena.wide("VAD\\Process_Loopback"),
            arena.guid(IID_AUDIO_CLIENT),
            variant,
            handler.pointer,
            operation,
        )
        if (started < 0) Activation.slots.recycle(handler) // no completion will come
        check(started)
        val pending: MemorySegment = operation.pointer()
        try {
            if (Win32.await(handler.event, ACTIVATION_LIMIT_MILLIS) != 0) {
                // The completion takes care of a result that comes now.
                if (Activation.slots.abandon(handler)) throw DesktopAudioException(DesktopAudioError.FAILED)
                Win32.await(handler.event, 0) // it arrived at the last moment: leave the event unset
            }
            Activation.slots.recycle(handler)
            val result: MemorySegment = arena.allocate(INT)
            val activated: MemorySegment = arena.out()
            check(comCall(pending, 3, result, activated))
            check(result.get(INT, 0))
            return activated.pointer()
        } finally {
            release(pending)
        }
    }

    private fun service(client: MemorySegment, interfaceId: String): MemorySegment = Arena.ofConfined().use { arena ->
        val out: MemorySegment = arena.out()
        check(comCall(client, 14, arena.guid(interfaceId), out))
        out.pointer()
    }

    override fun hasVoiceCapture(): Boolean = com.run { voice.present() }

    override fun microphonePermission(): DesktopPermission {
        val user: String? = Win32.registryText(HKEY_CURRENT_USER, CONSENT, "Value")
        return consent(
            machine = Win32.registryText(HKEY_LOCAL_MACHINE, CONSENT, "Value"),
            user = user,
            desktopApps = Win32.registryText(HKEY_CURRENT_USER, "$CONSENT\\NonPackaged", "Value"),
        )
    }

    override fun osBuild(): Int = Win32.registryText(
        HKEY_LOCAL_MACHINE,
        "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion",
        "CurrentBuildNumber",
    )?.toIntOrNull() ?: 0

    override fun hasAacEncoder(): Boolean = com.run { aacEncoderPresent() }

    override fun createAacFile(path: String, sampleRate: Int, channelCount: Int, bytesPerSecond: Int): WinAacFile =
        com.run { openAacFile(path, sampleRate, channelCount, bytesPerSecond) }

    private companion object {
        /** What a raw stream has no processing of. */
        private val RAW_PROCESSING: Map<DesktopVoiceFeature, Boolean> = mapOf(
            DesktopVoiceFeature.NOISE_SUPPRESSION to false,
            DesktopVoiceFeature.ECHO_CANCELLATION to false,
            DesktopVoiceFeature.GAIN_CONTROL to false,
        )
        private const val IID_AUDIO_CLIENT: String = "1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"
    }
}

/** A switch that says "Deny" at any level refuses; only the user's own "Allow" is a grant. */
internal fun consent(machine: String?, user: String?, desktopApps: String?): DesktopPermission {
    val denied: Boolean = listOf(machine, user, desktopApps).any { it.equals("Deny", ignoreCase = true) }
    return when {
        denied -> DesktopPermission.DENIED
        user.equals("Allow", ignoreCase = true) -> DesktopPermission.GRANTED
        else -> DesktopPermission.UNKNOWN
    }
}

/** The `KSAUDIO_SPEAKER_*` positions for more than two channels, 0 (none) for a count without a usual layout. */
internal fun speakerMask(channels: Int): Int = when (channels) {
    3 -> 0x7
    4 -> 0x33
    5 -> 0x37
    6 -> 0x3F
    7 -> 0x13F
    8 -> 0x63F
    else -> 0
}

/**
 * From the bus that found the device, the form factor of the endpoint (`EndpointFormFactor`) and whether the device is
 * part of the machine. A microphone on a combo jack reports the form of a microphone, so it counts as built in.
 */
internal fun windowsDeviceKind(
    enumeratorName: String?,
    formFactor: Int?,
    input: Boolean,
    inMachine: Boolean = false,
): DesktopDeviceKind {
    val bus: String = enumeratorName.orEmpty().uppercase(Locale.ROOT)
    return when {
        bus.startsWith("BTH") -> DesktopDeviceKind.BLUETOOTH
        bus == "USB" -> DesktopDeviceKind.USB
        // Drivers installed by hand sit in the machine's container too; only `SWD` is also used by real hardware.
        bus == "ROOT" || bus == "SW" || bus == "SWD" && !inMachine -> DesktopDeviceKind.VIRTUAL
        formFactor == 2 && input -> DesktopDeviceKind.LINE_IN
        !inMachine && bus != "HDAUDIO" && bus != "INTELAUDIO" -> DesktopDeviceKind.UNKNOWN
        formFactor == 3 || formFactor == 5 -> DesktopDeviceKind.WIRED
        formFactor == 1 || formFactor == 4 -> DesktopDeviceKind.BUILT_IN
        else -> DesktopDeviceKind.UNKNOWN
    }
}

private class WasapiCaptureClient(
    private val client: MemorySegment,
    private val capture: MemorySegment,
    spec: WinClientSpec,
    private val applied: Map<DesktopVoiceFeature, Boolean>,
) : WinCaptureClient {
    override val sampleRate: Int = spec.sampleRate
    override val channelCount: Int = spec.channelCount
    private val ofProcess: Boolean = spec.source is WinSource.Process

    private val arena: Arena = Arena.ofShared()
    private val data: MemorySegment = arena.allocate(PTR)
    private val frames: MemorySegment = arena.allocate(INT)
    private val flags: MemorySegment = arena.allocate(INT)
    private val position: MemorySegment = arena.allocate(LONG)
    private val time: MemorySegment = arena.allocate(LONG)
    private var silence: MemorySegment = arena.allocate(4)

    override fun applied(): Map<DesktopVoiceFeature, Boolean> = applied

    override fun start() {
        check(comCall(client, 10), opening = false)
    }

    override fun stop() {
        comCall(client, 11)
    }

    override fun reset() {
        if (ofProcess) {
            // A process loopback client that was reset delivers nothing any more, so what waits is read and dropped.
            try {
                read { _, _, _, _, _ -> true }
            } catch (_: DesktopAudioException) {
                // What is left is only old sound, not a reason to fail.
            }
        } else {
            comCall(client, 12)
        }
    }

    override fun read(packets: WinPackets) {
        while (true) {
            check(comCall(capture, 5, frames), opening = false)
            if (frames.get(INT, 0) == 0) return
            check(comCall(capture, 3, data, frames, flags, position, time), opening = false)
            val count: Int = frames.get(INT, 0)
            val bits: Int = flags.get(INT, 0)
            val bytes: Long = count.toLong() * channelCount * Float.SIZE_BYTES
            val samples: MemorySegment = if (bits and BUFFER_SILENT != 0) {
                zeros(bytes)
            } else {
                data.pointer().reinterpret(bytes)
            }
            val more: Boolean = try {
                packets.packet(
                    samples = samples,
                    frames = count,
                    // The performance counter in 100 ns units, which is what System.nanoTime counts on Windows.
                    timeNanos = if (bits and BUFFER_TIMESTAMP_ERROR != 0) null else time.get(LONG, 0) * NANOS_PER_HNS,
                    devicePosition = position.get(LONG, 0),
                    discontinuity = bits and BUFFER_DISCONTINUITY != 0,
                )
            } finally {
                comCall(capture, 4, count)
            }
            if (!more) return
        }
    }

    private fun zeros(bytes: Long): MemorySegment {
        if (silence.byteSize() < bytes) silence = arena.allocate(bytes, 4)
        return silence.asSlice(0, bytes)
    }

    override fun dispose() {
        release(capture)
        release(client)
        arena.close()
    }
}

private class WasapiRenderClient(
    private val client: MemorySegment,
    private val render: MemorySegment,
    spec: WinClientSpec,
) : WinRenderClient {
    override val sampleRate: Int = spec.sampleRate
    override val channelCount: Int = spec.channelCount
    override val bufferFrames: Int
    override val latencyFrames: Long

    private val arena: Arena = Arena.ofShared()
    private val number: MemorySegment = arena.allocate(LONG)
    private val data: MemorySegment = arena.allocate(PTR)

    init {
        check(comCall(client, 4, number))
        bufferFrames = number.get(INT, 0)
        latencyFrames = if (comCall(client, 5, number) >= 0) number.get(LONG, 0) * sampleRate / HNS_PER_SECOND else 0L
    }

    override fun start() {
        check(comCall(client, 10), opening = false)
    }

    override fun stop() {
        comCall(client, 11)
    }

    override fun queuedFrames(): Int {
        check(comCall(client, 6, number), opening = false)
        return number.get(INT, 0)
    }

    override fun write(samples: FloatArray, frames: Int) {
        check(comCall(render, 3, frames, data), opening = false)
        val bytes: Long = frames.toLong() * channelCount * Float.SIZE_BYTES
        MemorySegment.copy(
            samples, 0, data.pointer().reinterpret(bytes), ValueLayout.JAVA_FLOAT_UNALIGNED, 0, frames * channelCount,
        )
        check(comCall(render, 4, frames, 0), opening = false)
    }

    override fun reset() {
        check(comCall(client, 12), opening = false)
    }

    override fun dispose() {
        release(render)
        release(client)
        arena.close()
    }
}
