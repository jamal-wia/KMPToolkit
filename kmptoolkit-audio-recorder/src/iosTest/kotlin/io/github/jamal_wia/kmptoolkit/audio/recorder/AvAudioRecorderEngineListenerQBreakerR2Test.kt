package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.test.AfterTest
import kotlin.test.Test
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
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.Foundation.NSUUID

/**
 * Unit Q round 2 breaker (iOS row AR-4/AR-5, contract-lawyer): the D-9 wrapper of [AvAudioRecorderEngine.setEventListener]
 * attacked with the shapes round 1 covered only on Android: a listener whose `equals`, `hashCode` and `toString` throw,
 * a listener replaced and cleared from inside its own delivery. Contract (KDoc of `setEventListener` in
 * `AvAudioRecorderEngine`, SYNC.md D-9): a callback that outlives its attachment is dropped, a replacement or a clear always
 * takes effect, and no consumer `equals` runs.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class AvAudioRecorderEngineListenerQBreakerR2Test {

    private val engine = AvAudioRecorderEngine(delegateAccepts = { _, _ -> true })

    @AfterTest
    fun tearDown() {
        engine.release()
    }

    private class HostileListener(val seen: MutableList<EngineEvent>) : (EngineEvent) -> Unit {
        override fun invoke(event: EngineEvent) {
            seen += event
        }
        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer listener")
        override fun hashCode(): Int = throw IllegalStateException("hashCode of a consumer listener")
        override fun toString(): String = throw IllegalStateException("toString of a consumer listener")
    }

    private fun newRecorder(): AVAudioRecorder = memScoped {
        val errorRef = alloc<ObjCObjectVar<NSError?>>()
        val recorder = AVAudioRecorder(
            uRL = NSURL.fileURLWithPath("q-r2-" + NSUUID().UUIDString + ".m4a"),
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

    private fun report(delegate: RecorderDelegate) {
        delegate.audioRecorderDidFinishRecording(newRecorder(), successfully = false)
    }

    @Test
    fun `a listener whose equals throws can be replaced and its delegate goes silent`() {
        val hostileSeen: MutableList<EngineEvent> = mutableListOf()
        val replacementSeen: MutableList<EngineEvent> = mutableListOf()
        engine.setEventListener(HostileListener(hostileSeen))
        val hostileDelegate: RecorderDelegate = engine.recorderDelegate
        report(hostileDelegate)
        assertEquals(1, hostileSeen.size, "control: the hostile listener receives while attached")

        engine.setEventListener { event: EngineEvent -> replacementSeen += event }
        assertNotSame(hostileDelegate, engine.recorderDelegate, "control: a replacement makes its own delegate")
        report(hostileDelegate)
        assertEquals(1, hostileSeen.size, "the replaced hostile listener hears nothing more")
        report(engine.recorderDelegate)
        assertEquals(1, replacementSeen.size, "the replacement hears the new delegate")
    }

    @Test
    fun `a listener whose equals throws can be cleared with null and then hears nothing`() {
        val seen: MutableList<EngineEvent> = mutableListOf()
        engine.setEventListener(HostileListener(seen))
        val delegate: RecorderDelegate = engine.recorderDelegate
        report(delegate)
        assertEquals(1, seen.size, "control: attached")
        engine.setEventListener(null)
        report(delegate)
        assertEquals(1, seen.size, "a cleared listener hears nothing, whatever its equals does")
    }

    @Test
    fun `a listener replaced from inside its own delivery gets that event once and the replacement the next`() {
        val first: MutableList<String> = mutableListOf()
        val second: MutableList<String> = mutableListOf()
        lateinit var firstDelegate: RecorderDelegate
        engine.setEventListener { _: EngineEvent ->
            first += "first"
            engine.setEventListener { _: EngineEvent -> second += "second" }
        }
        firstDelegate = engine.recorderDelegate
        report(firstDelegate)
        assertEquals(listOf("first"), first.toList(), "the in-flight event reaches the old listener once")
        assertTrue(second.isEmpty(), "control: the replacement has heard nothing yet")
        report(firstDelegate)
        assertEquals(listOf("first"), first.toList(), "the old attachment is dead after its listener replaced it")
        report(engine.recorderDelegate)
        assertEquals(listOf("second"), second.toList(), "the replacement hears the next event")
    }

    @Test
    fun `a listener cleared from inside its own delivery gets that event once and nothing after`() {
        val seen: MutableList<String> = mutableListOf()
        engine.setEventListener { _: EngineEvent ->
            seen += "event"
            engine.setEventListener(null)
        }
        val delegate: RecorderDelegate = engine.recorderDelegate
        report(delegate)
        report(delegate)
        assertEquals(listOf("event"), seen.toList(), "cleared inside its own delivery: exactly one event")
    }
}
