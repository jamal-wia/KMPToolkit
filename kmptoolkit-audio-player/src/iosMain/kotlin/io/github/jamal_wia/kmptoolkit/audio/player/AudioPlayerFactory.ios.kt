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
 * @param managesAudioSession whether the player holds the shared `AVAudioSession` for playback from the
 *   first `play` until the source is released, through the coordinator the suite's audio modules share. A `prepare`
 *   claims nothing, so it works during a phone call; a play the system refuses is reported through
 *   [AudioPlayer.playRefusalFlow] and leaves the source loaded. Left
 *   `true` because without it playback is silent under the ringer switch and stops at screen lock,
 *   which is almost never what a caller wants. Set it to `false` when the app configures the session
 *   itself, for example for its own recording or audio engine. When the player lets go (`unload`, `release`) and no
 *   other module of the suite holds the session, the previous category is put back and the session is deactivated,
 *   see [resumeOtherApps]; a source replaced by the next `prepare` keeps the hold. See
 *   `docs/kmptoolkit-audio-player/05-platform-notes.md`.
 * @param coroutineContext context for the position-polling coroutine. The default is
 *   [Dispatchers.Main], so that `AVPlayer` — which documents no thread safety and which this engine
 *   creates on the main thread — is read from the same thread that drives it; call the transport
 *   functions from the main thread too. Position updates now need a free main thread (a running
 *   main run loop); pass `Dispatchers.Default` to restore the 3.0 behavior. A [kotlinx.coroutines.Job] in it
 *   is ignored: the player runs under a job of its own, so releasing it never cancels a job that
 *   belongs to the caller.
 * @param resumeOtherApps what becomes of the music or podcast of another app that this player stopped. `true`
 *   (the default) deactivates the session with `notifyOthersOnDeactivation` once the suite lets go of it, so the other
 *   app may go on; `false` leaves it stopped. Another module's wish outweighs `true` where it asked for others to stay
 *   stopped, and `false` where it lowered or paused them and wants them back. Without [managesAudioSession] it has no
 *   effect. It only keeps this player from asking: an app that plays audio of its own outside the suite, which
 *   deactivating the session stops, passes `managesAudioSession = false` here and to the recorder. In the background
 *   the deactivation of a player waits for the foreground. Since 8.0.0.
 * @return a player in [PlayerState.Idle].
 */
@OptIn(ToolkitInternalApi::class)
public fun createAudioPlayer(
    config: AudioPlayerConfig = AudioPlayerConfig(),
    assetBundle: NSBundle = NSBundle.mainBundle,
    assetSubdirectories: List<String> = emptyList(),
    managesAudioSession: Boolean = true,
    coroutineContext: CoroutineContext = Dispatchers.Main,
    resumeOtherApps: Boolean = true,
): AudioPlayer = createAudioPlayer(
    engine = AvPlayerEngine(
        assetBundle = assetBundle,
        assetSubdirectories = assetSubdirectories,
        managesAudioSession = managesAudioSession,
        resumeOtherApps = resumeOtherApps,
    ),
    config = config,
    coroutineContext = coroutineContext,
)
