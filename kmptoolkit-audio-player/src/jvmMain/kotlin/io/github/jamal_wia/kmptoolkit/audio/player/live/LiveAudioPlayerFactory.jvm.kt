@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioBackend
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates a [LiveAudioPlayer] for a desktop JVM.
 *
 * @param backend [DesktopAudioBackend.NATIVE] fails at `start` with `OutputUnavailable` when there is no native host.
 * @param coroutineContext where the player's own work runs.
 * @since 8.0.0
 */
public fun createLiveAudioPlayer(
    config: LivePlaybackConfig,
    backend: DesktopAudioBackend = DesktopAudioBackend.AUTO,
    coroutineContext: CoroutineContext = Dispatchers.Default,
): LiveAudioPlayer = createLiveAudioPlayer(desktopLiveOutputEngine(backend), config, coroutineContext)
