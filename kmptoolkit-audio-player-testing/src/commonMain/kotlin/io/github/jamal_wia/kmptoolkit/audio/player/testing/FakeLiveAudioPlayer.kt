@file:OptIn(ToolkitInternalApi::class, ToolkitInheritanceApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.testing

import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.createLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The real live player over a [ScriptedLiveOutput], so it behaves as the shipped one: the test writes, then pulls
 * what the speaker would ask for from [output].
 *
 * @since 8.0.0
 */
public class FakeLiveAudioPlayer private constructor(
    public val output: ScriptedLiveOutput,
    player: LiveAudioPlayer,
) : LiveAudioPlayer by player {
    public constructor(
        config: LivePlaybackConfig,
        coroutineContext: CoroutineContext = EmptyCoroutineContext,
    ) : this(ScriptedLiveOutput(), config, coroutineContext)

    private constructor(
        output: ScriptedLiveOutput,
        config: LivePlaybackConfig,
        coroutineContext: CoroutineContext,
    ) : this(output, createLiveAudioPlayer(output, config, coroutineContext))
}
