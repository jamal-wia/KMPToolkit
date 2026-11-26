package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Holds whether or not JavaFX can run here: never skipped headless. */
class JavaFxAudioNoRuntimeTest {

    @Test
    fun `on a classpath without OpenJFX the player is created and prepare reports the runtime unavailable`() {
        val entries: List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
        val kept: List<String> = entries.filterNot { File(it).name.startsWith("javafx-") }
        assertTrue(kept.size < entries.size, "expected the OpenJFX jars on the test classpath: $entries")

        // Child of the platform loader, not of the test's: nothing here can reach an OpenJFX class.
        URLClassLoader(
            kept.map { File(it).toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        ).use { isolated: URLClassLoader ->
            @Suppress("UNCHECKED_CAST")
            val scenario: Callable<String> = isolated
                .loadClass(NoJavaFxAudioScenario::class.java.name)
                .getDeclaredConstructor()
                .newInstance() as Callable<String>
            // kotlin.test finds its asserter, and the engine its assets, through the context loader.
            val thread: Thread = Thread.currentThread()
            val previous: ClassLoader? = thread.contextClassLoader
            thread.contextClassLoader = isolated
            try {
                assertEquals(NoJavaFxAudioScenario.PASSED, scenario.call())
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }
}
