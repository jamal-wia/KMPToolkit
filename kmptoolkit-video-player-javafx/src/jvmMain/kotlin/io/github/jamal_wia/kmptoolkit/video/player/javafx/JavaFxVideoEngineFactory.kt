package io.github.jamal_wia.kmptoolkit.video.player.javafx

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine

/**
 * The JavaFX engine as a bare [VideoPlaybackEngine], for `kmptoolkit-audio-player-javafx`. Not for consumers: it
 * carries no compatibility promise and may change or disappear in any release.
 *
 * @param classLoader resolves `VideoSource.Asset` paths as classpath resources.
 * @param readyTimeoutMs passed to the engine unchanged; [Long.MAX_VALUE] disables the engine's own ready bound.
 * @return a new engine that the caller owns and must `dispose()`.
 * @since 7.0.0
 */
@ToolkitInternalApi
public fun createJavaFxVideoEngine(classLoader: ClassLoader, readyTimeoutMs: Long): VideoPlaybackEngine =
    JavaFxVideoEngine(classLoader = classLoader, readyTimeoutMs = readyTimeoutMs)
