// timing-hygiene-file: poll-helper awaitFileGone polls the file system, bounded by MAX_TRIES, because a deletion raises no signal
package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

private const val POLL_MS: Long = 10L
private const val MAX_TRIES: Int = 1_000

/** Whether [file] disappears within about ten seconds. */
internal fun awaitFileGone(file: File): Boolean {
    var tries = 0
    while (file.exists() && tries++ < MAX_TRIES) {
        // timing-hygiene-ignore: TH1 poll bounded wait for a file deletion, which signals nothing
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(POLL_MS))
    }
    return !file.exists()
}
