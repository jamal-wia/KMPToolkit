package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.numberWithUnsignedInteger

/**
 * Breaker round 1 of group sync-1 (ticket 7.0.0, the `@Volatile` replacement, plan rows AR-4/AR-5 and ruling 5 of
 * plans/volatile-replacement-rulings.md): the listener-equality trap of [AvAudioRecorderEngine]. A cell keeps the
 * instance it holds when an equal one is written; the engine must bind its observers and delegate to what the cell
 * holds (or events are dropped), and a delegate bound to the first attachment must reach nobody after the listener
 * is set again ("Bound to this listener: a callback that outlives it ... is dropped", `setEventListener`). The equal
 * listeners are instances of a `data class` implementing the function type, so their equality does not depend on
 * how a platform implements callable references.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class AvAudioRecorderEngineSyncBreakerR1Test {

    // The simulator cannot prepare an AVAudioRecorder, so the identity check of the delegate accepts every recorder;
    // what is attacked here is the listener check, not the recorder check.
    private val engine = AvAudioRecorderEngine(delegateAccepts = { _, _ -> true })
    private val events: MutableList<EngineEvent> = mutableListOf()

    /** Equal to every other `Sink` writing to the same list; distinct instances. */
    private data class Sink(val tag: String, val into: MutableList<EngineEvent>) : (EngineEvent) -> Unit {
        override fun invoke(event: EngineEvent) {
            into += event
        }
    }

    @AfterTest
    fun tearDown() {
        engine.release()
    }

    private fun equalPair(): Pair<Sink, Sink> {
        val first = Sink("sink", events)
        val second = Sink("sink", events)
        assertEquals(first, second, "control: the two listeners compare equal")
        assertNotSame(first, second, "control: the two listeners are distinct objects")
        return first to second
    }

    private fun postInterruption() {
        NSNotificationCenter.defaultCenter.postNotificationName(
            aName = AVAudioSessionInterruptionNotification,
            `object` = AVAudioSession.sharedInstance(),
            userInfo = mapOf<Any?, Any>(
                AVAudioSessionInterruptionTypeKey to NSNumber.numberWithUnsignedInteger(AVAudioSessionInterruptionTypeBegan),
            ),
        )
    }

    // An identity token for the delegate only: never prepared, so nothing is ever written at its URL, which is
    // therefore a bare relative name rather than a directory of the machine.
    private fun newRecorder(): AVAudioRecorder = memScoped {
        val errorRef = alloc<ObjCObjectVar<NSError?>>()
        val recorder = AVAudioRecorder(
            uRL = NSURL.fileURLWithPath("sync1-breaker-" + NSUUID().UUIDString + ".m4a"),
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

    /** Defect class: equal-value write dropping events (ruling 5). Every event reaches the sink exactly once. */
    @Test
    fun `an equal listener set again still receives delegate and notification events once`() {
        val (first, second) = equalPair()
        engine.setEventListener(first)
        engine.setEventListener(second)

        engine.recorderDelegate.audioRecorderDidFinishRecording(newRecorder(), successfully = false)
        postInterruption()

        assertContentEquals(
            listOf(
                EngineEvent.Interrupted(InterruptionReason.EngineDied()),
                EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false)),
            ),
            events.toList(),
        )
        assertEquals(2, engine.observerCount, "one set of observers")
    }

    /**
     * Defect class: stale callback after a replacement (the existing case "a delegate bound to a replaced listener
     * reaches nobody", with an equal replacement). Before the cells the stale delegate compared the new instance with
     * the one it was bound to and dropped the event; the cell keeps the old equal instance, so the comparison holds and
     * the stale delegate delivers. Red on the current translation.
     */
    @Test
    fun `a delegate bound to the first attachment reaches nobody after an equal listener is set again`() {
        val (first, second) = equalPair()
        engine.setEventListener(first)
        val stale: RecorderDelegate = engine.recorderDelegate
        engine.setEventListener(second)
        assertNotSame(stale, engine.recorderDelegate, "control: the second attachment made its own delegate")

        stale.audioRecorderDidFinishRecording(newRecorder(), successfully = false)

        assertTrue(events.isEmpty(), "a callback queued for the first attachment was delivered: $events")
    }
}
