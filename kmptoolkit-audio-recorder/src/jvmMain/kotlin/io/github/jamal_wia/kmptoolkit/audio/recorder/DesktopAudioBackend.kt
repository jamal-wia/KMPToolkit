package io.github.jamal_wia.kmptoolkit.audio.recorder

/**
 * Which desktop audio implementation to use. [Native] needs JDK 22 or newer.
 *
 * @since 8.0.0
 */
public enum class DesktopAudioBackend { Auto, Native, JavaSound }
