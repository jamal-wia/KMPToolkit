@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioModeOwnerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val owner: AudioModeOwner = DefaultAudioModeOwner(audioManager)

    @Before
    fun startNormal() {
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    @Test
    fun aFoundModeTheAppCannotOwnIsRestoredAsNormal() {
        audioManager.mode = AudioManager.MODE_RINGTONE

        val hold: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        hold.release()
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun nestedHoldsRestoreOnlyWhenTheLastOneIsReleasedInEitherOrder() {
        val first: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        val second: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)

        first.release()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        second.release()
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun releasingTheNewestHoldReturnsToTheModeOfThePreviousOne() {
        val communication: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        val call: AudioModeHold = owner.acquire(AudioManager.MODE_IN_CALL)
        assertEquals(AudioManager.MODE_IN_CALL, audioManager.mode)

        call.release()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        communication.release()
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun theLastReleaseWithdrawsTheRequestAfterAForeignChangeToo() {
        val hold: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        audioManager.mode = AudioManager.MODE_IN_CALL

        hold.release()

        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun anEarlierReleaseDoesNotOverwriteAForeignMode() {
        val communication: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        val call: AudioModeHold = owner.acquire(AudioManager.MODE_IN_CALL)
        audioManager.mode = AudioManager.MODE_RINGTONE

        call.release()
        assertEquals(AudioManager.MODE_RINGTONE, audioManager.mode)

        communication.release()
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun aCommunicationModeFoundIsRestored() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        owner.acquire(AudioManager.MODE_IN_COMMUNICATION).release()

        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)
    }

    @Test
    fun aWriteThatIsNotYetAppliedIsNotTakenForTheModeToRestore() {
        val platform = LateModeControl()
        val late: AudioModeOwner = DefaultAudioModeOwner(platform)

        val first: AudioModeHold = late.acquire(AudioManager.MODE_IN_COMMUNICATION)
        platform.apply()
        first.release()
        val second: AudioModeHold = late.acquire(AudioManager.MODE_IN_COMMUNICATION)
        platform.apply()
        second.release()
        platform.apply()

        assertEquals(AudioManager.MODE_NORMAL, platform.mode)
    }

    /** Reads what is in force; a write takes effect only on [apply]. */
    private class LateModeControl : ModeControl {
        private var inForce: Int = AudioManager.MODE_NORMAL
        private var written: Int = AudioManager.MODE_NORMAL

        override var mode: Int
            get() = inForce
            set(value) {
                written = value
            }

        fun apply() {
            inForce = written
        }
    }

    @Test
    fun releasingTwiceDoesNotReleaseAnotherHold() {
        val first: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        val second: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)

        first.release()
        first.release()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        second.release()
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun aNewEpochSnapshotsTheModeAgain() {
        owner.acquire(AudioManager.MODE_IN_CALL).release()
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        owner.acquire(AudioManager.MODE_IN_CALL).release()

        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)
    }

    @Test
    fun reassertWritesTheModeInForceAgainOnlyWhileTheHoldIsLive() {
        val hold: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        audioManager.mode = AudioManager.MODE_NORMAL

        hold.reassert()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        hold.release()
        hold.reassert()
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
    }

    @Test
    fun aPlayerThatPausesBesideARunningRecordingWritesNoMode() {
        var writes = 0
        val counted: AudioModeOwner = DefaultAudioModeOwner(
            object : ModeControl {
                override var mode: Int = AudioManager.MODE_NORMAL
                    set(value) {
                        writes++
                        field = value
                    }
            },
        )
        counted.acquire(AudioManager.MODE_IN_COMMUNICATION) // the recording
        val player: AudioModeHold = counted.acquire(AudioManager.MODE_IN_COMMUNICATION)

        player.release()
        counted.acquire(AudioManager.MODE_IN_COMMUNICATION).release()

        assertEquals(1, writes)
    }

    @Test
    fun theSharedOwnerIsOnePerProcess() {
        assertSame(sharedAudioModeOwner(context), sharedAudioModeOwner(context))
    }
}
