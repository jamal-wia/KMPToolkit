package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.withType

/**
 * `kmptoolkit.testguard`: keeps one test worker from living so long that it runs out of memory, for every `Test`
 * task of the project (`jvmTest`, `testAndroidHostTest`, any extra `Test` task a module registers). Applied by
 * `kmptoolkit.library` and `kmptoolkit.library.jvm`, by id to the hosts that apply neither, never copied per module.
 *
 * A Gradle test worker is one JVM that runs many test classes, and each class leaves something behind (a Robolectric
 * sandbox, a static cache, a thread that was never stopped), so with a few thousand classes a worker's heap fills up.
 * A full heap does not fail a test: the worker spends its time collecting, every test in it slows down, and one of
 * them crosses a time limit although it left nothing behind. So:
 *
 *  - **`forkEvery`**: a worker is replaced after `-PtestForkEvery` classes (default 200, 25 for the Android host tests, which run
 *    in Robolectric sandboxes; `0` keeps one worker for the whole task, as Gradle does without it). What one worker accumulates then does not depend on how many workers
 *    the machine runs. It combines with `maxParallelForks` as Gradle defines it: a module that sets
 *    `maxParallelForks = 1` still runs its classes one after another, only in a fresh JVM every 200 classes.
 *  - **the watchdog** ([installTestWorkerWatchdog]): a worker that has run out of memory is ended by that name, with a
 *    class histogram, and a test that hangs is ended with a thread dump.
 */
class TestWorkerGuardConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            val forkEveryProperty: String? = providers.gradleProperty(FORK_EVERY_PROPERTY).orNull
            val settings: WatchdogSettings = WatchdogSettings.of(this)
            tasks.withType<Test>().configureEach {
                this.forkEvery = forkEveryOf(forkEveryProperty, name)
                installTestWorkerWatchdog(this, settings)
            }
        }
    }

    internal companion object {
        const val FORK_EVERY_PROPERTY: String = "testForkEvery"
    }
}

/** The number of classes after which a test worker is replaced when `-PtestForkEvery` is not given. */
internal const val DEFAULT_FORK_EVERY: Long = 200L

/**
 * The same for a Robolectric task (`testAndroidHostTest`): every class of it keeps a sandbox (the Android framework
 * classes, resources and a theme, several hundred megabytes of byte arrays across a few SDK levels), so 200 classes
 * do not fit in the 512 MB heap of the modules that have heavy ones: the worker drowned in collections after 50 to
 * 110 classes (permission, systembars, notification, seen on the final tip). A fresh worker every 25 keeps the heap
 * under half full.
 */
internal const val DEFAULT_FORK_EVERY_ROBOLECTRIC: Long = 25L

/** Whether [taskName] is a task that runs its classes in Robolectric sandboxes (the Android host tests of a module). */
internal fun isRobolectricTask(taskName: String): Boolean = taskName.endsWith("AndroidHostTest")

/**
 * `-PtestForkEvery`: how many classes one worker runs before it is replaced. Unset is 200 (25 for the Android host
 * tests, see [DEFAULT_FORK_EVERY_ROBOLECTRIC]), `0` is one worker.
 */
internal fun forkEveryOf(raw: String?, taskName: String = ""): Long {
    if (raw == null) return if (isRobolectricTask(taskName)) DEFAULT_FORK_EVERY_ROBOLECTRIC else DEFAULT_FORK_EVERY
    val value: Long? = raw.trim().toLongOrNull()
    if (value == null || value < 0) {
        throw GradleException("-PtestForkEvery must be a number of classes, 0 or more (0 keeps one worker); got '$raw'")
    }
    return value
}
