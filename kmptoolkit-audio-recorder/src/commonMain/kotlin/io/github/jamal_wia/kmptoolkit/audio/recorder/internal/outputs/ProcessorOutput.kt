package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessorOutput

/**
 * Calls the processors in declaration order. A processor that throws is reported once and never called again; the
 * others go on.
 */
internal class ProcessorRunner(
    outputs: List<ProcessorOutput>,
    private val onFailed: (OutputId, Throwable) -> Unit,
) {
    private val active: MutableList<ProcessorOutput> = outputs.toMutableList()

    fun process(chunk: AudioChunk) {
        for (output in active.toList()) {
            try {
                output.processor.process(chunk)
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                active.remove(output)
                onFailed(output.id, failure)
            }
        }
    }
}
