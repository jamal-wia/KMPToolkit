package io.github.jamal_wia.kmptoolkit.video.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import platform.AVFoundation.AVPlayer
import platform.Foundation.NSBundle

/**
 * Creates a [VideoPlayer] backed by `AVPlayer`.
 *
 * @param assetBundle / [assetSubdirectories] where [VideoSource.Asset] is looked up: the bundle root
 *   first, then each subdirectory in order (Compose Multiplatform apps pass `listOf("compose-resources")`).
 * @param managesAudioSession whether the player holds the shared `AVAudioSession` for movie playback from the
 *   first `play` until the source is released, through the coordinator the suite's audio modules share. A
 *   `prepare` claims nothing, so it works during a phone call; a play the system refuses is reported through
 *   [VideoPlayer.playRefusalFlow] and leaves the source loaded. Left `true` because without it the sound is muted
 *   by the ringer switch. Set it to `false` when the app configures the session itself, for example for its own
 *   recording or audio engine. When the player lets go (`unload`, `release`) and no other module of the suite holds
 *   the session, the previous category is put back and the session is deactivated, see [resumeOtherApps]; a source
 *   replaced by the next `prepare` keeps the hold. See `docs/kmptoolkit-video-player/05-platform-notes.md`.
 * @param coroutineContext hosts the position-polling coroutine. A [kotlinx.coroutines.Job] in it is
 *   ignored: the player runs under a job of its own, so releasing it never cancels a job that belongs
 *   to the caller.
 * @param resumeOtherApps what becomes of the music or podcast of another app that this player stopped. `true`
 *   (the default) deactivates the session with `notifyOthersOnDeactivation` once the suite lets go of it, so the other
 *   app may go on; `false` leaves it stopped. Another module's wish outweighs `true` where it asked for others to stay
 *   stopped, and `false` where it lowered or paused them and wants them back. Without [managesAudioSession] it has no
 *   effect. It only keeps this player from asking: an app that plays audio of its own outside the suite, which
 *   deactivating the session stops, passes `managesAudioSession = false` here and to the recorder. In the background
 *   the deactivation of a player waits for the foreground. Since 8.0.0.
 */
@OptIn(ToolkitInternalApi::class)
public fun createVideoPlayer(
    config: VideoPlayerConfig = VideoPlayerConfig(),
    assetBundle: NSBundle = NSBundle.mainBundle,
    assetSubdirectories: List<String> = emptyList(),
    managesAudioSession: Boolean = true,
    coroutineContext: CoroutineContext = Dispatchers.Default,
    resumeOtherApps: Boolean = true,
): VideoPlayer = createVideoPlayer(
    engine = AvPlayerVideoEngine(
        assetBundle = assetBundle,
        assetSubdirectories = assetSubdirectories,
        managesAudioSession = managesAudioSession,
        resumeOtherApps = resumeOtherApps,
    ),
    config = config,
    coroutineContext = coroutineContext,
)

/**
 * The `AVPlayer` behind a player this module created, for `kmptoolkit-video-player-compose` to
 * attach an `AVPlayerLayer` to; `null` for a player over any other engine. Main thread only.
 *
 * The instance is stable for the player's whole life — created on first access (so a layer can be
 * attached before the first `prepare`), kept across sources, and merely emptied by `release` — so
 * the layer needs attaching once.
 */
@ToolkitInternalApi
public fun VideoPlayer.avPlayerOrNull(): AVPlayer? =
    ((this as? EngineVideoPlayer)?.engine as? AvPlayerVideoEngine)?.player
