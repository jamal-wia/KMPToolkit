package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 5, unit B, character hostile-engine: a half-installed OpenJFX (one of its jars missing).
 *
 * Sentences checked (`createJavaFxAudioPlayer` KDoc): "Creating the player touches no JavaFX class: a missing OpenJFX
 * runtime, or a machine where the JavaFX toolkit cannot start ..., is reported by prepare as a PlayerState.Error whose
 * cause is JavaFxAudioPlayerException.RuntimeUnavailable"; `isJavaFxAudioPlayerAvailable` "Never throws, and remembers a
 * permanent failure"; `mapJavaFxFailure` "no video type reaches a consumer".
 */
class PartialJavaFxAdvB5Test {

    private fun runWithout(jarPrefix: String, scenarioClass: Class<*>) {
        val entries: List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
        val kept: List<String> = entries.filterNot { File(it).name.startsWith(jarPrefix) }
        assertTrue(kept.size < entries.size, "control: $jarPrefix was on the test classpath")
        assertTrue(
            kept.any { File(it).name.startsWith("javafx-") },
            "control: the other OpenJFX jars stay visible, so the runtime is partial and not empty",
        )
        URLClassLoader(
            kept.map { File(it).toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        ).use { isolated: URLClassLoader ->
            @Suppress("UNCHECKED_CAST")
            val scenario: Callable<String> = isolated
                .loadClass(scenarioClass.name)
                .getDeclaredConstructor()
                .newInstance() as Callable<String>
            val thread: Thread = Thread.currentThread()
            val previous: ClassLoader? = thread.contextClassLoader
            thread.contextClassLoader = isolated
            try {
                assertEquals(PartialJavaFxAdvB5Scenario.PASSED, scenario.call())
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    @Test
    fun `without javafx media the player is created and prepare reports the runtime unavailable`() {
        runWithout("javafx-media", MediaMissingAdvB5Scenario::class.java)
    }

    @Test
    fun `without javafx graphics the player is created and prepare reports the runtime unavailable`() {
        runWithout("javafx-graphics", GraphicsMissingAdvB5Scenario::class.java)
    }
}
