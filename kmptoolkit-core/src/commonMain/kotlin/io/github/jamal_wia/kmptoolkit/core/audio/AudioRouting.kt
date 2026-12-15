package io.github.jamal_wia.kmptoolkit.core.audio

/**
 * Where sound comes out of the device itself when nothing is connected to carry it.
 *
 * @since 8.0.0
 */
public enum class BuiltInOutput {
    /** The loudspeaker: what a two-way conversation or an assistant needs. */
    LOUDSPEAKER,

    /** The earpiece, for listening with the device at the ear. */
    EARPIECE,
}

/**
 * Where sound actually comes out, as the recorder and the live player report it.
 *
 * @since 8.0.0
 */
public enum class AudioOutputKind { LOUDSPEAKER, EARPIECE, WIRED, USB, BLUETOOTH, OTHER, UNKNOWN }
