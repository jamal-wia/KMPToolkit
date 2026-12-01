package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Adversarial round 2, unit B, character lifecycle-chaos: see [NoJavaFxLifecycleAdvB2Scenario]. */
class NoJavaFxLifecycleAdvB2Test {

    @Test
    fun `without OpenJFX eight chaos-driven players stay typed, never play and never hang`() {
        val entries: List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
        val kept: List<String> = entries.filterNot { File(it).name.startsWith("javafx-") }
        assertTrue(kept.size < entries.size, "control: the OpenJFX jars were on the test classpath")
        URLClassLoader(
            kept.map { File(it).toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        ).use { isolated: URLClassLoader ->
            @Suppress("UNCHECKED_CAST")
            val scenario: Callable<String> = isolated
                .loadClass(NoJavaFxLifecycleAdvB2Scenario::class.java.name)
                .getDeclaredConstructor()
                .newInstance() as Callable<String>
            val thread: Thread = Thread.currentThread()
            val previous: ClassLoader? = thread.contextClassLoader
            thread.contextClassLoader = isolated
            try {
                assertEquals(NoJavaFxLifecycleAdvB2Scenario.PASSED, scenario.call())
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }
}
