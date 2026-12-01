package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine

/**
 * The VLCJ engine as a bare [VideoPlaybackEngine], for `kmptoolkit-audio-player-vlcj`. Not for consumers: it
 * carries no compatibility promise and may change or disappear in any release.
 *
 * @param vlcArgs libVLC command-line arguments, copied.
 * @param classLoader resolves `VideoSource.Asset` paths as classpath resources; `null` lets the engine pick its default.
 * @return a new engine that the caller owns and must `dispose()`.
 * @since 7.0.0
 */
@ToolkitInternalApi
public fun createVlcjVideoEngine(vlcArgs: List<String>, classLoader: ClassLoader?): VideoPlaybackEngine =
    VlcjVideoEngine(vlcArgs = vlcArgs.toList(), classLoader = classLoader)
