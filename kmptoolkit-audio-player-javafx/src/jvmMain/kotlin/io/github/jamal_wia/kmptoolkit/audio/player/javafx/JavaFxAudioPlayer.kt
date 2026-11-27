package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.javafx.isJavaFxMediaAvailable
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers

/**
 * Creates a desktop [AudioPlayer] backed by JavaFX Media (`javafx.scene.media.MediaPlayer`): MP3, AAC/M4A, WAV, AIFF
 * and HLS, through the decoders of the operating system (not Ogg, Opus, FLAC or raw ADTS `.aac`).
 *
 * Creating the player touches no JavaFX class: a missing OpenJFX runtime, or a machine where the JavaFX toolkit cannot
 * start (no display), is reported by [AudioPlayer.prepare] as a [PlayerState.Error] whose cause is
 * [JavaFxAudioPlayerException.RuntimeUnavailable]. Check [isJavaFxAudioPlayerAvailable] first to choose an engine up
 * front instead.
 *
 * OpenJFX is **not** a transitive dependency of this artifact: the app adds the OpenJFX runtime jars for each OS it
 * ships to, and runs on JDK 25. The JavaFX toolkit keeps the JVM alive once started (a `JavaFX-KeepAlive` thread), so a
 * desktop app ends the process itself.
 *
 * The engine has no ready timer of its own: a load ends by [AudioPlayerConfig.loadTimeout], and a source JavaFX neither
 * opens nor rejects (on macOS, a file it starts to parse but cannot decode, or an `https` source whose TLS handshake
 * fails) ends as [AudioPlayerLoadTimeoutException] after that time. Do not pass `Duration.INFINITE` with this engine.
 *
 * Neither the deadline nor cancellation cuts short the first start of the JavaFX toolkit (bounded by its own timeout,
 * about 10 s), the check of an `AudioSource.File` on a hung file system, or the probe that opens the media:
 * [AudioPlayer.prepare] returns only when such a step does.
 *
 * @param config the same tunables as every other [AudioPlayer]; the speed range is intersected with JavaFX's `0..8`.
 * @param coroutineContext hosts the position polling; never `Dispatchers.Main` by default (a plain JVM has none).
 * @param classLoader resolves `AudioSource.Asset` paths as classpath resources; `null` is the calling thread's context
 *   class loader, else this library's.
 * @param assetDirectories classpath prefixes tried in order after the path itself, the counterpart of the iOS
 *   `assetSubdirectories`. Copied at creation.
 * @return a player in `PlayerState.Idle`.
 * @since 7.0.0
 */
public fun createJavaFxAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
    classLoader: ClassLoader? = null,
    assetDirectories: List<String> = emptyList(),
): AudioPlayer = createAudioPlayer(
    engine = javaFxAudioEngine(classLoader, assetDirectories),
    config = config,
    coroutineContext = coroutineContext,
)

/**
 * Whether JavaFX Media can play here: the OpenJFX `javafx.media` classes are on the classpath and the JavaFX toolkit is
 * running or could be started. Never throws for a failure of the runtime: any, an `Error` included, answers `false`;
 * only an `OutOfMemoryError` or a `StackOverflowError` propagates, as the process cannot go on anyway. It remembers a
 * permanent failure, so later calls are cheap (an `Error` the runtime does not recognise is answered `false` but not
 * remembered).
 *
 * Blocks its caller, up to about 10 s while it starts the toolkit the first time: call it off the UI thread. `true`
 * does not promise that every source decodes; a source JavaFX cannot decode still fails in [AudioPlayer.prepare].
 *
 * @since 7.0.0
 */
public fun isJavaFxAudioPlayerAvailable(): Boolean = answerProbe(::isJavaFxMediaAvailable)
