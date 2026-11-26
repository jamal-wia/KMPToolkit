package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.time.Duration

/**
 * Reported through [PlayerState.Error] when a load did not settle within [AudioPlayerConfig.loadTimeout].
 *
 * It is never thrown out of [AudioPlayer.prepare], and it is not a `CancellationException`, so a consumer
 * can tell "the source did not load in time" from "the caller went away". The constructor is public so a
 * consumer's own fakes can build one.
 *
 * @property timeout the bound that elapsed.
 * @since 7.0.0
 */
public class AudioPlayerLoadTimeoutException(public val timeout: Duration) :
    Exception("The audio source did not load within $timeout")
