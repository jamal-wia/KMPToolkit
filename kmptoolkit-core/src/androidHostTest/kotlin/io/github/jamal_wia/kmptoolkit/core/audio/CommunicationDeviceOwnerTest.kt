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
    fun aDeviceAnotherComponentRoutedToIsNotClearedByTheRelease() {
        available(headset, speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        audioManager.setCommunicationDevice(speaker)
        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        hold.release()

        assertEquals(speaker.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun aForeignChangeSeenOnlyByTheListenerKeepsTheRequest() {
        available(headset, speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        hold.release()

        assertEquals(headset.type, audioManager.communicationDevice?.type)
    }

    @Test
    fun aRouteBackToOurDeviceMakesItOursAgain() {
        available(headset, speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        shadow.callOnCommunicationDeviceChangedListeners(headset)
        hold.release()

        assertNull(audioManager.communicationDevice)
    }

    @Test
    fun aDisconnectedDeviceIsNotAForeignChange() {
        available(headset, speaker)
        val hold: CommunicationDeviceHold = owner.request(headset)

        available(speaker)
        shadow.callOnCommunicationDeviceChangedListeners(speaker)
        hold.release()

        assertNull(audioManager.communicationDevice)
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

    private fun device(type: Int): AudioDeviceInfo = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
}
