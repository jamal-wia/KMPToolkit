package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import java.lang.foreign.MemoryLayout.paddingLayout
import java.lang.foreign.MemoryLayout.sequenceLayout
import java.lang.foreign.MemoryLayout.structLayout
import java.lang.foreign.StructLayout
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.ByteOrder

/**
 * The structures of `<pulse/...>` headers that are read or written, as laid out by a 64-bit C compiler. The members the
 * host does not use are declared too, so that the offsets come out of the declarations and not out of arithmetic.
 */
internal object PulseLayouts {

    /** `PA_CHANNELS_MAX`. */
    const val CHANNELS_MAX: Int = 32

    /**
     * Refuses a process the layouts and the native-endian float samples are not written for.
     *
     * @throws IllegalArgumentException on a 32-bit or big-endian process.
     */
    fun requireSupported(addressBytes: Long = ADDRESS.byteSize(), order: ByteOrder = ByteOrder.nativeOrder()) {
        require(addressBytes == 8L && order == ByteOrder.LITTLE_ENDIAN) {
            "the PulseAudio bindings are for 64-bit little-endian processes"
        }
    }

    val SAMPLE_SPEC: StructLayout = structLayout(
        JAVA_INT.withName("format"),
        JAVA_INT.withName("rate"),
        JAVA_BYTE.withName("channels"),
        paddingLayout(3),
    )

    val CHANNEL_MAP: StructLayout = structLayout(
        JAVA_BYTE.withName("channels"),
        paddingLayout(3),
        sequenceLayout(CHANNELS_MAX.toLong(), JAVA_INT).withName("map"),
    )

    private val CVOLUME: StructLayout = structLayout(
        JAVA_BYTE.withName("channels"),
        paddingLayout(3),
        sequenceLayout(CHANNELS_MAX.toLong(), JAVA_INT).withName("values"),
    )

    /**
     * `pa_sink_info` and `pa_source_info` up to the active port, where they agree: the related members are the
     * monitor source of a sink and the monitored sink of a source.
     */
    val NODE_INFO: StructLayout = structLayout(
        ADDRESS.withName("name"),
        JAVA_INT.withName("index"),
        paddingLayout(4),
        ADDRESS.withName("description"),
        SAMPLE_SPEC.withName("sample_spec"),
        CHANNEL_MAP.withName("channel_map"),
        JAVA_INT.withName("owner_module"),
        CVOLUME.withName("volume"),
        JAVA_INT.withName("mute"),
        JAVA_INT.withName("related_index"),
        ADDRESS.withName("related_name"),
        JAVA_LONG.withName("latency"),
        ADDRESS.withName("driver"),
        JAVA_INT.withName("flags"),
        paddingLayout(4),
        ADDRESS.withName("proplist"),
        JAVA_LONG.withName("configured_latency"),
        JAVA_INT.withName("base_volume"),
        JAVA_INT.withName("state"),
        JAVA_INT.withName("n_volume_steps"),
        JAVA_INT.withName("card"),
        JAVA_INT.withName("n_ports"),
        paddingLayout(4),
        ADDRESS.withName("ports"),
        ADDRESS.withName("active_port"),
    )

    /** `pa_sink_port_info` and `pa_source_port_info` up to whether the port is available. */
    val PORT_INFO: StructLayout = structLayout(
        ADDRESS.withName("name"),
        ADDRESS.withName("description"),
        JAVA_INT.withName("priority"),
        JAVA_INT.withName("available"),
    )

    /** `pa_server_info` up to the default source. */
    val SERVER_INFO: StructLayout = structLayout(
        ADDRESS.withName("user_name"),
        ADDRESS.withName("host_name"),
        ADDRESS.withName("server_version"),
        ADDRESS.withName("server_name"),
        SAMPLE_SPEC.withName("sample_spec"),
        paddingLayout(4),
        ADDRESS.withName("default_sink_name"),
        ADDRESS.withName("default_source_name"),
    )

    /** `pa_buffer_attr`: five `uint32_t`. */
    val BUFFER_ATTR: StructLayout = structLayout(
        JAVA_INT.withName("maxlength"),
        JAVA_INT.withName("tlength"),
        JAVA_INT.withName("prebuf"),
        JAVA_INT.withName("minreq"),
        JAVA_INT.withName("fragsize"),
    )

    /** The byte offset of the member reached by [path]. */
    fun offset(layout: MemoryLayout, vararg path: String): Long =
        layout.byteOffset(*path.map { groupElement(it) }.toTypedArray())
}
