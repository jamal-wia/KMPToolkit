package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import kotlin.math.floor

/**
 * The one quantisation of the pipeline: every output receives the values produced here, so the live stream and a
 * lossless file agree value for value. The rule: NaN becomes 0, the sample is scaled in `Double`, rounded with ties
 * away from zero, clamped to the integer range and scaled back. `FLOAT32` keeps the value, limited to [-1, 1].
 */
internal fun quantizeInPlace(samples: FloatArray, offset: Int, length: Int, format: SampleFormat) {
    val scale: Double = when (format) {
        SampleFormat.INT16 -> 32_768.0
        SampleFormat.INT24 -> 8_388_608.0
        SampleFormat.FLOAT32 -> 0.0
    }
    for (index in offset until offset + length) {
        val sample: Float = samples[index]
        samples[index] = when {
            sample.isNaN() -> 0f
            scale == 0.0 -> sample.coerceIn(-1f, 1f)
            else -> {
                val scaled: Double = sample.toDouble() * scale
                val rounded: Double = if (scaled >= 0) floor(scaled + 0.5) else -floor(-scaled + 0.5)
                (rounded.coerceIn(-scale, scale - 1) / scale).toFloat()
            }
        }
    }
}
