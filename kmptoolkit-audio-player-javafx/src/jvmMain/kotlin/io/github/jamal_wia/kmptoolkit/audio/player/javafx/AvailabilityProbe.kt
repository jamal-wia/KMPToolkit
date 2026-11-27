package io.github.jamal_wia.kmptoolkit.audio.player.javafx

/**
 * Answers [probe], or `false` when it throws anything: a runtime that fails with an `Error` of its own (an
 * `AssertionError`, an `InternalError`, a `NoClassDefFoundError`) is not available, and a probe never throws. Only
 * the two failures a caller cannot recover from, `OutOfMemoryError` and `StackOverflowError`, still propagate.
 */
internal fun answerProbe(probe: () -> Boolean): Boolean = try {
    probe()
} catch (failure: Throwable) {
    if (failure is OutOfMemoryError || failure is StackOverflowError) throw failure
    false
}

