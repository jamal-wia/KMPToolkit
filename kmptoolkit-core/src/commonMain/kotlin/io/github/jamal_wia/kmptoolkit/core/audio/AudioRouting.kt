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

/**
 * What the audio of other apps does while the suite's recorder or live player is at work.
 *
 * How far a platform can honour each value is in the module's platform notes; a value it cannot honour is refused,
 * never silently replaced.
 *
 * @since 8.0.0
 */
public enum class OtherAppsAudio {
    /** It stops, and is not told that it may go on. */
    STOP,

    /** It pauses, and may go on afterwards. */
    PAUSE,

    /** It goes on, lowered. */
    DUCK,

    /** It goes on as it was, and may be heard by a microphone that records meanwhile. */
    MIX,
}
