package io.github.jamal_wia.kmptoolkit.audio.player

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import kotlin.test.assertNotNull
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer

internal fun advA10Shadow(player: MediaPlayer): AdvA10ShadowMediaPlayer = Shadow.extract(player)

/**
 * The platform reaches the end of [player]: it is no longer playing from this moment, and the completion callback is
 * queued on the main looper, as many times as [deliveries].
 */
internal fun advA10NativeEnd(player: MediaPlayer, deliveries: Int = 1) {
    val shadow: AdvA10ShadowMediaPlayer = advA10Shadow(player)
    val fire: MediaPlayer.OnCompletionListener = assertNotNull(shadow.completion.get(), "control: a completion listener is installed")
    shadow.setCurrentPosition(player.duration)
    shadow.setState(ShadowMediaPlayer.State.PLAYBACK_COMPLETED)
    repeat(deliveries) { Handler(Looper.getMainLooper()).post { fire.onCompletion(player) } }
}
