package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Answers the queued rounds, then says there is nothing. */
private class FakeDmo : VoiceDmo {
    val calls: MutableList<String> = mutableListOf()
    val rounds: ArrayDeque<VoiceOutput> = ArrayDeque()
    var allocateResult: Int = 0

    override fun select(speaker: Int, microphone: Int): Int {
        calls.add("select $speaker $microphone")
        return 0
    }

    override fun allocate(): Int {
        calls.add("allocate")
        return allocateResult
    }

    override fun free() {
        calls.add("free")
    }

    override fun process(floats: MemorySegment): VoiceOutput = rounds.removeFirstOrNull() ?: VoiceOutput(0)

    override fun dispose() {
        calls.add("dispose")
    }
}

class WinVoiceCaptureTest {

    private val dmo = FakeDmo()
    private val client = VoiceCaptureClient(dmo, sampleRate = 16_000, applied = emptyMap())
    private val received: MutableList<Int> = mutableListOf()
    private val packets = WinPackets { _, frames, _, _, _ -> received.add(frames) }

    @Test
    fun theMicrophoneIsHeldOnlyFromStartToStop() {
        assertEquals(emptyList(), dmo.calls)

        client.start()
        client.stop()
        client.stop()
        client.start()
        client.dispose()

        assertEquals(listOf("allocate", "free", "allocate", "free", "dispose"), dmo.calls)
    }

    @Test
    fun theDspIsDrainedEveryTenMilliseconds() {
        assertEquals(10, client.pollMillis)
        client.dispose()
    }

    @Test
    fun theDevicesAreLookedUpAgainBeforeEveryStart() {
        var microphones: List<String> = listOf("other", "mic")
        var speakers: List<String> = listOf("speakers", "headset")
        val devices = VoiceDevices("mic") { input -> if (input) microphones else speakers }
        val named = VoiceCaptureClient(dmo, sampleRate = 16_000, applied = emptyMap(), devices = devices)

        named.listenTo("headset")
        named.start()
        named.stop()
        // A device plugged in comes first in the list.
        microphones = listOf("new", "other", "mic")
        speakers = listOf("headset")
        named.start()
        named.stop()
        microphones = listOf("new", "other")
        val error = assertFailsWith<DesktopAudioException> { named.start() }
        named.dispose()

        assertEquals(DesktopAudioError.DEVICE_LOST, error.error)
        assertEquals(listOf("select 1 1", "allocate", "free", "select 0 2", "allocate", "free", "dispose"), dmo.calls)
    }

    @Test
    fun aRefusedAllocationFailsTheStartAndLeavesNothingToFree() {
        dmo.allocateResult = AUDCLNT_E_DEVICE_IN_USE

        val error = assertFailsWith<DesktopAudioException> { client.start() }
        client.dispose()

        assertEquals(DesktopAudioError.BUSY, error.error)
        assertEquals(listOf("allocate", "dispose"), dmo.calls)
    }

    @Test
    fun roundsWithNothingToListenToAreNoSoundAndNoFailure() {
        client.start()
        repeat(5) { dmo.rounds.add(VoiceOutput(AEC_E_NO_ACTIVE_RENDER_STREAM)) }
        dmo.rounds.add(VoiceOutput(0, frames = 160, more = true))
        dmo.rounds.add(VoiceOutput(0, frames = 80))

        repeat(5) { client.read(packets) }
        assertEquals(emptyList(), received)
        client.read(packets)

        assertEquals(listOf(160, 80), received)
        client.dispose()
    }

    @Test
    fun anyOtherFailureOfTheProcessingEndsTheRead() {
        client.start()
        dmo.rounds.add(VoiceOutput(AUDCLNT_E_DEVICE_INVALIDATED))

        val error = assertFailsWith<DesktopAudioException> { client.read(packets) }

        assertEquals(DesktopAudioError.DEVICE_LOST, error.error)
        client.dispose()
    }

    @Test
    fun theOutputBufferAnswersForItsInterfacesAndForNoOther() {
        Arena.ofConfined().use { arena ->
            val buffer = MediaBuffer(arena, 16)
            val out: MemorySegment = arena.allocate(ValueLayout.ADDRESS)

            for (known: String in listOf(
                "00000000-0000-0000-C000-000000000046",
                "59eff8b9-938c-4a26-82f2-95cb84cdc837",
            )) {
                assertEquals(0, comCall(buffer.pointer, 0, arena.guid(known), out))
                assertEquals(buffer.pointer.address(), out.pointer().address())
            }
            assertEquals(E_NOINTERFACE, comCall(buffer.pointer, 0, arena.guid("94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90"), out))
            assertEquals(0L, out.pointer().address())
        }
    }
}
