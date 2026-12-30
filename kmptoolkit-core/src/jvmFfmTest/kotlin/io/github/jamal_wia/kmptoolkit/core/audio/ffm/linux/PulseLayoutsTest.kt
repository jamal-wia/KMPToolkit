package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PulseLayoutsTest {

    private fun node(vararg path: String): Long = PulseLayouts.offset(PulseLayouts.NODE_INFO, *path)

    // The numbers follow the 64-bit C layout rules for the headers. A real PulseAudio server's answers, read at these
    // offsets on 2026-12-14, gave the right names, rates, monitors and properties.
    @Test
    fun theOffsetsAreThoseOfTheCompiledHeaders() {
        assertEquals(0L, node("name"))
        assertEquals(16L, node("description"))
        assertEquals(28L, node("sample_spec", "rate"))
        assertEquals(32L, node("sample_spec", "channels"))
        assertEquals(308L, node("related_index"))
        assertEquals(312L, node("related_name"))
        assertEquals(344L, node("proplist"))
        assertEquals(392L, node("active_port"))
        assertEquals(48L, PulseLayouts.offset(PulseLayouts.SERVER_INFO, "default_sink_name"))
        assertEquals(56L, PulseLayouts.offset(PulseLayouts.SERVER_INFO, "default_source_name"))
        assertEquals(12L, PulseLayouts.SAMPLE_SPEC.byteSize())
        assertEquals(20L, PulseLayouts.BUFFER_ATTR.byteSize())
        assertEquals(16L, PulseLayouts.offset(PulseLayouts.BUFFER_ATTR, "fragsize"))
        assertEquals(4L, PulseLayouts.offset(PulseLayouts.BUFFER_ATTR, "tlength"))
    }

    @Test
    fun aProcessTheBindingsAreNotWrittenForIsRefused() {
        PulseLayouts.requireSupported(8, ByteOrder.LITTLE_ENDIAN)

        assertFailsWith<IllegalArgumentException> { PulseLayouts.requireSupported(4, ByteOrder.LITTLE_ENDIAN) }
        assertFailsWith<IllegalArgumentException> { PulseLayouts.requireSupported(8, ByteOrder.BIG_ENDIAN) }
    }
}
