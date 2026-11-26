package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState

/**
 * The failures specific to the VLCJ audio engine. An [AudioPlayer] reports them the way it reports any load failure, as
 * the [PlayerState.Error.cause] after [AudioPlayer.prepare], and for a failure that happens after the load. Everything
 * else arrives as the platform reported it: a `java.io.FileNotFoundException` for an `AudioSource.File` or
 * `AudioSource.Asset` that does not exist, an `IllegalArgumentException` for a blank path or URL. A load that does not
 * finish within `AudioPlayerConfig.loadTimeout` arrives as `AudioPlayerLoadTimeoutException`.
 *
 * The messages are diagnostics for a developer, not text to show a user. The set of cases may grow in a minor
 * release, so a `when` over it needs an `else` branch.
 *
 * @since 7.0.0
 */
public sealed class VlcAudioPlayerException(
    message: String,
    cause: Throwable?,
) : IllegalStateException(message, cause) {

    /**
     * libVLC was not found, does not match the JVM's CPU architecture, or could not be initialised (a broken plugin
     * directory, a `vlcArgs` entry libVLC refuses). [cause] is what libVLC or its binding reported, when there was
     * one. [isVlcAudioPlayerAvailable] answers the discovery half of this question without preparing anything.
     */
    public class Unavailable internal constructor(
        message: String,
        cause: Throwable?,
    ) : VlcAudioPlayerException(message, cause)

    /**
     * VLC could not open or play the source: an unreachable URL, an HTTP error, a file VLC cannot demux, or an error
     * VLC reported while playing. VLC's error event carries no detail beyond "something failed", so this exception
     * cannot tell those cases apart; VLC's own log (enable it with `vlcArgs = listOf("-vvv")`) can.
     */
    public class Playback internal constructor(
        message: String,
    ) : VlcAudioPlayerException(message, null)
}
