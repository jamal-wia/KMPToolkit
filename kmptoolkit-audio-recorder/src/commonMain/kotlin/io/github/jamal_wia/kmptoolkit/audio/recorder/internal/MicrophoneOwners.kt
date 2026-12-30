package io.github.jamal_wia.kmptoolkit.audio.recorder.internal

import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingId
import kotlinx.coroutines.flow.MutableStateFlow

/** Who holds the microphone: one recording per process. */
internal class MicrophoneOwners {
    class Claim(val id: RecordingId)

    private val owner: MutableStateFlow<Claim?> = MutableStateFlow(null)

    /** The recording holding the microphone now. */
    val current: RecordingId? get() = owner.value?.id

    /** The claim, or `null` when somebody else holds the microphone. */
    fun claim(id: RecordingId): Claim? {
        val claim = Claim(id)
        return if (owner.compareAndSet(null, claim)) claim else null
    }

    /** Idempotent; a claim that no longer holds the microphone releases nothing. */
    fun release(claim: Claim) {
        owner.compareAndSet(claim, null)
    }

    companion object {
        val process: MicrophoneOwners = MicrophoneOwners()
    }
}
