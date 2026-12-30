@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import android.content.Context
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates a [LiveAudioPlayer] for Android over `AudioTrack`. It takes audio focus on start and pauses when it loses it.
 *
 * @param context any `Context`; only its application context is retained.
 * @param coroutineContext where the player's own work runs.
 * @since 8.0.0
 */
public fun createLiveAudioPlayer(
    context: Context,
    config: LivePlaybackConfig,
    coroutineContext: CoroutineContext = Dispatchers.Default,
): LiveAudioPlayer = createLiveAudioPlayer(androidLiveEngine(context), config, coroutineContext)
