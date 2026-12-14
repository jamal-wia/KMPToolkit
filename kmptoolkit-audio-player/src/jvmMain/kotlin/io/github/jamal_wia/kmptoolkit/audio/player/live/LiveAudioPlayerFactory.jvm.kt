@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * Creates a [LiveAudioPlayer] for a desktop JVM.
 *
 * @param backend [DesktopLiveBackend.Native] fails at `start` with `OutputUnavailable` when there is no native host.
 * @since 8.0.0
 */
public fun createLiveAudioPlayer(
    config: LivePlaybackConfig,
    backend: DesktopLiveBackend = DesktopLiveBackend.Auto,
): LiveAudioPlayer = createLiveAudioPlayer(desktopLiveOutputEngine(backend), config)
