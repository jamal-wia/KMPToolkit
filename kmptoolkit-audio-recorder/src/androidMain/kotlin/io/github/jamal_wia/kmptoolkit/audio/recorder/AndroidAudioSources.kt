package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.media.projection.MediaProjection

/**
 * Device audio captured through a [MediaProjection] the app obtained with the user's consent (Android 10 and newer).
 *
 * @param usages which playback usages are captured.
 * @throws IllegalArgumentException when [usages] is empty.
 * @since 8.0.0
 */
public fun AudioSources.Companion.deviceAudio(
    projection: MediaProjection,
    usages: Set<CapturedUsage> = CapturedUsage.ALL,
): AudioSources {
    require(usages.isNotEmpty()) { "usages must not be empty" }
    return ProjectionDeviceSources(projection, usages.toSet())
}

/**
 * Kinds of playback that can be captured.
 *
 * @since 8.0.0
 */
public enum class CapturedUsage {
    MEDIA,
    GAME,
    UNKNOWN,
    ;

    public companion object {
        /** Every usage that can be captured. */
        public val ALL: Set<CapturedUsage> = entries.toSet()
    }
}

internal class ProjectionDeviceSources(
    val projection: MediaProjection,
    val usages: Set<CapturedUsage>,
) : DeviceSources() {
    override fun equals(other: Any?): Boolean =
        other is ProjectionDeviceSources && projection == other.projection && usages == other.usages

    override fun hashCode(): Int = 31 * projection.hashCode() + usages.hashCode()
    override fun toString(): String = "AudioSources.deviceAudio(projection, $usages)"
}
