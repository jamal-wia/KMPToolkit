package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec

/**
 * The one quantisation of the pipeline: every output receives the values produced here, so the live stream and a
 * lossless file agree value for value. The rule is the one of [WavCodec.quantize].
 */
internal fun quantizeInPlace(samples: FloatArray, offset: Int, length: Int, format: SampleFormat) {
    WavCodec.quantize(samples, offset, length, format)
}
