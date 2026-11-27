package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Adversarial round 5, unit B, character hostile-engine (a thread without a context class loader): the asset class
 * loader of a player created with `classLoader = null`.
 *
 * Sentence checked (createJavaFxAudioPlayer factory KDoc): "`classLoader` ... `null` is the calling thread's context class loader, else this
 * library's." The library is loaded here by a loader of its own that is NOT the system loader, so "this library's" and
 * "the system class loader" differ and a wrong fallback is visible.
 */
class ClassLoaderFallbackAdvB5Test {

    /** Runs in a class loader that is neither the system loader nor the platform's: the library's own. */
    internal class Scenario : Callable<String> {
        override fun call(): String {
            val thread: Thread = Thread.currentThread()
            val previous: ClassLoader? = thread.contextClassLoader
            val own: ClassLoader = JavaFxAudioPlayerException::class.java.classLoader
            return try {
                thread.contextClassLoader = null
                val fallback: Boolean = resolveClassLoader(null) === own
                val other = URLClassLoader(emptyArray(), null)
                thread.contextClassLoader = other
                val context: Boolean = resolveClassLoader(null) === other
                val explicit: Boolean = resolveClassLoader(own) === own
                other.close()
                "fallback=$fallback;context=$context;explicit=$explicit;libraryLoaderIsSystem=${own === ClassLoader.getSystemClassLoader()}"
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    @Test
    fun `without a context class loader the asset loader is the one of this library`() {
        val entries: List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
        URLClassLoader(
            entries.map { File(it).toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        ).use { isolated: URLClassLoader ->
            @Suppress("UNCHECKED_CAST")
            val scenario: Callable<String> = isolated
                .loadClass(Scenario::class.java.name)
                .getDeclaredConstructor()
                .newInstance() as Callable<String>
            assertEquals(
                "fallback=true;context=true;explicit=true;libraryLoaderIsSystem=false",
                scenario.call(),
            )
        }
    }
}
