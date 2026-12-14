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
    fun firstHoldSetsTheModeAndTheLastReleaseRestoresTheOneItFound() {
        audioManager.mode = AudioManager.MODE_RINGTONE

        val hold: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        hold.release()
        assertEquals(AudioManager.MODE_RINGTONE, audioManager.mode)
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
    fun aForeignChangeIsNotUndoneByTheRelease() {
        val hold: AudioModeHold = owner.acquire(AudioManager.MODE_IN_COMMUNICATION)
        audioManager.mode = AudioManager.MODE_IN_CALL

        hold.release()

        assertEquals(AudioManager.MODE_IN_CALL, audioManager.mode)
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
        owner.acquire(AudioManager.MODE_IN_COMMUNICATION).release()
        audioManager.mode = AudioManager.MODE_RINGTONE

        owner.acquire(AudioManager.MODE_IN_COMMUNICATION).release()

        assertEquals(AudioManager.MODE_RINGTONE, audioManager.mode)
    }

    @Test
    fun theSharedOwnerIsOnePerProcess() {
        assertSame(sharedAudioModeOwner(context), sharedAudioModeOwner(context))
    }
}
