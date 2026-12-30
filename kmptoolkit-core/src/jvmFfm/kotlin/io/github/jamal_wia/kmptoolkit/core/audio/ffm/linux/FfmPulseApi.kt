package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac.NATIVE_LINKER
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_FLOAT
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/** A server that starts on demand is started, as any other client does; `client.conf` can forbid it. */
private const val CONTEXT_NOFLAGS: Int = 0
private const val CONTEXT_READY: Int = 4
private const val CONTEXT_FAILED: Int = 5
private const val CONTEXT_TERMINATED: Int = 6

private const val STREAM_READY: Int = 2
private const val STREAM_FAILED: Int = 3
private const val STREAM_TERMINATED: Int = 4

private const val OPERATION_RUNNING: Int = 0

private const val SAMPLE_FLOAT32LE: Int = 5

private const val FLAG_START_CORKED: Int = 0x0001
private const val FLAG_INTERPOLATE_TIMING: Int = 0x0002
private const val FLAG_AUTO_TIMING_UPDATE: Int = 0x0008
private const val FLAG_NO_REMAP_CHANNELS: Int = 0x0010
private const val FLAG_NO_REMIX_CHANNELS: Int = 0x0020
private const val FLAG_DONT_MOVE: Int = 0x0200
private const val FLAG_ADJUST_LATENCY: Int = 0x2000

private const val ERROR_ACCESS: Int = 1
private const val ERROR_INVALID: Int = 3
private const val ERROR_NOENTITY: Int = 5
private const val ERROR_NOTSUPPORTED: Int = 19
private const val ERROR_BUSY: Int = 26

/** A playback keeps this many blocks queued at the server. */
private const val RENDER_BLOCKS: Int = 3

/** A server that does not answer within this is taken as absent. */
private const val ANSWER_NANOS: Long = 5_000_000_000L
private const val WAIT_SLICE_MILLIS: Int = 100
private const val MICROS_PER_MILLI: Int = 1_000

/** `size_t` of -1, what the library returns for a failed size query. */
private const val SIZE_FAILED: Long = -1L

private const val UNSET: Int = -1

private fun nodeOffset(vararg path: String): Long = PulseLayouts.offset(PulseLayouts.NODE_INFO, *path)

private fun portOffset(member: String): Long = PulseLayouts.offset(PulseLayouts.PORT_INFO, member)

private fun serverOffset(member: String): Long = PulseLayouts.offset(PulseLayouts.SERVER_INFO, member)

/**
 * The functions of `libpulse.so.0` that are used.
 *
 * @throws IllegalArgumentException when the library is missing or the process is not 64-bit little-endian.
 */
internal class PulseLibrary {
    private val lookup: SymbolLookup = run {
        PulseLayouts.requireSupported()
        SymbolLookup.libraryLookup("libpulse.so.0", Arena.global())
    }

    private fun call(name: String, result: MemoryLayout, vararg arguments: MemoryLayout): MethodHandle =
        NATIVE_LINKER.downcallHandle(symbol(name), FunctionDescriptor.of(result, *arguments))

    private fun run(name: String, vararg arguments: MemoryLayout): MethodHandle =
        NATIVE_LINKER.downcallHandle(symbol(name), FunctionDescriptor.ofVoid(*arguments))

    private fun symbol(name: String): MemorySegment =
        lookup.find(name).orElseThrow { NoSuchElementException("no symbol $name") }

    val mainloopNew = call("pa_mainloop_new", ADDRESS)
    val mainloopGetApi = call("pa_mainloop_get_api", ADDRESS, ADDRESS)
    val mainloopPrepare = call("pa_mainloop_prepare", JAVA_INT, ADDRESS, JAVA_INT)
    val mainloopPoll = call("pa_mainloop_poll", JAVA_INT, ADDRESS)
    val mainloopDispatch = call("pa_mainloop_dispatch", JAVA_INT, ADDRESS)
    val mainloopWakeup = run("pa_mainloop_wakeup", ADDRESS)
    val mainloopFree = run("pa_mainloop_free", ADDRESS)

    val contextNewWithProplist = call("pa_context_new_with_proplist", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val proplistNew = call("pa_proplist_new", ADDRESS)
    val proplistSets = call("pa_proplist_sets", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    val proplistFree = run("pa_proplist_free", ADDRESS)
    val contextConnect = call("pa_context_connect", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS)
    val contextGetState = call("pa_context_get_state", JAVA_INT, ADDRESS)
    val contextErrno = call("pa_context_errno", JAVA_INT, ADDRESS)
    val contextDisconnect = run("pa_context_disconnect", ADDRESS)
    val contextUnref = run("pa_context_unref", ADDRESS)
    val contextSinkList = call("pa_context_get_sink_info_list", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val contextSourceList = call("pa_context_get_source_info_list", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val contextSinkByName =
        call("pa_context_get_sink_info_by_name", ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val contextSourceByName =
        call("pa_context_get_source_info_by_name", ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val contextServerInfo = call("pa_context_get_server_info", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val operationGetState = call("pa_operation_get_state", JAVA_INT, ADDRESS)
    val operationUnref = run("pa_operation_unref", ADDRESS)
    val proplistGets = call("pa_proplist_gets", ADDRESS, ADDRESS, ADDRESS)

    val streamNew = call("pa_stream_new", ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val streamConnectRecord = call("pa_stream_connect_record", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT)
    val streamConnectPlayback =
        call("pa_stream_connect_playback", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
    val streamGetState = call("pa_stream_get_state", JAVA_INT, ADDRESS)
    val streamGetDeviceName = call("pa_stream_get_device_name", ADDRESS, ADDRESS)
    val streamPeek = call("pa_stream_peek", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    val streamDrop = call("pa_stream_drop", JAVA_INT, ADDRESS)
    val streamWritableSize = call("pa_stream_writable_size", JAVA_LONG, ADDRESS)
    val streamWrite = call("pa_stream_write", JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT)
    val streamGetLatency = call("pa_stream_get_latency", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    val streamCork = call("pa_stream_cork", ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
    val streamFlush = call("pa_stream_flush", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val streamDisconnect = call("pa_stream_disconnect", JAVA_INT, ADDRESS)
    val streamUnref = run("pa_stream_unref", ADDRESS)
}

private fun failure(code: Int): DesktopAudioException = DesktopAudioException(
    when (code) {
        ERROR_ACCESS -> DesktopAudioError.PERMISSION_DENIED
        ERROR_NOENTITY -> DesktopAudioError.DEVICE_NOT_FOUND
        ERROR_INVALID, ERROR_NOTSUPPORTED -> DesktopAudioError.UNSUPPORTED_FORMAT
        ERROR_BUSY -> DesktopAudioError.BUSY
        else -> DesktopAudioError.FAILED
    },
    platformCode = code.toLong(),
)

/** Whatever the binding throws leaves the seam as the one declared exception. */
private fun <T> declared(block: () -> T): T = try {
    block()
} catch (error: DesktopAudioException) {
    throw error
} catch (error: Throwable) {
    throw DesktopAudioException(DesktopAudioError.FAILED, error)
}

private fun string(pointer: MemorySegment): String? =
    if (pointer == MemorySegment.NULL) null else pointer.reinterpret(Long.MAX_VALUE).getString(0)

/** A mainloop with a context connected to the server. Confined to one thread, [wake] excepted. */
private class PulseConnection(private val pa: PulseLibrary, name: String, role: String? = null) {
    private val loop: MemorySegment = pa.mainloopNew.invokeWithArguments() as MemorySegment
    val context: MemorySegment

    init {
        if (loop == MemorySegment.NULL) throw DesktopAudioException(DesktopAudioError.FAILED)
        context = newContext(name, role)
        if (context == MemorySegment.NULL) {
            pa.mainloopFree.invokeWithArguments(loop)
            throw DesktopAudioException(DesktopAudioError.FAILED)
        }
        var connected = false
        try {
            connect()
            connected = true
        } finally {
            if (!connected) dispose()
        }
    }

    /** A context that tells the server [name], which is how it remembers the volume and device of the application. */
    private fun newContext(name: String, role: String?): MemorySegment = Arena.ofConfined().use { arena ->
        val properties = pa.proplistNew.invokeWithArguments() as MemorySegment
        try {
            listOf("application.id" to name, "media.role" to role).forEach { (key, value) ->
                if (value != null) {
                    pa.proplistSets.invokeWithArguments(
                        properties, arena.allocateFrom(key), arena.allocateFrom(value),
                    )
                }
            }
            pa.contextNewWithProplist.invokeWithArguments(
                pa.mainloopGetApi.invokeWithArguments(loop), arena.allocateFrom(name), properties,
            ) as MemorySegment
        } finally {
            pa.proplistFree.invokeWithArguments(properties)
        }
    }

    private fun connect() {
        val started = pa.contextConnect.invokeWithArguments(
            context, MemorySegment.NULL, CONTEXT_NOFLAGS, MemorySegment.NULL,
        ) as Int
        if (started < 0) throw failure(errno())
        await { contextState() == CONTEXT_READY }
    }

    private fun contextState(): Int = pa.contextGetState.invokeWithArguments(context) as Int

    fun errno(): Int = pa.contextErrno.invokeWithArguments(context) as Int

    fun dead(): Boolean = contextState().let { it == CONTEXT_FAILED || it == CONTEXT_TERMINATED }

    fun iterate(timeoutMillis: Int) {
        if (pa.mainloopPrepare.invokeWithArguments(loop, timeoutMillis * MICROS_PER_MILLI) as Int != 0) return
        if ((pa.mainloopPoll.invokeWithArguments(loop) as Int) < 0) return
        pa.mainloopDispatch.invokeWithArguments(loop)
    }

    /** Runs the loop until [done]. @throws DesktopAudioException when the connection dies or nothing answers. */
    fun await(done: () -> Boolean) {
        val deadline: Long = System.nanoTime() + ANSWER_NANOS
        while (!done()) {
            if (dead()) throw failure(errno())
            if (System.nanoTime() - deadline > 0) throw DesktopAudioException(DesktopAudioError.FAILED)
            iterate(WAIT_SLICE_MILLIS)
        }
    }

    /** Waits for an operation the server was asked for, and frees it. */
    fun finish(operation: MemorySegment) {
        if (operation == MemorySegment.NULL) throw failure(errno())
        try {
            await { pa.operationGetState.invokeWithArguments(operation) as Int != OPERATION_RUNNING }
        } finally {
            pa.operationUnref.invokeWithArguments(operation)
        }
    }

    fun wake() {
        pa.mainloopWakeup.invokeWithArguments(loop)
    }

    fun dispose() {
        pa.contextDisconnect.invokeWithArguments(context)
        pa.contextUnref.invokeWithArguments(context)
        pa.mainloopFree.invokeWithArguments(loop)
    }
}

/** What an info callback hands its structure to. */
private fun interface InfoHandler {
    fun handle(info: MemorySegment)
}

private object InfoUpcalls {
    @JvmStatic
    @Suppress("unused", "UNUSED_PARAMETER")
    fun list(handler: InfoHandler, context: MemorySegment, info: MemorySegment, end: Int, userdata: MemorySegment) {
        try {
            if (end == 0 && info != MemorySegment.NULL) handler.handle(info)
        } catch (_: Throwable) {
            // A Throwable that escapes an upcall ends the process.
        }
    }

    @JvmStatic
    @Suppress("unused", "UNUSED_PARAMETER")
    fun single(handler: InfoHandler, context: MemorySegment, info: MemorySegment, userdata: MemorySegment) {
        try {
            if (info != MemorySegment.NULL) handler.handle(info)
        } catch (_: Throwable) {
            // As above.
        }
    }

    /** `pa_sink_info_cb_t` and `pa_source_info_cb_t`. */
    fun listStub(arena: Arena, handler: InfoHandler): MemorySegment {
        val method: MethodHandle = MethodHandles.lookup().findStatic(
            InfoUpcalls::class.java,
            "list",
            MethodType.methodType(
                Void.TYPE, InfoHandler::class.java, MemorySegment::class.java, MemorySegment::class.java,
                Int::class.javaPrimitiveType, MemorySegment::class.java,
            ),
        ).bindTo(handler)
        return NATIVE_LINKER.upcallStub(method, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS), arena)
    }

    /** `pa_server_info_cb_t`. */
    fun singleStub(arena: Arena, handler: InfoHandler): MemorySegment {
        val method: MethodHandle = MethodHandles.lookup().findStatic(
            InfoUpcalls::class.java,
            "single",
            MethodType.methodType(
                Void.TYPE, InfoHandler::class.java, MemorySegment::class.java, MemorySegment::class.java,
                MemorySegment::class.java,
            ),
        ).bindTo(handler)
        return NATIVE_LINKER.upcallStub(method, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS), arena)
    }
}

/** Reads a `pa_sink_info` or `pa_source_info` the library hands to a callback. */
internal class PulseNodeReader(private val pa: PulseLibrary) {
    fun node(raw: MemorySegment, isSink: Boolean): PulseNode {
        val info: MemorySegment = raw.reinterpret(PulseLayouts.NODE_INFO.byteSize())
        val properties: MemorySegment = info.get(ADDRESS, nodeOffset("proplist"))
        // At the same place a sink has its monitor source and a source the sink it monitors (-1: none).
        val relatedIndex: Int = info.get(JAVA_INT, nodeOffset("related_index"))
        val relatedName: String? = string(info.get(ADDRESS, nodeOffset("related_name")))
        val port: MemorySegment? = port(info)
        return PulseNode(
            name = string(info.get(ADDRESS, nodeOffset("name"))).orEmpty(),
            description = string(info.get(ADDRESS, nodeOffset("description"))).orEmpty(),
            isSink = isSink,
            isMonitor = !isSink && relatedIndex != UNSET,
            monitorName = if (isSink) relatedName else null,
            sampleRate = info.get(JAVA_INT, nodeOffset("sample_spec", "rate")),
            channelCount = info.get(JAVA_BYTE, nodeOffset("sample_spec", "channels")).toInt(),
            bus = property(properties, "device.bus"),
            formFactor = property(properties, "device.form_factor"),
            deviceClass = property(properties, "device.class"),
            activePort = port?.let { string(it.get(ADDRESS, portOffset("name"))) },
            portAvailable = port?.get(JAVA_INT, portOffset("available")) ?: PORT_AVAILABLE_UNKNOWN,
            channelMap = channelMap(info),
        )
    }

    private fun channelMap(info: MemorySegment): IntArray {
        val count: Int = info.get(JAVA_BYTE, nodeOffset("channel_map", "channels")).toInt()
        val first: Long = nodeOffset("channel_map", "map")
        return IntArray(count.coerceIn(0, PulseLayouts.CHANNELS_MAX)) { info.get(JAVA_INT, first + it * 4L) }
    }

    private fun port(info: MemorySegment): MemorySegment? {
        val port: MemorySegment = info.get(ADDRESS, nodeOffset("active_port"))
        return if (port == MemorySegment.NULL) null else port.reinterpret(PulseLayouts.PORT_INFO.byteSize())
    }

    private fun property(properties: MemorySegment, key: String): String? = Arena.ofConfined().use { arena ->
        string(pa.proplistGets.invokeWithArguments(properties, arena.allocateFrom(key)) as MemorySegment)
    }
}

/**
 * [PulseApi] over `libpulse`, with the plain mainloop driven by the caller's thread and states polled, so the only
 * upcalls are the answers to the queries of [snapshot].
 *
 * The queries share one connection, kept while it serves; every stream has a connection of its own.
 */
internal class FfmPulseApi(
    private val pa: PulseLibrary = PulseLibrary(),
    private val applicationName: String = programName(),
) : PulseApi {

    private val queries: StateMachineLock = StateMachineLock()
    private val reader: PulseNodeReader = PulseNodeReader(pa)

    // Guarded by [queries].
    private var queryConnection: PulseConnection? = null

    override fun snapshot(): PulseSnapshot = declared {
        queries.exclusive {
            // A kept connection may have died with a restarted server; a fresh one answers for that.
            queryConnection?.let { kept -> answerOrDrop(kept) } ?: run {
                val fresh = PulseConnection(pa, applicationName)
                queryConnection = fresh
                answerOrDrop(fresh) ?: throw DesktopAudioException(DesktopAudioError.FAILED)
            }
        }
    }

    /** Queries lock held. `null` when [connection] failed, which also dropped it. */
    private fun answerOrDrop(connection: PulseConnection): PulseSnapshot? {
        var answered: PulseSnapshot? = null
        try {
            answered = query(connection)
        } catch (_: DesktopAudioException) {
            return null
        } finally {
            if (answered == null) {
                queryConnection = null
                connection.dispose()
            }
        }
        return answered
    }

    private fun query(connection: PulseConnection): PulseSnapshot {
        val nodes: MutableList<PulseNode> = mutableListOf()
        var defaultSink: String? = null
        var defaultSource: String? = null
        Arena.ofConfined().use { arena ->
            val server: MemorySegment = InfoUpcalls.singleStub(arena) { raw ->
                val info: MemorySegment = raw.reinterpret(PulseLayouts.SERVER_INFO.byteSize())
                defaultSink = string(info.get(ADDRESS, serverOffset("default_sink_name")))
                defaultSource = string(info.get(ADDRESS, serverOffset("default_source_name")))
            }
            val sinks: MemorySegment = InfoUpcalls.listStub(arena) { nodes += reader.node(it, isSink = true) }
            val sources: MemorySegment = InfoUpcalls.listStub(arena) { nodes += reader.node(it, isSink = false) }
            listOf(
                pa.contextServerInfo to server,
                pa.contextSinkList to sinks,
                pa.contextSourceList to sources,
            ).forEach { (query, callback) ->
                connection.finish(
                    query.invokeWithArguments(connection.context, callback, MemorySegment.NULL) as MemorySegment,
                )
            }
        }
        return PulseSnapshot(nodes, defaultSink, defaultSource)
    }

    override fun open(spec: PulseStreamSpec): PulseStream = declared {
        val connection = PulseConnection(pa, spec.name, spec.role)
        var opened: PulseStream? = null
        try {
            opened = FfmPulseStream(pa, connection, spec)
            opened
        } finally {
            if (opened == null) connection.dispose()
        }
    }
}

/** One stream on a connection of its own, so that one thread can drive both. */
private class FfmPulseStream(
    private val pa: PulseLibrary,
    private val connection: PulseConnection,
    spec: PulseStreamSpec,
) : PulseStream {

    // Shared: the stream is used by the opening, the stream and the closing thread, one after another.
    private val arena: Arena = Arena.ofShared()
    private val outgoing: MemorySegment =
        arena.allocate(JAVA_FLOAT, spec.framesPerBuffer.toLong() * spec.channelCount)
    private val dataPointer: MemorySegment = arena.allocate(ADDRESS)
    private val size: MemorySegment = arena.allocate(JAVA_LONG)
    private val latency: MemorySegment = arena.allocate(JAVA_LONG)
    private val negative: MemorySegment = arena.allocate(JAVA_INT)
    private val stream: MemorySegment

    private val isSink: Boolean = !spec.capture

    // Stream thread only: the answer of the last [node].
    private var looked: PulseNode? = null
    private val lookStub: MemorySegment

    init {
        val reader = PulseNodeReader(pa)
        lookStub = InfoUpcalls.listStub(arena) { looked = reader.node(it, isSink) }
        var created: MemorySegment? = null
        try {
            created = create(spec)
        } finally {
            if (created == null) arena.close()
        }
        stream = created
    }

    private fun create(spec: PulseStreamSpec): MemorySegment {
        val sampleSpec: MemorySegment = arena.allocate(PulseLayouts.SAMPLE_SPEC)
        val channelsAt: Long = PulseLayouts.offset(PulseLayouts.SAMPLE_SPEC, "channels")
        sampleSpec.set(JAVA_INT, PulseLayouts.offset(PulseLayouts.SAMPLE_SPEC, "format"), SAMPLE_FLOAT32LE)
        sampleSpec.set(JAVA_INT, PulseLayouts.offset(PulseLayouts.SAMPLE_SPEC, "rate"), spec.sampleRate)
        sampleSpec.set(JAVA_BYTE, channelsAt, spec.channelCount.toByte())
        val created = pa.streamNew.invokeWithArguments(
            connection.context, arena.allocateFrom(spec.name), sampleSpec, nativeMap(spec.channelMap),
        ) as MemorySegment
        if (created == MemorySegment.NULL) throw failure(connection.errno())
        var connected = false
        try {
            connect(created, spec)
            connected = true
        } finally {
            if (!connected) pa.streamUnref.invokeWithArguments(created)
        }
        return created
    }

    private fun nativeMap(positions: IntArray?): MemorySegment {
        if (positions == null) return MemorySegment.NULL
        val layout = PulseLayouts.CHANNEL_MAP
        val map: MemorySegment = arena.allocate(layout)
        map.set(JAVA_BYTE, PulseLayouts.offset(layout, "channels"), positions.size.toByte())
        val first: Long = PulseLayouts.offset(layout, "map")
        positions.forEachIndexed { index, position -> map.set(JAVA_INT, first + index * 4L, position) }
        return map
    }

    private fun connect(created: MemorySegment, spec: PulseStreamSpec) {
        val blockBytes: Int = spec.framesPerBuffer * spec.channelCount * Float.SIZE_BYTES
        val fragmentBytes: Int = spec.fragmentFrames * spec.channelCount * Float.SIZE_BYTES
        // All bits set, which is -1, leaves a member to the server.
        val attributes: MemorySegment = arena.allocate(PulseLayouts.BUFFER_ATTR)
        attributes.fill(0xFF.toByte())
        val member: String = if (spec.capture) "fragsize" else "tlength"
        val wanted: Int = if (spec.capture) fragmentBytes else blockBytes * RENDER_BLOCKS
        attributes.set(JAVA_INT, PulseLayouts.offset(PulseLayouts.BUFFER_ATTR, member), wanted)
        val flags: Int = FLAG_START_CORKED or FLAG_INTERPOLATE_TIMING or FLAG_AUTO_TIMING_UPDATE or
            FLAG_ADJUST_LATENCY or (if (spec.pinned) FLAG_DONT_MOVE else 0) or
            (if (spec.channelMap != null) FLAG_NO_REMAP_CHANNELS or FLAG_NO_REMIX_CHANNELS else 0)
        val device: MemorySegment = spec.device?.let { arena.allocateFrom(it) } ?: MemorySegment.NULL
        val result: Int = if (spec.capture) {
            pa.streamConnectRecord.invokeWithArguments(created, device, attributes, flags) as Int
        } else {
            pa.streamConnectPlayback.invokeWithArguments(
                created, device, attributes, flags, MemorySegment.NULL, MemorySegment.NULL,
            ) as Int
        }
        if (result < 0) throw failure(connection.errno())
        connection.await {
            when (state(created)) {
                STREAM_READY -> true
                STREAM_FAILED, STREAM_TERMINATED -> throw failure(connection.errno())
                else -> false
            }
        }
    }

    private fun state(of: MemorySegment): Int = pa.streamGetState.invokeWithArguments(of) as Int

    override val deviceName: String?
        get() = string(pa.streamGetDeviceName.invokeWithArguments(stream) as MemorySegment)

    override fun node(): PulseNode? {
        val name: String = deviceName ?: return null
        looked = null
        Arena.ofConfined().use { confined ->
            val query = if (isSink) pa.contextSinkByName else pa.contextSourceByName
            complete(
                query.invokeWithArguments(
                    connection.context, confined.allocateFrom(name), lookStub, MemorySegment.NULL,
                ) as MemorySegment,
            )
        }
        return looked
    }

    override fun iterate(timeoutMillis: Int): Int {
        connection.iterate(timeoutMillis)
        val state: Int = state(stream)
        if (!connection.dead() && state != STREAM_FAILED && state != STREAM_TERMINATED) return 0
        return errorCode()
    }

    private fun errorCode(): Int = when {
        connection.dead() -> PULSE_CONNECTION_TERMINATED
        else -> connection.errno().takeIf { it != 0 } ?: PULSE_STREAM_KILLED
    }

    override fun wake() = connection.wake()

    override fun cork(corked: Boolean) {
        complete(
            pa.streamCork.invokeWithArguments(stream, if (corked) 1 else 0, MemorySegment.NULL, MemorySegment.NULL)
                as MemorySegment,
        )
    }

    override fun flush() {
        complete(pa.streamFlush.invokeWithArguments(stream, MemorySegment.NULL, MemorySegment.NULL) as MemorySegment)
    }

    // A dead stream refuses; iterate() reports that, so nothing is thrown here.
    private fun complete(operation: MemorySegment) {
        try {
            connection.finish(operation)
        } catch (_: DesktopAudioException) {
            return
        }
    }

    override fun peek(): PulseFragment? {
        if ((pa.streamPeek.invokeWithArguments(stream, dataPointer, size) as Int) < 0) return null
        val bytes: Long = size.get(JAVA_LONG, 0)
        if (bytes <= 0L) return null
        // Read before the drop, while the fragment is still the one the latency is measured to.
        val age: Long? = latencyMicros()
        val data: MemorySegment = dataPointer.get(ADDRESS, 0)
        val count: Int = (bytes / Float.SIZE_BYTES).toInt()
        val samples: FloatArray? = if (data == MemorySegment.NULL) {
            null
        } else {
            data.reinterpret(bytes).toArray(JAVA_FLOAT.withByteAlignment(1))
        }
        pa.streamDrop.invokeWithArguments(stream)
        return PulseFragment(samples, count, age)
    }

    override fun writableSamples(): Int {
        val bytes = pa.streamWritableSize.invokeWithArguments(stream) as Long
        return if (bytes == SIZE_FAILED) 0 else (bytes / Float.SIZE_BYTES).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    override fun write(samples: FloatArray, count: Int): Int {
        MemorySegment.copy(samples, 0, outgoing, JAVA_FLOAT, 0, count)
        // No free callback: the library copies the data before it returns.
        val written = pa.streamWrite.invokeWithArguments(
            stream, outgoing, count.toLong() * Float.SIZE_BYTES, MemorySegment.NULL, 0L, 0,
        ) as Int
        return if (written < 0) errorCode() else 0
    }

    override fun latencyMicros(): Long? {
        if ((pa.streamGetLatency.invokeWithArguments(stream, latency, negative) as Int) < 0) return null
        return if (negative.get(JAVA_INT, 0) != 0) 0L else latency.get(JAVA_LONG, 0)
    }

    override fun dispose() {
        pa.streamDisconnect.invokeWithArguments(stream)
        pa.streamUnref.invokeWithArguments(stream)
        connection.dispose()
        arena.close()
    }
}
