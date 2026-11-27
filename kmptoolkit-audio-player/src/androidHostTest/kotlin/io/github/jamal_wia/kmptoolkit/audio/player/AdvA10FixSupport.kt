package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

internal const val ADV_A10_FIX_URL: String = "https://example.test/superseded-end-a10-fix.mp3"
internal const val ADV_A10_FIX_DURATION_MS: Int = 10_000

/** An engine with a loaded source and a listener that counts what it hears. */
internal class AdvA10FixLoaded(val engine: MediaPlayerEngine, val player: MediaPlayer) {
    val completions: AtomicInteger = AtomicInteger()
    val stalls: AtomicInteger = AtomicInteger()
    val shadow: AdvA10FixShadowMediaPlayer = Shadow.extract(player)

    /** Completion callbacks the platform delivered through [nativeEnd]. */
    val delivered: AtomicInteger = AtomicInteger()

    /** The platform stops at its end and queues the completion on the main looper, [deliveries] times. */
    fun nativeEnd(deliveries: Int = 1) {
        val fire: MediaPlayer.OnCompletionListener = assertNotNull(shadow.completion.get(), "control: a completion listener")
        shadow.setCurrentPosition(player.duration)
        shadow.setState(ShadowMediaPlayer.State.PLAYBACK_COMPLETED)
        repeat(deliveries) {
            Handler(Looper.getMainLooper()).post {
                delivered.incrementAndGet()
                fire.onCompletion(player)
            }
        }
    }
}

internal suspend fun advA10FixLoad(context: Context): AdvA10FixLoaded {
    ShadowMediaPlayer.addMediaInfo(
        DataSource.toDataSource(ADV_A10_FIX_URL),
        ShadowMediaPlayer.MediaInfo(ADV_A10_FIX_DURATION_MS, 0),
    )
    val engine = MediaPlayerEngine(context)
    val loading = CoroutineScope(Dispatchers.Default).async { engine.load(AudioSource.Remote(ADV_A10_FIX_URL)) }
    pumpLooperUntil("load", bound = 10.seconds) { loading.isCompleted }
    loading.await()
    val loaded = AdvA10FixLoaded(engine, assertNotNull(engine.livePlayer))
    engine.setListener(object : PlaybackEngineListener {
        override fun onCompleted() { loaded.completions.incrementAndGet() }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) { if (isBuffering) loaded.stalls.incrementAndGet() }
    })
    return loaded
}
