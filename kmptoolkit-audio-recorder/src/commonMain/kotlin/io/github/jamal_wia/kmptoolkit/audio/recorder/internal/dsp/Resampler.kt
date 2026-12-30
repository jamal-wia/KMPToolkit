package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

private const val PHASES: Int = 256
private const val BASE_TAPS: Int = 96
private const val KAISER_BETA: Double = 8.0
/**
 * Puts the end of the transition band at the lower Nyquist frequency, so that nothing above it folds back. With
 * [BASE_TAPS] taps the band is about a tenth of that frequency wide: at a 16 kHz output the response is flat to
 * 7 kHz and 80 dB down from 8 kHz.
 */
private const val CUTOFF_MARGIN: Double = 0.93

/**
 * A streaming windowed-sinc (Kaiser) sample-rate converter for interleaved audio: 256 phases with linear
 * interpolation between them, 96 taps at the lower of the two rates (3 ms of delay at 48 kHz to 16 kHz). Output frame `n` is the input at time
 * `n * inputRate / outputRate`, computed in whole numbers, so positions never drift however the input is cut into
 * calls. One owner; not thread-safe.
 */
internal class Resampler(
    private val inputRate: Int,
    private val outputRate: Int,
    private val channelCount: Int,
) {
    init {
        require(inputRate > 0 && outputRate > 0) { "rates must be positive" }
        require(channelCount > 0) { "channelCount must be positive" }
    }

    // Longer when decimating, so that the transition band stays the same at the output rate.
    private val taps: Int = BASE_TAPS * ((inputRate + outputRate - 1) / outputRate).coerceAtLeast(1)
    private val half: Int = taps / 2
    private val table: Array<FloatArray> = buildTable()

    /** Input frames from index [base] of the stream, starting with the silence before it. */
    private var buffer: FloatArray = FloatArray(half * channelCount)
    private var base: Long = -half.toLong()
    private var received: Long = 0
    private var produced: Long = 0

    /** How far the next output frame lies before the next input frame. */
    fun pendingNanos(): Long =
        ((received * outputRate - produced * inputRate) / outputRate).coerceAtLeast(0) * 1_000_000_000L / inputRate

    /** Takes [frames] frames from [offset] and returns the output frames that are now determined. */
    fun process(input: FloatArray, offset: Int = 0, frames: Int = (input.size - offset) / channelCount): FloatArray {
        append(input, offset, frames)
        received += frames
        // Output n needs the input up to index floor(n * in / out) + half.
        val available: Long = received - half
        val end: Long = if (available <= 0) 0 else (available * outputRate + inputRate - 1) / inputRate
        return produce(end)
    }

    /** The rest of the output, as if silence followed; call once at the end of the stream. */
    fun flush(): FloatArray {
        append(FloatArray(taps * channelCount), 0, taps)
        return produce((received * outputRate + inputRate - 1) / inputRate)
    }

    private fun append(input: FloatArray, offset: Int, frames: Int) {
        val grown = FloatArray(buffer.size + frames * channelCount)
        buffer.copyInto(grown)
        input.copyInto(grown, buffer.size, offset, offset + frames * channelCount)
        buffer = grown
    }

    private fun produce(end: Long): FloatArray {
        val count: Int = (end - produced).coerceAtLeast(0).toInt()
        val output = FloatArray(count * channelCount)
        for (n in 0 until count) {
            val scaled: Long = produced * inputRate
            val index: Long = scaled / outputRate
            val phase: Double = (scaled % outputRate).toDouble() * PHASES / outputRate
            val row: Int = phase.toInt()
            val blend: Double = phase - row
            val first: Int = (index - half + 1 - base).toInt()
            for (channel in 0 until channelCount) {
                var low = 0.0
                var high = 0.0
                var at: Int = first * channelCount + channel
                for (tap in 0 until taps) {
                    val sample: Float = buffer[at]
                    low += sample * table[row][tap]
                    high += sample * table[row + 1][tap]
                    at += channelCount
                }
                output[n * channelCount + channel] = (low + (high - low) * blend).toFloat()
            }
            produced++
        }
        trim()
        return output
    }

    /** Drops the input no later output can need. */
    private fun trim() {
        val needed: Long = produced * inputRate / outputRate - half + 1
        val drop: Int = (needed - base).coerceIn(0L, (buffer.size / channelCount).toLong()).toInt()
        if (drop == 0) return
        buffer = buffer.copyOfRange(drop * channelCount, buffer.size)
        base += drop
    }

    // Kept in single precision: half the memory, and its rounding lies far below the stopband.
    private fun buildTable(): Array<FloatArray> {
        val cutoff: Double = minOf(1.0, outputRate.toDouble() / inputRate) * CUTOFF_MARGIN
        val norm: Double = bessel(KAISER_BETA)
        return Array(PHASES + 1) { phase ->
            val fraction: Double = phase.toDouble() / PHASES
            val row = DoubleArray(taps) { tap ->
                val t: Double = tap - half + 1 - fraction
                val x: Double = t / half
                val window: Double = if (abs(x) >= 1.0) 0.0 else bessel(KAISER_BETA * sqrt(1.0 - x * x)) / norm
                val argument: Double = PI * cutoff * t
                val sinc: Double = if (argument == 0.0) 1.0 else sin(argument) / argument
                cutoff * sinc * window
            }
            // Unit gain at DC for every phase.
            val sum: Double = row.sum()
            FloatArray(taps) { tap -> (row[tap] / sum).toFloat() }
        }
    }

    /** The modified Bessel function of the first kind, order 0, by its series. */
    private fun bessel(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        var k = 1
        while (term > sum * 1e-16) {
            term *= (x / (2.0 * k)) * (x / (2.0 * k))
            sum += term
            k++
        }
        return sum
    }
}
