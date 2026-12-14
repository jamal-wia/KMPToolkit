package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The lost-device check every host shares: a running stream is lost once it has waited [limit] without any progress, or
 * [present] says its device no longer exists. A device that was pulled out may neither move sound nor fail, while one
 * that is only slow (a Bluetooth headset switching profiles holds its output for seconds) must not be given up, hence
 * the generous limit. Looks every [tick] on [scope].
 */
@ToolkitInternalApi
public class DesktopStallWatch(
    private val scope: CoroutineScope,
    private val tick: Duration = 1.seconds,
    private val limit: Duration = 4.seconds,
    private val present: () -> Boolean = { true },
) {
    /**
     * Watches one run of a stream until the returned job is cancelled. [progress] is a count that grows whenever sound
     * moves; time in which [waiting] is false (the stream is busy in the caller's code) does not count. [onLost] is
     * called once.
     */
    public fun watch(progress: () -> Long, waiting: () -> Boolean = { true }, onLost: () -> Unit): Job = scope.launch {
        var seen: Long = progress()
        var idle: Duration = Duration.ZERO
        while (idle < limit) {
            delay(tick)
            if (!present()) break
            val now: Long = progress()
            idle = if (waiting() && now == seen) idle + tick else Duration.ZERO
            seen = now
        }
        onLost()
    }
}
