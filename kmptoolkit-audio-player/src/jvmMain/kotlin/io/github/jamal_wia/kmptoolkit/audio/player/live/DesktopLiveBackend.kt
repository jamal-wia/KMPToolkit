package io.github.jamal_wia.kmptoolkit.audio.player.live

/**
 * Which desktop audio implementation a live player uses. [Native] needs JDK 22 or newer.
 *
 * @since 8.0.0
 */
public enum class DesktopLiveBackend { Auto, Native, JavaSound }
