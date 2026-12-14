package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp

/** An engine whose two tracks can arrive at rates of their own, which the recorder has to convert one by one. */
internal interface PerTrackRates {
    /** For two tracks the rate each arrives at where it is not the requested one, else `null`; `null` for one track. */
    val trackRates: List<Int?>?
}
