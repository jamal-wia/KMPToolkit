package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * Maps a loudness in dBFS onto the `0f..1f` scale [AudioRecorder.level] publishes: [floorDbfs] and
 * anything quieter is `0f`, full scale (0 dBFS) and anything louder is `1f`, and the range between
 * is linear in decibels.
 *
 * Linear in decibels rather than in amplitude because that is how loudness is perceived: on an
 * amplitude scale ordinary speech would sit in the bottom few percent of the meter and a quiet voice
 * would not move it at all.
 *
 * Common code, so both platforms produce the same bar for the same voice and the mapping is tested
 * once. `NaN` is treated as silence — a meter that cannot read a value has nothing to show.
 *
 * @param dbfs the measured peak, `<= 0`; [Float.NEGATIVE_INFINITY] for digital silence.
 * @param floorDbfs the value that maps to `0f`; negative, as [AudioRecorderConfig.levelFloorDbfs]
 *   guarantees.
 */
internal fun normalizedLevel(dbfs: Float, floorDbfs: Float): Float = when {
    dbfs.isNaN() || dbfs <= floorDbfs -> 0f
    dbfs >= 0f -> 1f
    else -> (dbfs - floorDbfs) / -floorDbfs
}

/**
 * The level of one window of audio.
 *
 * @param position frame position of the window.
 * @param normalized [peakDbfs] mapped to 0..1 with the request's floor.
 * @since 8.0.0
 */
public class LevelReading(
    public val position: Long,
    public val peakDbfs: Float,
    public val rmsDbfs: Float,
    public val normalized: Float,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is LevelReading && position == other.position && peakDbfs.equals(other.peakDbfs) &&
            rmsDbfs.equals(other.rmsDbfs) && normalized.equals(other.normalized)

    override fun hashCode(): Int {
        var result: Int = position.hashCode()
        result = 31 * result + peakDbfs.hashCode()
        result = 31 * result + rmsDbfs.hashCode()
        return 31 * result + normalized.hashCode()
    }

    override fun toString(): String =
        "LevelReading(position=$position, peakDbfs=$peakDbfs, rmsDbfs=$rmsDbfs, normalized=$normalized)"
}
