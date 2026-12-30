@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommunicationDeviceOwnerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val shadow: ShadowAudioManager = shadowOf(audioManager)
    private val owner: CommunicationDeviceOwner = DefaultCommunicationDeviceOwner(audioManager)

    private val headset: AudioDeviceInfo = device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private val leHeadset: AudioDeviceInfo = device(AudioDeviceInfo.TYPE_BLE_HEADSET)
    private val speaker: AudioDeviceInfo = device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

    @AfterTest
    fun unlock() {
        shadow.lockCommunicationDevice(false)
    }

    private fun available(vararg devices: AudioDeviceInfo) {
        shadow.setAvailableCommunicationDevices(devices.toList())
    }

    @Test
    fun requestRoutesToTheDeviceAndTheLastReleaseClearsTheRequest() {
        available(headset, speaker)

        val hold: CommunicationDeviceHold = owner.request(headset)
        assertEquals(headset.type, audioManager.communicationDevice?.type)

        hold.release()
        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun theRequestSurvivesUntilTheLastOfTwoHoldsIsReleased() {
        available(headset)
        val first: CommunicationDeviceHold = owner.request(headset)
        val second: CommunicationDeviceHold = owner.request(headset)

        first.release()
        first.release()
        assertEquals(headset.type, audioManager.communicationDevice?.type)

        second.release()
        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun releasingTheNewestHoldReturnsToTheDeviceOfThePreviousOne() {
        available(headset, leHeadset)
        val first: CommunicationDeviceHold = owner.request(headset)
        val second: CommunicationDeviceHold = owner.request(leHeadset)
        assertEquals(leHeadset.type, audioManager.communicationDevice?.type)

        second.release()
        assertEquals(headset.type, audioManager.communicationDevice?.type)

        first.release()
        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun theLastReleaseWithdrawsTheRequestAfterAForeignChangeToo() {
        available(headset, speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        audioManager.setCommunicationDevice(speaker)
        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        hold.release()

        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun anEarlierReleaseDoesNotOverwriteARouteSomebodyElseChose() {
        available(headset, leHeadset, speaker)
        val first: CommunicationDeviceHold = owner.request(headset)
        val second: CommunicationDeviceHold = owner.request(leHeadset)

        audioManager.setCommunicationDevice(speaker)
        second.release()

        assertEquals(speaker.type, audioManager.communicationDevice?.type)
        first.release()
        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun aForeignChangeSeenOnlyByTheListenerStopsAnEarlierReleaseFromRerouting() {
        available(headset, leHeadset, speaker)
        owner.request(headset)
        val second: CommunicationDeviceHold = owner.request(leHeadset)

        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        second.release()

        assertEquals(leHeadset.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun aRouteBackToOurDeviceMakesItOursAgain() {
        available(headset, leHeadset, speaker)
        owner.request(headset)
        val second: CommunicationDeviceHold = owner.request(leHeadset)

        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        shadow.callOnCommunicationDeviceChangedListeners(leHeadset)
        second.release()

        assertEquals(headset.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun aDisconnectedDeviceIsNotAForeignChange() {
        available(headset, leHeadset, speaker)
        owner.request(headset)
        val second: CommunicationDeviceHold = owner.request(leHeadset)

        available(headset, speaker)
        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        second.release()

        assertEquals(headset.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun aRefusedRequestCountsNothing() {
        available(headset)
        shadow.lockCommunicationDevice(true)

        val refused: CommunicationDeviceRefusedException =
            assertFailsWith<CommunicationDeviceRefusedException> { owner.request(headset) }
        assertEquals(CommunicationDeviceRefusal.REFUSED, refused.reason)

        shadow.lockCommunicationDevice(false)
        owner.request(headset).release()
        assertNull(audioManager.communicationDevice)
    }

    @Test
    @Config(sdk = [30])
    fun belowApi31TheRequestIsRefusedAsUnsupported() {
        val refused: CommunicationDeviceRefusedException =
            assertFailsWith<CommunicationDeviceRefusedException> { owner.request(speaker) }

        assertEquals(CommunicationDeviceRefusal.UNSUPPORTED, refused.reason)
    }

    // --- the choice the app made before the first request ---

    @Test
    fun theLastReleasePutsBackTheExternalDeviceOfBeforeTheFirstRequestOfTwoHolds() {
        available(headset, leHeadset, speaker)
        audioManager.setCommunicationDevice(headset)
        val first: CommunicationDeviceHold = owner.request(leHeadset)
        val second: CommunicationDeviceHold = owner.request(leHeadset)
        assertEquals(leHeadset.type, audioManager.communicationDevice?.type)

        first.release()
        assertEquals(leHeadset.type, audioManager.communicationDevice?.type)
        second.release()

        assertEquals(headset.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun theDeviceOfBeforeIsRememberedAtTheFirstRequestOnly() {
        available(headset, leHeadset, speaker)
        audioManager.setCommunicationDevice(headset)
        val first: CommunicationDeviceHold = owner.request(leHeadset)
        // The second request finds the first one in force; it must not become the device "of before".
        val second: CommunicationDeviceHold = owner.request(speaker)

        second.release()
        first.release()

        assertEquals(headset.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun aRouteSomebodyElseChoseMeanwhileIsNotOverwrittenByTheDeviceOfBefore() {
        available(headset, leHeadset, speaker)
        audioManager.setCommunicationDevice(headset)
        val hold: CommunicationDeviceHold = owner.request(leHeadset)

        audioManager.setCommunicationDevice(speaker)
        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        hold.release()

        // The own request is withdrawn as always; nothing is put back over the foreign choice.
        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun aDeviceOfBeforeThatIsGoneIsNotRequested() {
        available(headset, leHeadset)
        audioManager.setCommunicationDevice(headset)
        val hold: CommunicationDeviceHold = owner.request(leHeadset)

        available(leHeadset)
        hold.release()

        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun aBuiltInDeviceOfBeforeIsClearedAndNeverRequested() {
        available(headset, speaker)
        audioManager.setCommunicationDevice(speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        hold.release()

        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun withoutADeviceOfBeforeTheLastReleaseClears() {
        available(headset, speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        hold.release()

        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun aDeviceOfBeforeThePlatformRefusesIsClearedInstead() {
        available(headset, leHeadset)
        audioManager.setCommunicationDevice(headset)
        val hold: CommunicationDeviceHold = owner.request(leHeadset)

        shadow.lockCommunicationDevice(true)
        hold.release()
        shadow.lockCommunicationDevice(false)

        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun aSecondUseAfterTheLastReleaseRemembersTheDeviceInForceThen() {
        available(headset, leHeadset)
        audioManager.setCommunicationDevice(headset)
        owner.request(leHeadset).release()
        assertEquals(headset.type, audioManager.communicationDevice?.type)

        audioManager.clearCommunicationDevice()
        owner.request(leHeadset).release()

        // Nothing was in force before the second use: the first one's device is not remembered.
        assertNull(audioManager.communicationDevice)
    }

    private fun device(type: Int): AudioDeviceInfo = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
}
