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
 * @param applicationName what a Linux sound server shows the app as and remembers its volume and device under; `null`
 *   for the program name (the launcher of a `jpackage` application, else the jar or main class). Setting it is
 *   recommended: a main class such as `MainKt` is shared by many applications. The other systems name the app
 *   themselves.
 * @since 8.0.0
 */
public fun createLiveAudioPlayer(
    config: LivePlaybackConfig,
    backend: DesktopAudioBackend = DesktopAudioBackend.AUTO,
    coroutineContext: CoroutineContext = Dispatchers.Default,
    applicationName: String? = null,
): LiveAudioPlayer =
    createLiveAudioPlayer(desktopLiveOutputEngine(backend, applicationName), config, coroutineContext)
