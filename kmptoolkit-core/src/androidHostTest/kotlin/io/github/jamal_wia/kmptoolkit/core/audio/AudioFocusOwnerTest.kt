@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioFocusOwnerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val shadow = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
    private val owner: AudioFocusOwner = createAudioFocusOwner(context)

    private fun claim(gain: Int) = AudioFocusClaim(
        gain = gain,
        usage = AudioAttributes.USAGE_MEDIA,
        contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
        stream = AudioManager.STREAM_MUSIC,
    )

    private fun requestedGain(): Int = shadow.lastAudioFocusRequest.audioFocusRequest.focusGain

    @Test
    fun allHoldersShareOneRequestWithTheStrongestGain() {
        owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN)) {}
        val first = shadow.lastAudioFocusRequest.listener

        val duck: AudioFocusHold? = owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)) {}

        assertNotNull(duck)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, requestedGain())
        assertEquals(first, shadow.lastAudioFocusRequest.listener)
    }

    @Test
    fun theLastReleaseAbandonsAndAnEarlierOneOnlyWeakensTheRequest() {
        val strong: AudioFocusHold = assertNotNull(owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN)) {})
        val weak: AudioFocusHold = assertNotNull(owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)) {})

        strong.release()
        strong.release()

        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, requestedGain())
        assertNull(shadow.lastAbandonedAudioFocusRequest)

        weak.release()

        assertNotNull(shadow.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun aChangeReachesEveryHolderAndNothingIsAskedAgainAfterALossForGood() {
        val told: MutableList<String> = mutableListOf()
        val strong: AudioFocusHold =
            assertNotNull(owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN)) { told += "first $it" })
        owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)) { told += "second $it" }

        shadow.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        strong.release()

        val loss: Int = AudioManager.AUDIOFOCUS_LOSS
        assertEquals(listOf("first $loss", "second $loss"), told)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, requestedGain())
    }

    @Test
    fun aHoldReleasedWhileAChangeIsDeliveredIsNotToldOfIt() {
        val told: MutableList<String> = mutableListOf()
        var second: AudioFocusHold? = null
        owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN)) {
            told += "first"
            second?.release()
        }
        second = owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN)) { told += "second" }

        shadow.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)

        assertEquals(listOf("first"), told)
    }

    @Test
    fun aRefusalGivesNoHold() {
        shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

        assertNull(owner.acquire(claim(AudioManager.AUDIOFOCUS_GAIN)) {})
    }
}
