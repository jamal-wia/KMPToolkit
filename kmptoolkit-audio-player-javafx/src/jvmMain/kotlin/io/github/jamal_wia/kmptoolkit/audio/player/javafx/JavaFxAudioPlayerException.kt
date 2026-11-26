package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState

/**
 * The failures specific to the JavaFX audio engine. A [AudioPlayer] reports them the way it reports any load
 * failure, as the [PlayerState.Error.cause] after [AudioPlayer.prepare]. Everything else arrives as the platform
 * reported it: a `javafx.scene.media.MediaException` for a source JavaFX cannot open or decode, a
 * `java.io.FileNotFoundException` for an `AudioSource.File` or `AudioSource.Asset` that does not exist, an
 * `IllegalArgumentException` for a blank path or URL. A load that does not finish within
 * `AudioPlayerConfig.loadTimeout` arrives as `AudioPlayerLoadTimeoutException`.
 *
 * The messages are diagnostics for a developer, not text to show a user. The set of cases may grow in a minor
 * release, so a `when` over it needs an `else` branch.
 *
 * @since 7.0.0
 */
public sealed class JavaFxAudioPlayerException(
    message: String,
    cause: Throwable?,
) : Exception(message, cause) {

    /**
     * The OpenJFX runtime is missing from the classpath, or the JavaFX toolkit cannot start here (typically a machine
     * with no display), or it has exited. [cause] is what JavaFX reported. A permanent failure is remembered for the
     * life of the process.
     */
    public class RuntimeUnavailable internal constructor(
        cause: Throwable,
    ) : JavaFxAudioPlayerException("JavaFX Media is not available: $cause", cause)
}
