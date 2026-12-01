package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioRecorder
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.Foundation.NSUUID

/**
 * Breaker round 2 of group sync-1 (ticket 7.0.0, decision D-9): the fix of S1-1 in [AvAudioRecorderEngine]. The very
 * same listener instance set again must still get a fresh binding: the delegate of the first attachment reaches
 * nobody, the new one reports once ("Bound to this listener: a callback that outlives it ... is dropped").
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class AvAudioRecorderEngineSyncBreakerR2Test {

    private val engine = AvAudioRecorderEngine(delegateAccepts = { _, _ -> true })
    private val events: MutableList<EngineEvent> = mutableListOf()
    private val listener: (EngineEvent) -> Unit = { event: EngineEvent -> events += event }

    @AfterTest
    fun tearDown() {
        engine.release()
    }

    // An identity token for the delegate only: never prepared, so nothing is ever written at its URL, which is
    // therefore a bare relative name rather than a directory of the machine.
    private fun newRecorder(): AVAudioRecorder = memScoped {
        val errorRef = alloc<ObjCObjectVar<NSError?>>()
        val recorder = AVAudioRecorder(
            uRL = NSURL.fileURLWithPath("sync1-breaker-r2-" + NSUUID().UUIDString + ".m4a"),
            settings = mapOf<Any?, Any>(
                AVFormatIDKey to kAudioFormatMPEG4AAC,
                AVSampleRateKey to 44_100.0,
                AVNumberOfChannelsKey to 1,
            ),
            error = errorRef.ptr,
        )
        check(errorRef.value == null) { "test recorder: ${errorRef.value?.localizedDescription}" }
        recorder
    }

    /** Defect class: stale callback after a replacement by the same instance. Red if the binding is reused. */
    @Test
    fun `the same listener set again drops the first delegate and the new one reports once`() {
        engine.setEventListener(listener)
        val stale: RecorderDelegate = engine.recorderDelegate
        engine.setEventListener(listener)
        assertNotSame(stale, engine.recorderDelegate, "control: the second attachment made its own delegate")

        stale.audioRecorderDidFinishRecording(newRecorder(), successfully = false)
        assertTrue(events.isEmpty(), "the stale delegate reported: $events")

        engine.recorderDelegate.audioRecorderDidFinishRecording(newRecorder(), successfully = false)
        assertContentEquals(listOf<EngineEvent>(EngineEvent.Interrupted(InterruptionReason.EngineDied())), events.toList())
    }
}
