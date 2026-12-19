package io.github.jamal_wia.kmptoolkit.video.player.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * A [VideoPlayer] owned by the composition: created on first composition, loaded with [source], and
 * released when this call leaves the composition.
 *
 * - **Creation** goes through [LocalVideoPlayerFactory], or the platform factory where none is
 *   provided. On desktop, where there is no platform factory, a missing provider is an
 *   [IllegalStateException] — see [LocalVideoPlayerFactory].
 * - **Loading.** Each new [source] (compared with `equals`) is prepared, replacing a prepare of an
 *   older source still in flight (on iOS the audio session is kept between the two). A `null` [source]
 *   unloads the player. A failed load is not thrown:
 *   it is the player's [io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerState.Error].
 * - **[autoPlay]** plays once each prepare succeeds. Changing it later does not start or stop the
 *   current source; it applies to the next prepare.
 * - **Release** happens when the call leaves the composition, and also when a composition that
 *   created the player is thrown away before it was ever shown (a dropped lazy-list prefetch, an
 *   aborted composition). Never release the returned player yourself, and do not keep it beyond
 *   the composition.
 * - **Lifecycle.** This function does not know the host lifecycle: with [autoPlay] it plays once the
 *   prepare succeeds, even if the app went to the background meanwhile. The `VideoPlayer(source = …)`
 *   overload skips that start while the host is stopped; see [PauseOnBackgroundEffect].
 *
 * [config] and the factory are read on first composition only; a new player with different ones
 * needs a new composition — wrap the call in `key(config) { … }`.
 *
 * A player that must survive a configuration change or outlive the screen belongs in a view model
 * instead: create it there with `createVideoPlayer(…)`, release it in `onCleared`, and render it
 * with the `VideoPlayer(player = …)` overload.
 */
@Composable
public fun rememberVideoPlayer(
    source: VideoSource?,
    autoPlay: Boolean = false,
    config: VideoPlayerConfig = VideoPlayerConfig(),
): VideoPlayer = rememberOwnedVideoPlayer(source, autoPlay, config, canAutoPlay = { true })

/**
 * [rememberVideoPlayer] with a say over the start: [canAutoPlay] is asked each time a prepare has
 * succeeded, and a `false` leaves the player Ready instead of playing. [VideoPlayer] uses it to
 * keep a video that finished loading in the background from starting there.
 */
@Composable
internal fun rememberOwnedVideoPlayer(
    source: VideoSource?,
    autoPlay: Boolean,
    config: VideoPlayerConfig,
    canAutoPlay: () -> Boolean,
): VideoPlayer {
    val factory: VideoPlayerFactory = LocalVideoPlayerFactory.current
        ?: platformVideoPlayerFactory()
        ?: throw IllegalStateException(MISSING_FACTORY_MESSAGE)
    val owned: OwnedPlayer = remember { OwnedPlayer(factory.create(config)) }
    val player: VideoPlayer = owned.player
    val latestAutoPlay: State<Boolean> = rememberUpdatedState(autoPlay)
    val latestCanAutoPlay: State<() -> Boolean> = rememberUpdatedState(canAutoPlay)

    val latestSource: State<VideoSource?> = rememberUpdatedState(source)

    // One effect for the player's life, not one per source: cancelling a prepare tells the player its caller gave up,
    // and it lets go of what it holds across sources (the iOS audio session). A newer prepare replaces the older one.
    LaunchedEffect(player) {
        var newest = 0
        snapshotFlow { latestSource.value }.collect { next: VideoSource? ->
            val mine: Int = ++newest
            if (next == null) {
                player.unload()
            } else {
                // Undispatched: the prepare is under way before a later null can unload.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    player.prepare(next)
                    // A prepare superseded by a newer source must not start the newer one early.
                    val current: Boolean = mine == newest && latestSource.value == next
                    if (current && latestAutoPlay.value && isActive && latestCanAutoPlay.value()) player.play()
                }
            }
        }
    }
    return player
}

/**
 * Ties a player's life to the `remember` slot that holds it. A `DisposableEffect` is not enough: its
 * effects never run for a composition that is abandoned before its changes are applied, but a
 * [RememberObserver] is told in that case too ([onAbandoned]) — so the player (a native engine
 * with threads, on Android) is released either way. `release()` is idempotent.
 */
private class OwnedPlayer(val player: VideoPlayer) : RememberObserver {
    override fun onRemembered() = Unit

    override fun onForgotten() {
        player.release()
    }

    override fun onAbandoned() {
        player.release()
    }
}
