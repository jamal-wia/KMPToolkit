@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import android.app.Application
import android.content.Context
import android.media.AudioManager
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.createAudioFocusOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidLiveFocusTest {

    private val application: Application = RuntimeEnvironment.getApplication()
    private val shadow = shadowOf(application.getSystemService(Context.AUDIO_SERVICE) as AudioManager)

    // Its own owner: the holds of the shared one would outlive a test.
    private fun focus() = AndroidLiveFocus(application, createAudioFocusOwner(application))

    @Test
    fun `losses, requests to duck and gains of the platform are passed on`() {
        val changes: MutableList<FocusChange> = mutableListOf()
        val request: AutoCloseable? = focus()
            .request(LivePlaybackUsage.VOICE_COMMUNICATION, LiveAudioFocus.BY_USAGE) { changes.add(it) }
        assertNotNull(request)
        val platform = shadow.lastAudioFocusRequest.listener

        platform.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        platform.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        platform.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        platform.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        request.close()

        assertEquals(
            listOf(FocusChange.LOST, FocusChange.DUCK, FocusChange.REGAINED, FocusChange.LOST_FOR_GOOD),
            changes,
        )
        assertNotNull(shadow.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun `a conversation takes the focus for a while and media for good`() {
        focus().request(LivePlaybackUsage.VOICE_COMMUNICATION, LiveAudioFocus.BY_USAGE) {}
        val conversation: Int = shadow.lastAudioFocusRequest.audioFocusRequest.focusGain
        focus().request(LivePlaybackUsage.MEDIA, LiveAudioFocus.BY_USAGE) {}

        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, conversation)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, shadow.lastAudioFocusRequest.audioFocusRequest.focusGain)
    }

    @Test
    fun `the focus option picks the gain and MIX asks for nothing`() {
        val gains: MutableList<Int> = mutableListOf()
        for (focus in listOf(LiveAudioFocus.DUCK_OTHERS, LiveAudioFocus.PAUSE_OTHERS, LiveAudioFocus.STOP_OTHERS)) {
            focus().request(LivePlaybackUsage.MEDIA, focus) {}
            gains.add(shadow.lastAudioFocusRequest.audioFocusRequest.focusGain)
        }
        val last = shadow.lastAudioFocusRequest

        assertNotNull(focus().request(LivePlaybackUsage.MEDIA, LiveAudioFocus.MIX) {})

        assertEquals(
            listOf(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                AudioManager.AUDIOFOCUS_GAIN,
            ),
            gains,
        )
        assertSame(last, shadow.lastAudioFocusRequest)
    }

    @Test
    fun `a refusal of the platform is no request`() {
        shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)

        assertNull(focus().request(LivePlaybackUsage.MEDIA, LiveAudioFocus.BY_USAGE) {})
    }
}
