package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import kotlin.math.PI
import kotlin.math.sin

/**
 * [frames] frames of a sine of [frequency] hertz, the same in every channel, starting at frame [startFrame] of the
 * tone, so that consecutive calls join without a click.
 *
 * @since 8.0.0
 */
public fun sineSamples(
    frames: Int,
    sampleRate: Int,
    frequency: Double,
    amplitude: Float = 1f,
    channelCount: Int = 1,
    startFrame: Long = 0,
): FloatArray {
    require(frames >= 0 && sampleRate > 0 && channelCount > 0) { "frames, sampleRate and channelCount out of range" }
    return FloatArray(frames * channelCount) { index ->
        val frame: Long = startFrame + index / channelCount
        (sin(2.0 * PI * frequency * frame / sampleRate) * amplitude).toFloat()
    }
}
