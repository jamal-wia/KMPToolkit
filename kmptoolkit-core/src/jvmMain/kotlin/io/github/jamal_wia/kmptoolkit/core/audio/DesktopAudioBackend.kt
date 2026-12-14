package io.github.jamal_wia.kmptoolkit.core.audio

/**
 * Which desktop audio implementation the recorder or a live player uses. [NATIVE] needs JDK 22 or newer.
 *
 * @since 8.0.0
 */
public enum class DesktopAudioBackend { AUTO, NATIVE, JAVA_SOUND }
