@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioEngine
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioSession
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates a [LiveAudioPlayer] for iOS on a player node of the suite's shared `AVAudioEngine`.
 *
 * @param managesAudioSession `true` (the default): the player holds the shared `AVAudioSession` while its output is
 *   open, through the coordinator the recorder and players share. `false`: the app owns the session.
 * @param coroutineContext where the player's own work runs.
 * @since 8.0.0
 */
public fun createLiveAudioPlayer(
    config: LivePlaybackConfig,
    managesAudioSession: Boolean = true,
    coroutineContext: CoroutineContext = Dispatchers.Default,
): LiveAudioPlayer = createLiveAudioPlayer(
    AvPlayerNodeLiveEngine(SharedAudioSession, SharedAudioEngine, PlatformIosLive, managesAudioSession),
    config,
    coroutineContext,
)
