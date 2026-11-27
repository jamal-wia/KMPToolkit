package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs inside a class loader that cannot see [missingClass] (a class of VLCJ or JNA) although the rest of the class path
 * is visible, as an app that excluded one of the jars would see it (see [PartialVlcjAdvB5Test]).
 */
internal abstract class PartialVlcjAdvB5Scenario(private val missingClass: String) : Callable<String> {

    override fun call(): String {
        assertFailsWith<ClassNotFoundException>("$missingClass is visible to the scenario") {
            Class.forName(missingClass, false, javaClass.classLoader)
        }
        assertEquals(false, isVlcAudioPlayerAvailable())

        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            repeat(2) { attempt: Int ->
                runBlocking { withTimeout(10_000L) { player.prepare(AudioSource.Remote("https://example.invalid/a.mp3")) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state, "attempt $attempt: $state")
                val cause: Throwable = state.cause
                assertIs<VlcAudioPlayerException.Unavailable>(cause, "attempt $attempt: $cause")
                val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
                var link: Throwable? = cause
                while (link != null && seen.add(link)) {
                    assertFalse(".video." in link.javaClass.name, "a video type escaped: ${link.javaClass.name}")
                    link = link.cause
                }
            }
            assertEquals(false, isVlcAudioPlayerAvailable())
        } finally {
            player.release()
        }
        return PASSED
    }

    companion object {
        const val PASSED: String = "passed"
    }
}

/** VLCJ itself is missing. */
internal class VlcjJarMissingAdvB5Scenario : PartialVlcjAdvB5Scenario("uk.co.caprica.vlcj.factory.discovery.NativeDiscovery")

/** JNA, which VLCJ loads libvlc through, is missing. */
internal class JnaMissingAdvB5Scenario : PartialVlcjAdvB5Scenario("com.sun.jna.Native")
