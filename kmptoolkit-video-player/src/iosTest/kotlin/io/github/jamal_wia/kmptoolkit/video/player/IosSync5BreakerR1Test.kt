package io.github.jamal_wia.kmptoolkit.video.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.currentItem
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter

/**
 * Breaker review of sync-5, round 1 (ticket 7.0.0): the AVPlayer engine's `listener` moved from a `@Volatile` field to a
 * `MutableStateFlow` cell behind an accessor. [VideoPlaybackEngine.setListener] "installs the event sink, replacing any
 * previous one". A volatile field replaced the instance on every write; a cell keeps the old instance when the new one is
 * `equals` to it (decision D-9). Every body runs inside `runOnMainLoop` (hard 20 s bound).
 */
@OptIn(ExperimentalForeignApi::class)
class IosSync5BreakerR1Test {

    private val movie: String by lazy { writeTestMovie("kmptoolkit-video-player-ios-sync5-breaker") }

    /** Equal to every other [EqualListener] with the same [key], yet records into its own list. */
    private class EqualListener(private val key: String) : VideoPlaybackEngineListener {
        val failures: MutableList<Throwable> = mutableListOf()
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) {
            failures += cause
        }
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
        override fun equals(other: Any?): Boolean = other is EqualListener && other.key == key
        override fun hashCode(): Int = key.hashCode()
    }

    private fun newEngine(): AvPlayerVideoEngine = AvPlayerVideoEngine(
        assetBundle = NSBundle.mainBundle,
        assetSubdirectories = emptyList(),
        managesAudioSession = false,
    )

    @Test
    fun `a value equal listener installed second replaces the first and alone hears the next event`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        val first = EqualListener("sink")
        val second = EqualListener("sink")
        engine.setListener(first)
        engine.setListener(second)
        try {
            runOnMainLoop {
                engine.load(VideoSource.File(path))
                val item: AVPlayerItem = assertNotNull(engine.player.currentItem)
                val error: NSError = NSError.errorWithDomain("sync5.breaker", code = 5, userInfo = null)
                NSNotificationCenter.defaultCenter.postNotificationName(
                    AVPlayerItemFailedToPlayToEndTimeNotification!!,
                    `object` = item,
                    userInfo = mapOf<Any?, Any?>(AVPlayerItemFailedToPlayToEndTimeErrorKey to error),
                )
                assertTrue(
                    awaitCondition(5_000L) { first.failures.isNotEmpty() || second.failures.isNotEmpty() },
                    "no failure reached either listener",
                )
                delay(100)
                assertEquals(0, first.failures.size, "the replaced listener must hear nothing (volatile semantics)")
                assertEquals(1, second.failures.size, "the listener installed last must hear the failure")
            }
        } finally {
            engine.release()
        }
    }

    @Test
    fun `a value equal listener installed from a background thread replaces the first`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        val first = EqualListener("sink")
        val second = EqualListener("sink")
        engine.setListener(first)
        onBackgroundThread { engine.setListener(second) }
        try {
            runOnMainLoop {
                engine.load(VideoSource.File(path))
                val item: AVPlayerItem = assertNotNull(engine.player.currentItem)
                val error: NSError = NSError.errorWithDomain("sync5.breaker", code = 6, userInfo = null)
                NSNotificationCenter.defaultCenter.postNotificationName(
                    AVPlayerItemFailedToPlayToEndTimeNotification!!,
                    `object` = item,
                    userInfo = mapOf<Any?, Any?>(AVPlayerItemFailedToPlayToEndTimeErrorKey to error),
                )
                assertTrue(
                    awaitCondition(5_000L) { first.failures.isNotEmpty() || second.failures.isNotEmpty() },
                    "no failure reached either listener",
                )
                delay(100)
                assertEquals(0, first.failures.size, "the replaced listener must hear nothing")
                assertEquals(1, second.failures.size, "the listener installed last must hear the failure")
            }
        } finally {
            engine.release()
        }
    }
}
