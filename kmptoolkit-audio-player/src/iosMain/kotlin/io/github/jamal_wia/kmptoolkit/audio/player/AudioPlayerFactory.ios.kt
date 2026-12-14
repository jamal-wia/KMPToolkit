package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSBundle
import kotlin.coroutines.CoroutineContext

/**
 * Creates an [AudioPlayer] backed by `AVFoundation.AVPlayer`.
 *
 * The two bundle parameters exist so this library hardcodes no identifier belonging to the app
 * embedding it. The donor implementation looked up assets in the main bundle and then, as a
 * fallback, in a folder literally named `compose-resources` — a Compose Multiplatform convention
 * baked into a module that has nothing to do with Compose, and invisible to anyone not using it. The
 * default here searches the main bundle only; a consumer whose audio lives elsewhere names that
 * place themselves.
 *
 * @param config tunables; see [AudioPlayerConfig].
 * @param assetBundle bundle searched for [AudioSource.Asset]. Defaults to the app's main bundle;
 *   pass your framework's own bundle when the audio ships inside a dynamic framework.
 * @param assetSubdirectories bundle subdirectories searched, in order, after the bundle root — for
 *   example `listOf("compose-resources")` for a Compose Multiplatform app, or `listOf("sounds")` for
 *   a resource folder copied with its directory structure preserved.
 * @param managesAudioSession whether the player holds the shared `AVAudioSession` for playback from a
 *   load until the source is released, through the coordinator the suite's audio modules share. Left
 *   `true` because without it playback is silent under the ringer switch and stops at screen lock,
 *   which is almost never what a caller wants. Set it to `false` when the app configures the session
 *   itself, for example for its own recording or audio engine. A player never deactivates the session,
 *   and the last hold of the process puts the previous category back. See
 *   `docs/kmptoolkit-audio-player/05-platform-notes.md`.
 * @param coroutineContext context for the position-polling coroutine. The default is
 *   [Dispatchers.Main], so that `AVPlayer` — which documents no thread safety and which this engine
 *   creates on the main thread — is read from the same thread that drives it; call the transport
 *   functions from the main thread too. Position updates now need a free main thread (a running
 *   main run loop); pass `Dispatchers.Default` to restore the 3.0 behavior. A [kotlinx.coroutines.Job] in it
 *   is ignored: the player runs under a job of its own, so releasing it never cancels a job that
 *   belongs to the caller.
 * @return a player in [PlayerState.Idle].
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    assetBundle: NSBundle = NSBundle.mainBundle,
    assetSubdirectories: List<String> = emptyList(),
    managesAudioSession: Boolean = true,
    coroutineContext: CoroutineContext = Dispatchers.Main,
): AudioPlayer = createAudioPlayer(
    engine = AvPlayerEngine(
        assetBundle = assetBundle,
        assetSubdirectories = assetSubdirectories,
        managesAudioSession = managesAudioSession,
    ),
    config = config,
    coroutineContext = coroutineContext,
)
