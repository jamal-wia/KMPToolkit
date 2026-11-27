package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.isVlcAvailable
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates a desktop [AudioPlayer] backed by libVLC through VLCJ: any format VLC plays.
 *
 * Creating the player touches no libVLC code: a VLC that is missing, or that does not match the JVM's CPU architecture,
 * is reported by [AudioPlayer.prepare] as a [PlayerState.Error] whose cause is [VlcAudioPlayerException.Unavailable].
 * Check [isVlcAudioPlayerAvailable] first to choose an engine up front instead.
 *
 * libVLC is **not** bundled: the app relies on a VLC 3.x installed on the machine (not a Snap or Flatpak one), or ships
 * libVLC itself, and either way it must match the JVM's CPU architecture. VLCJ is GPL-3 (or a commercial licence from
 * its author), which an app that adds this artifact takes on. The engine runs on JDK 21 and needs no display.
 *
 * The engine has no load timer of its own: a load ends by [AudioPlayerConfig.loadTimeout], and a source VLC neither
 * opens nor rejects ends as [AudioPlayerLoadTimeoutException] after that time. Do not pass `Duration.INFINITE` with a
 * source of that kind.
 *
 * @param config the same tunables as every other [AudioPlayer]; the speed range is intersected with libVLC's
 *   `1/32..32`.
 * @param coroutineContext hosts the position polling; never `Dispatchers.Main` by default (a plain JVM has none).
 * @param vlcArgs extra libVLC arguments, as `createVlcjVideoPlayer` takes them. Copied at creation. An entry libVLC
 *   refuses makes the first [AudioPlayer.prepare] fail with [VlcAudioPlayerException.Unavailable].
 * @param classLoader resolves `AudioSource.Asset` paths as classpath resources; `null` is the calling thread's context
 *   class loader, else this library's.
 * @param assetDirectories classpath prefixes tried in order after the path itself, the counterpart of the iOS
 *   `assetSubdirectories`. Copied at creation. An asset inside a jar is copied to a temporary file for VLC.
 * @return a player in `PlayerState.Idle`.
 * @since 7.0.0
 */
public fun createVlcjAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
    vlcArgs: List<String> = emptyList(),
    classLoader: ClassLoader? = null,
    assetDirectories: List<String> = emptyList(),
): AudioPlayer = createAudioPlayer(
    engine = vlcjAudioEngine(vlcArgs, classLoader, assetDirectories),
    config = config,
    coroutineContext = coroutineContext,
)

/**
 * Whether a libVLC matching this JVM's CPU architecture can be found and loaded. Never throws (any failure of the
 * runtime, an `Error` included, is `false`), and remembers a success, so later calls are cheap.
 *
 * Blocks its caller while it searches for and loads libVLC: call it off the UI thread. `true` does not promise that
 * every source plays; a source VLC cannot open still fails in [AudioPlayer.prepare].
 *
 * @since 7.0.0
 */
public fun isVlcAudioPlayerAvailable(): Boolean = answerProbe(::isVlcAvailable)

/**
 * Answers [probe], or `false` when it throws anything: a runtime that fails with an `Error` of its own (an
 * `AssertionError`, an `InternalError`, a `NoClassDefFoundError`) is not available, and a probe never throws. Only
 * the two failures a caller cannot recover from, `OutOfMemoryError` and `StackOverflowError`, still propagate.
 */
internal fun answerProbe(probe: () -> Boolean): Boolean = try {
    probe()
} catch (failure: Throwable) {
    if (failure is OutOfMemoryError || failure is StackOverflowError) throw failure
    false
}

