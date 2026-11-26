package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.Volatile
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.rate
import platform.AVFoundation.seekToTime
import platform.AVFoundation.volume
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSBundle
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSURL
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * [PlaybackEngine] backed by `AVFoundation.AVPlayer`.
 *
 * @param assetBundle bundle searched for [AudioSource.Asset]; see `createAudioPlayer` in this
 *   source set.
 * @param assetSubdirectories bundle subdirectories searched after the bundle root.
 * @param managesAudioSession whether to switch the shared `AVAudioSession` to the playback category.
 */
@OptIn(ExperimentalForeignApi::class)
internal class AvPlayerEngine(
    private val assetBundle: NSBundle,
    private val assetSubdirectories: List<String>,
    private val managesAudioSession: Boolean,
) : PlaybackEngine {

    private var player: AVPlayer? = null
    private var completionObserver: NSObjectProtocol? = null
    private var listener: PlaybackEngineListener? = null

    /** Whether an `AVPlayer` is held; a test hook for "a failed or cancelled load leaves nothing". */
    internal val hasPlayer: Boolean get() = player != null

    /**
     * Bumped by every [release]. The end-of-item block runs on whichever thread posts the
     * notification, so removing the observer does not stop one that is already running; each block
     * compares the value it captured against this one and drops itself when its load is gone.
     */
    private val generation: MutableStateFlow<Int> = MutableStateFlow(0)

    /** The rate [start] plays at. Remembered because a paused AVPlayer cannot be told it yet. */
    private var speed: Float = NORMAL_SPEED

    // The volume and looping the player last asked for; they outlive every load, so each load applies them again.
    @Volatile
    private var volume: Float = NORMAL_VOLUME

    @Volatile
    private var looping: Boolean = false

    override fun setListener(listener: PlaybackEngineListener?) {
        this.listener = listener
    }

    override suspend fun load(source: AudioSource) {
        release()

        // A load that throws or is cancelled leaves nothing playable behind (see PlaybackEngine):
        // without this the failed AVPlayer, its item and the end-of-item observer would stay held
        // until the next load, unload or release.
        try {
            val url: NSURL = resolveUrl(source)

            withContext(Dispatchers.Main) {
                if (managesAudioSession) activateAudioSession()

                val item = AVPlayerItem(uRL = url)
                val created = AVPlayer(playerItem = item)
                created.volume = volume
                player = created
                observeCompletion(item)
            }

            awaitReadyToPlay()
        } catch (failure: Throwable) {
            release()
            throw failure
        }
    }

    override fun start() {
        val current: AVPlayer = player ?: return
        current.play()
        // Right after play() the player is usually still waiting to reach its rate rather than
        // playing, so a rate pushed only while "playing" would be lost here. Assigning it now is
        // what makes a chosen speed hold from the very first play and on every resume.
        current.rate = speed
    }

    override fun pause() {
        player?.pause()
    }

    override fun seekTo(positionMs: Long) {
        val current: AVPlayer = player ?: return
        current.seekToTime(
            CMTimeMakeWithSeconds(
                // Saturated: a relative skip in a source of unknown length can arrive up to Long.MAX_VALUE,
                // at the edge of CMTime's Int64 value; an invalid CMTime is a needless risk.
                seconds = positionMs.coerceIn(0L, MAX_SEEK_MS) / MILLIS_PER_SECOND,
                preferredTimescale = CM_TIME_TIMESCALE,
            )
        )
    }

    override fun setSpeed(speed: Float) {
        this.speed = speed
        val current: AVPlayer = player ?: return
        // Assigning a non-zero rate to a paused AVPlayer resumes it, so the rate is only pushed while
        // the player is meant to be moving (a non-zero rate, whether or not it is buffering); a
        // paused one picks the remembered speed up in start().
        if (current.rate != 0f) current.rate = speed
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        // AVPlayer is touched on the main queue only.
        dispatch_async(dispatch_get_main_queue()) { player?.volume = this.volume }
    }

    override fun setLooping(looping: Boolean) {
        this.looping = looping
    }

    override fun durationMs(): Long = player?.currentItem?.duration.toMillis()

    override fun positionMs(): Long = player?.currentTime().toMillis()

    override fun release() {
        completionObserver?.let { observer: NSObjectProtocol ->
            NSNotificationCenter.defaultCenter.removeObserver(observer)
        }
        completionObserver = null
        generation.update { it + 1 }
        player?.pause()
        player = null
    }

    /**
     * Polls `AVPlayerItem.status` until the item is playable or has failed.
     *
     * Polling rather than KVO: `addObserver(forKeyPath:)` has no Kotlin/Native-safe binding that
     * does not risk observing a deallocated object, and this loop runs only during loading, at most
     * a few dozen iterations, then stops. It is also naturally cancellable, which is what makes
     * `prepare()`'s cancellation contract hold on iOS.
     */
    private suspend fun awaitReadyToPlay() {
        while (true) {
            val item: AVPlayerItem = player?.currentItem ?: error("Player was released while loading")
            when (item.status) {
                AVPlayerItemStatusReadyToPlay -> return
                AVPlayerItemStatusFailed -> error(
                    "AVPlayerItem failed: " + (item.error?.localizedDescription ?: "unknown error")
                )

                else -> delay(STATUS_POLL_INTERVAL_MS)
            }
        }
    }

    private fun resolveUrl(source: AudioSource): NSURL = when (source) {
        is AudioSource.Asset -> resolveAssetUrl(source.path)
            ?: throw IllegalArgumentException("Asset not found in bundle: ${source.path}")

        is AudioSource.File -> NSURL.fileURLWithPath(source.path)
        is AudioSource.Remote -> NSURL.URLWithString(source.url)
            ?: throw IllegalArgumentException("Not a valid URL: ${source.url}")
    }

    private fun resolveAssetUrl(path: String): NSURL? {
        val name: String = path.substringBeforeLast(".")
        val extension: String = path.substringAfterLast(".", "")
        val roots: List<String?> = listOf(null) + assetSubdirectories
        return roots.firstNotNullOfOrNull { subdirectory: String? ->
            assetBundle.URLForResource(
                name = name,
                withExtension = extension,
                subdirectory = subdirectory,
            )
        }
    }

    private fun activateAudioSession() {
        val session: AVAudioSession = AVAudioSession.sharedInstance()
        session.setCategory(AVAudioSessionCategoryPlayback, error = null)
        session.setActive(true, error = null)
    }

    private fun observeCompletion(item: AVPlayerItem) {
        val captured: Int = generation.value
        completionObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemDidPlayToEndTimeNotification,
            `object` = item,
            queue = null,
        ) { _ ->
            if (generation.value == captured) {
                if (looping) restartLooping(captured) else listener?.onCompleted()
            }
        }
    }

    /** The end of a looping source: back to 0 and on, on the main queue, unless the load is gone by then. */
    private fun restartLooping(captured: Int) {
        dispatch_async(dispatch_get_main_queue()) {
            if (generation.value != captured) return@dispatch_async
            val current: AVPlayer = player ?: return@dispatch_async
            current.seekToTime(CMTimeMakeWithSeconds(seconds = 0.0, preferredTimescale = CM_TIME_TIMESCALE))
            current.play()
            current.rate = speed
        }
    }

    private fun CValue<CMTime>?.toMillis(): Long {
        val time: CValue<CMTime> = this ?: return 0L
        val seconds: Double = CMTimeGetSeconds(time)
        if (seconds.isNaN() || seconds.isInfinite() || seconds <= 0.0) return 0L
        return (seconds * MILLIS_PER_SECOND).toLong()
    }

    private companion object {
        const val MILLIS_PER_SECOND: Double = 1000.0
        const val MAX_SEEK_MS: Long = Int.MAX_VALUE.toLong()

        /** `CMTime` timescale of 1/1000 s, i.e. millisecond resolution. */
        const val CM_TIME_TIMESCALE: Int = 1000
        const val STATUS_POLL_INTERVAL_MS: Long = 20L
        const val NORMAL_SPEED: Float = 1.0f
        const val NORMAL_VOLUME: Float = 1.0f
    }
}
