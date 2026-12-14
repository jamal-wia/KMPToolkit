package io.github.jamal_wia.kmptoolkit.core.audio

/**
 * Why something cannot be done, shared by the audio modules of the suite.
 *
 * @param minimumPlatformVersion the version that would be enough, where one exists.
 * @since 8.0.0
 */
public class Unsupported(
    public val code: UnsupportedCode,
    public val minimumPlatformVersion: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Unsupported && code == other.code &&
            minimumPlatformVersion == other.minimumPlatformVersion

    override fun hashCode(): Int = 31 * code.hashCode() + (minimumPlatformVersion?.hashCode() ?: 0)

    override fun toString(): String = "Unsupported(code=$code, minimumPlatformVersion=$minimumPlatformVersion)"
}

/**
 * Typed reason of [Unsupported].
 *
 * @since 8.0.0
 */
public enum class UnsupportedCode {
    PLATFORM_CANNOT,
    OS_VERSION_TOO_OLD,
    UNSUPPORTED_RUNTIME,
    HARDWARE_ABSENT,
    COMBINATION_NOT_OFFERED,
    NOT_PERMITTED_BY_SOURCE_APP,
    OPTIONAL_MODULE_MISSING,
}
