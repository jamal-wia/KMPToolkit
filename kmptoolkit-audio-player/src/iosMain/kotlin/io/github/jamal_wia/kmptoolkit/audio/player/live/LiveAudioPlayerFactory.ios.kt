@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioEngine
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioSession

/**
 * Creates a [LiveAudioPlayer] for iOS on a player node of the suite's shared `AVAudioEngine`.
 *
 * @param managesAudioSession `true` (the default): the player holds the shared `AVAudioSession` while its output is
 *   open, through the coordinator the recorder and players share. `false`: the app owns the session.
 * @since 8.0.0
 */
public fun createLiveAudioPlayer(
    config: LivePlaybackConfig,
    managesAudioSession: Boolean = true,
): LiveAudioPlayer = createLiveAudioPlayer(
    AvPlayerNodeLiveEngine(SharedAudioSession, SharedAudioEngine, PlatformIosLive, managesAudioSession),
    config,
)
