@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The device list, true whether or not a recording is open: [value] asks the platform, and every collector observes
 * the platform for exactly as long as it collects, so that nothing stays registered for a list nobody watches.
 */
internal class DeviceListFlow<T>(
    private val list: () -> List<T>,
    private val observe: (onChange: () -> Unit) -> AutoCloseable,
) : StateFlow<List<T>> {
    override val value: List<T> get() = list()

    override val replayCache: List<List<T>> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<List<T>>): Nothing {
        val latest: MutableStateFlow<List<T>> = MutableStateFlow(list())
        // Changes come on a thread of their own: an update reads the list again when another write got in between.
        val observation: AutoCloseable = observe { latest.update { list() } }
        try {
            // A change between the first read and the registration is not lost.
            latest.update { list() }
            latest.collect(collector)
        } finally {
            observation.close()
        }
    }
}
