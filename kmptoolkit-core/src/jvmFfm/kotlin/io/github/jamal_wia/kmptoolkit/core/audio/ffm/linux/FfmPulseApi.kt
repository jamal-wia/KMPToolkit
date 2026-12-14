package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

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

private const val CLIENT_NAME: String = "kmptoolkit"

private const val CONTEXT_NOAUTOSPAWN: Int = 1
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
private const val FLAG_DONT_MOVE: Int = 0x0200
private const val FLAG_ADJUST_LATENCY: Int = 0x2000

private const val ERROR_ACCESS: Int = 1
private const val ERROR_INVALID: Int = 3
private const val ERROR_NOENTITY: Int = 5
private const val ERROR_CONNECTIONTERMINATED: Int = 11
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

private const val NODE_INFO_BYTES: Long = 352L
private const val SERVER_INFO_BYTES: Long = 64L
private const val BUFFER_ATTR_BYTES: Long = 20L
private const val SAMPLE_SPEC_BYTES: Long = 12L

/** The functions of `libpulse.so.0` that are used. */
internal class PulseLibrary {
    private val lookup: SymbolLookup = SymbolLookup.libraryLookup("libpulse.so.0", Arena.global())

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

    val contextNew = call("pa_context_new", ADDRESS, ADDRESS, ADDRESS)
    val contextConnect = call("pa_context_connect", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS)
    val contextGetState = call("pa_context_get_state", JAVA_INT, ADDRESS)
    val contextErrno = call("pa_context_errno", JAVA_INT, ADDRESS)
    val contextDisconnect = run("pa_context_disconnect", ADDRESS)
    val contextUnref = run("pa_context_unref", ADDRESS)
    val contextSinkList = call("pa_context_get_sink_info_list", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
    val contextSourceList = call("pa_context_get_source_info_list", ADDRESS, ADDRESS, ADDRESS, ADDRESS)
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

private fun string(pointer: MemorySegment): String? =
    if (pointer == MemorySegment.NULL) null else pointer.reinterpret(Long.MAX_VALUE).getString(0)

/** A mainloop with a context connected to the server. Confined to one thread, [wake] excepted. */
private class PulseConnection(private val pa: PulseLibrary) {
    private val loop: MemorySegment = pa.mainloopNew.invokeWithArguments() as MemorySegment
    val context: MemorySegment

    init {
        if (loop == MemorySegment.NULL) throw DesktopAudioException(DesktopAudioError.FAILED)
        context = Arena.ofConfined().use { arena ->
            pa.contextNew.invokeWithArguments(
                pa.mainloopGetApi.invokeWithArguments(loop), arena.allocateFrom(CLIENT_NAME),
            ) as MemorySegment
        }
        if (context == MemorySegment.NULL) {
            pa.mainloopFree.invokeWithArguments(loop)
            throw DesktopAudioException(DesktopAudioError.FAILED)
        }
        try {
            connect()
        } catch (error: DesktopAudioException) {
            dispose()
            throw error
        }
    }

    private fun connect() {
        val started = pa.contextConnect.invokeWithArguments(
            context, MemorySegment.NULL, CONTEXT_NOAUTOSPAWN, MemorySegment.NULL,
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

/**
 * [PulseApi] over `libpulse`, with the plain mainloop driven by the caller's thread and states polled, so the only
 * upcalls are the answers to the queries of [snapshot].
 *
 * The offsets are those of the 64-bit layout of `pa_sink_info` and `pa_source_info`, which agree up to the property
 * list, and of `pa_server_info`.
 */
internal class FfmPulseApi(private val pa: PulseLibrary = PulseLibrary()) : PulseApi {

    override fun snapshot(): PulseSnapshot {
        val connection = PulseConnection(pa)
        try {
            val nodes: MutableList<PulseNode> = mutableListOf()
            var defaultSink: String? = null
            var defaultSource: String? = null
            Arena.ofConfined().use { arena ->
                val server: MemorySegment = InfoUpcalls.singleStub(arena) { raw ->
                    val info: MemorySegment = raw.reinterpret(SERVER_INFO_BYTES)
                    defaultSink = string(info.get(ADDRESS, 48))
                    defaultSource = string(info.get(ADDRESS, 56))
                }
                val sinks: MemorySegment = InfoUpcalls.listStub(arena) { nodes += node(it, isSink = true) }
                val sources: MemorySegment = InfoUpcalls.listStub(arena) { nodes += node(it, isSink = false) }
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
        } finally {
            connection.dispose()
        }
    }

    private fun node(raw: MemorySegment, isSink: Boolean): PulseNode {
        val info: MemorySegment = raw.reinterpret(NODE_INFO_BYTES)
        val properties: MemorySegment = info.get(ADDRESS, 344)
        // At the same place a sink has its monitor source and a source the sink it monitors (-1: none).
        val relatedIndex: Int = info.get(JAVA_INT, 308)
        val relatedName: String? = string(info.get(ADDRESS, 312))
        return PulseNode(
            name = string(info.get(ADDRESS, 0)).orEmpty(),
            description = string(info.get(ADDRESS, 16)).orEmpty(),
            isSink = isSink,
            isMonitor = !isSink && relatedIndex != -1,
            monitorName = if (isSink) relatedName else null,
            sampleRate = info.get(JAVA_INT, 28),
            channelCount = info.get(JAVA_BYTE, 32).toInt(),
            bus = property(properties, "device.bus"),
            formFactor = property(properties, "device.form_factor"),
            deviceClass = property(properties, "device.class"),
        )
    }

    private fun property(properties: MemorySegment, key: String): String? = Arena.ofConfined().use { arena ->
        string(pa.proplistGets.invokeWithArguments(properties, arena.allocateFrom(key)) as MemorySegment)
    }

    override fun open(spec: PulseStreamSpec): PulseStream {
        val connection = PulseConnection(pa)
        return try {
            FfmPulseStream(pa, connection, spec)
        } catch (error: DesktopAudioException) {
            connection.dispose()
            throw error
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

    init {
        var created: MemorySegment? = null
        try {
            created = create(spec)
        } finally {
            if (created == null) arena.close()
        }
        stream = created
    }

    private fun create(spec: PulseStreamSpec): MemorySegment {
        val sampleSpec: MemorySegment = arena.allocate(SAMPLE_SPEC_BYTES, 4)
        sampleSpec.set(JAVA_INT, 0, SAMPLE_FLOAT32LE)
        sampleSpec.set(JAVA_INT, 4, spec.sampleRate)
        sampleSpec.set(JAVA_BYTE, 8, spec.channelCount.toByte())
        val created = pa.streamNew.invokeWithArguments(
            connection.context, arena.allocateFrom(CLIENT_NAME), sampleSpec, MemorySegment.NULL,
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

    private fun connect(created: MemorySegment, spec: PulseStreamSpec) {
        val blockBytes: Int = spec.framesPerBuffer * spec.channelCount * Float.SIZE_BYTES
        // maxlength, tlength, prebuf, minreq, fragsize; -1 leaves one to the server.
        val attributes: MemorySegment = arena.allocate(BUFFER_ATTR_BYTES, 4)
        for (index: Int in 0 until 5) attributes.setAtIndex(JAVA_INT, index.toLong(), -1)
        if (spec.capture) {
            attributes.setAtIndex(JAVA_INT, 4, blockBytes)
        } else {
            attributes.setAtIndex(JAVA_INT, 1, blockBytes * RENDER_BLOCKS)
        }
        val flags: Int = FLAG_START_CORKED or FLAG_INTERPOLATE_TIMING or FLAG_AUTO_TIMING_UPDATE or
            FLAG_ADJUST_LATENCY or if (spec.pinned) FLAG_DONT_MOVE else 0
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

    override fun iterate(timeoutMillis: Int): Int {
        connection.iterate(timeoutMillis)
        val state: Int = state(stream)
        if (!connection.dead() && state != STREAM_FAILED && state != STREAM_TERMINATED) return 0
        return errorCode()
    }

    private fun errorCode(): Int = connection.errno().takeIf { it != 0 } ?: ERROR_CONNECTIONTERMINATED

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
