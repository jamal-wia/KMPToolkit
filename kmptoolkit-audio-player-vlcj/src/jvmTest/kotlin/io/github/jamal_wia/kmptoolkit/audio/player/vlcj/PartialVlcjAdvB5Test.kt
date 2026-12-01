package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 5, unit B, character hostile-engine: an app that excluded VLCJ or JNA from its class path.
 *
 * Sentences checked (`createVlcjAudioPlayer` KDoc): "Creating the player touches no libVLC code: a VLC that is missing
 * ... is reported by prepare as a PlayerState.Error whose cause is VlcAudioPlayerException.Unavailable";
 * `isVlcAudioPlayerAvailable` "Never throws".
 */
class PartialVlcjAdvB5Test {

    private fun runWithout(jarPrefixes: List<String>, scenarioClass: Class<*>) {
        val entries: List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
        val kept: List<String> = entries.filterNot { entry: String -> jarPrefixes.any { File(entry).name.startsWith(it) } }
        assertTrue(kept.size < entries.size, "control: one of $jarPrefixes was on the test classpath: $entries")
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
                assertEquals(PartialVlcjAdvB5Scenario.PASSED, scenario.call())
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    @Test
    fun `without the VLCJ jar the player is created and prepare reports VLC unavailable`() {
        runWithout(listOf("vlcj-"), VlcjJarMissingAdvB5Scenario::class.java)
    }

    @Test
    fun `without the JNA jars the player is created and prepare reports VLC unavailable`() {
        runWithout(listOf("jna-", "jna."), JnaMissingAdvB5Scenario::class.java)
    }
}
