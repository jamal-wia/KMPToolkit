package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One block of interleaved samples in [-1, 1]; with [SampleFormat.INT16] or [SampleFormat.INT24] each value is the
 * exact image of the integer.
 *
 * Per collector and track: next.startFrame == previous.startFrame + previous.frameCount + next.droppedFrames.
 *
 * Equality is identity and [toString] does not include the samples. With several collectors every collector gets the
 * same array: treat it as read-only.
 *
 * @param sampleRate frames per second of [samples], [CaptureFormat.sampleRate] of the request.
 * @param track 0 is the microphone or the only or mixed track; 1 is device audio with [TrackLayout.Separate].
 * @param startFrame frames since the recording's frame 0 (the start of the pre-roll), losses included.
 * @param droppedFrames frames this collector or the platform lost right before this chunk.
 * @param captureTimeNanos capture time of the first frame, or null when unknown, on a monotonic clock that is not
 *   the wall clock: `System.nanoTime()` on Android and desktop, the system uptime (which does not count sleep) on
 *   iOS.
 * @throws IllegalArgumentException when the sizes are inconsistent, a counter is negative or [sampleRate] is not
 *   positive.
 * @since 8.0.0
 */
public class AudioChunk(
    public val recordingId: RecordingId,
    public val track: Int,
    public val samples: FloatArray,
    public val channelCount: Int,
    public val sampleRate: Int,
    public val startFrame: Long,
    public val droppedFrames: Long,
    public val captureTimeNanos: Long?,
) {
    init {
        require(track >= 0) { "track must not be negative, was $track" }
        require(channelCount >= 1) { "channelCount must be at least 1, was $channelCount" }
        require(samples.size % channelCount == 0) { "samples must hold whole frames" }
        require(sampleRate > 0) { "sampleRate must be positive, was $sampleRate" }
        require(startFrame >= 0 && droppedFrames >= 0) { "frame counters must not be negative" }
    }

    /** Frames in [samples]. */
    public val frameCount: Int get() = samples.size / channelCount

    /** [startFrame] as time since the recording's frame 0. */
    public val startTime: Duration get() = (startFrame.toDouble() / sampleRate).seconds

    override fun toString(): String =
        "AudioChunk(recordingId=$recordingId, track=$track, frameCount=$frameCount, channelCount=$channelCount, " +
            "sampleRate=$sampleRate, " +
            "startFrame=$startFrame, droppedFrames=$droppedFrames, captureTimeNanos=$captureTimeNanos)"
}
