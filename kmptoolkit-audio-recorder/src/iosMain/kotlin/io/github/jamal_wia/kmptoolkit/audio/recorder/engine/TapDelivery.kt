package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

/**
 * Turns tap buffers into blocks. A buffer that cannot be converted or delivered is counted, and reported as lost by
 * the next block. Used from one tap thread.
 */
internal class TapDelivery(
    private val sampleRate: Int,
    private val channelCount: Int,
    private val inputSampleRate: Int,
    private val onBlock: (CaptureBlock) -> Unit,
) {
    private var lost: Long = 0

    fun deliver(inputFrames: Int, hostTimeNanos: Long?, convert: () -> FloatArray) {
        try {
            val samples: FloatArray = convert()
            if (samples.isEmpty()) return
            onBlock(CaptureBlock(samples, samples.size / channelCount, hostTimeNanos, lost, channelCount))
            lost = 0
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") broken: Throwable) {
            // Nothing may escape into the audio thread; the frames are reported instead.
            lost += inputFrames.toLong() * sampleRate / inputSampleRate
        }
    }
}
