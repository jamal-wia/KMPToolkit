@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusClaim
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioFocusOwner
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the real port asks of the system for each wish about other apps' audio. */
@RunWith(RobolectricTestRunner::class)
class AndroidPlaybackFocusTest {

    private val claimed: MutableList<Int> = mutableListOf()

    private val focus: AudioFocusOwner = object : AudioFocusOwner {
        override fun acquire(claim: AudioFocusClaim, onChange: (Int) -> Unit): AudioFocusHold {
            claimed.add(claim.gain)
            return object : AudioFocusHold {
                override fun release() = Unit
            }
        }
    }

    private val catalog: DeviceCatalog = object : DeviceCatalog {
        override fun inputs(): List<PlatformDevice> = emptyList()

        override fun outputs(): List<PlatformDevice> = emptyList()

        override fun observe(onChange: () -> Unit): AutoCloseable = AutoCloseable {}
    }

    @Test
    fun `stop is permanent and pause and duck are transient`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val playback = AndroidPlayback(context, catalog, focus)

        for (others in listOf(OtherAppsAudio.STOP, OtherAppsAudio.PAUSE, OtherAppsAudio.DUCK)) {
            playback.holdFocus(others)?.close()
        }

        assertEquals(
            listOf(
                AudioManager.AUDIOFOCUS_GAIN,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            ),
            claimed,
        )
    }
}
