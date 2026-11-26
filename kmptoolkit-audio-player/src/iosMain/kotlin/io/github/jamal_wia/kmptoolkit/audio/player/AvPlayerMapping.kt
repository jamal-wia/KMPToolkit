package io.github.jamal_wia.kmptoolkit.audio.player

import platform.AVFoundation.AVPlayerTimeControlStatus
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVPlayerWaitingWhileEvaluatingBufferingRateReason
import platform.Foundation.NSError
import platform.Foundation.NSUnderlyingErrorKey

// Pure translations from what AVFoundation reports to what PlaybackEngineListener promises, kept
// apart from AvPlayerEngine so they are testable without media. An audio copy of the helpers of
// kmptoolkit-video-player's AvPlayerMapping.kt: the audio module does not depend on the video one.

/**
 * Whether the player is stalled waiting for data. `WaitingToPlayAtSpecifiedRate` alone is not
 * enough: AVPlayer passes through it with the "evaluating buffering rate" reason on every start,
 * local files included, for a few milliseconds, so reporting that would flash a spinner on every
 * `play()`. If the data really is short, the reason moves on to "to minimize stalls" and this
 * reports it.
 */
internal fun isStalled(status: AVPlayerTimeControlStatus, waitingReason: String?): Boolean =
    status == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate &&
        waitingReason != AVPlayerWaitingWhileEvaluatingBufferingRateReason

/** An `AVPlayerItem` failure as the exception the player reports through `PlayerState.Error`. */
internal fun itemFailure(error: NSError?): IllegalStateException = IllegalStateException(
    if (error == null) {
        "AVPlayerItem failed: unknown error"
    } else {
        val underlying: NSError? = error.userInfo[NSUnderlyingErrorKey] as? NSError
        val cause: String = if (underlying == null) "" else " [underlying ${underlying.domain} ${underlying.code}: ${underlying.localizedDescription}]"
        "AVPlayerItem failed (${error.domain} ${error.code}): ${error.localizedDescription}$cause"
    }
)
