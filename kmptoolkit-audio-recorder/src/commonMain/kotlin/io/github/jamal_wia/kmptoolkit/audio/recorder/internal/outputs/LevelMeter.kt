package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import io.github.jamal_wia.kmptoolkit.audio.recorder.LevelReading
import io.github.jamal_wia.kmptoolkit.audio.recorder.LevelSettings
import io.github.jamal_wia.kmptoolkit.audio.recorder.normalizedLevel
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.time.Duration

/** Frames that [duration] takes at [sampleRate], rounded to the nearest. */
internal fun framesOf(duration: Duration, sampleRate: Int): Long =
    (duration.inWholeMicroseconds.toDouble() * sampleRate / 1_000_000.0).roundToLong()

/**
 * Level and silence of the recorded audio, one reading per window of frames. Peak and RMS are the loudest channel.
 * A gap starts a new window. One owner: the pipeline coroutine.
 */
internal class LevelMeter(
    private val settings: LevelSettings,
    sampleRate: Int,
    private val channelCount: Int,
    private val onReading: (LevelReading) -> Unit,
    private val onSilence: (silent: Boolean, position: Long) -> Unit,
) {
    private val windowFrames: Int = framesOf(settings.window, sampleRate).coerceAtLeast(1).toInt()
    private val holdFrames: Long = framesOf(settings.silenceHold, sampleRate)
    private val peaks: FloatArray = FloatArray(channelCount)
    private val squares: DoubleArray = DoubleArray(channelCount)
    private var inWindow: Int = 0
    private var windowStart: Long = 0
    private var quietFrames: Long = 0
    private var silent: Boolean = false

    fun feed(samples: FloatArray, position: Long) {
        for (frame in 0 until samples.size / channelCount) {
            if (inWindow == 0) windowStart = position + frame
            for (channel in 0 until channelCount) {
                val value: Float = samples[frame * channelCount + channel]
                peaks[channel] = maxOf(peaks[channel], abs(value))
                squares[channel] += value.toDouble() * value
            }
            if (++inWindow == windowFrames) closeWindow()
        }
    }

    private fun closeWindow() {
        var peak = 0f
        var square = 0.0
        for (channel in 0 until channelCount) {
            peak = maxOf(peak, peaks[channel])
            square = maxOf(square, squares[channel])
        }
        val peakDbfs: Float = 20f * log10(peak)
        val rmsDbfs: Float = 20f * log10(sqrt(square / windowFrames).toFloat())
        val end: Long = windowStart + windowFrames
        onReading(LevelReading(windowStart, peakDbfs, rmsDbfs, normalizedLevel(peakDbfs, settings.floorDbfs)))
        if (peakDbfs <= settings.silenceThresholdDbfs) {
            quietFrames += windowFrames
            if (!silent && quietFrames >= holdFrames) {
                silent = true
                onSilence(true, end)
            }
        } else {
            quietFrames = 0
            if (silent) {
                silent = false
                onSilence(false, end)
            }
        }
        reset()
    }

    /** Drops the unfinished window. */
    fun reset() {
        inWindow = 0
        peaks.fill(0f)
        squares.fill(0.0)
    }
}
