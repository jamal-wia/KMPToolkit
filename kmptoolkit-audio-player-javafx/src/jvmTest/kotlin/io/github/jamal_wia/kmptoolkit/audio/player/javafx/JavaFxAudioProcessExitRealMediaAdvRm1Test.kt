package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Competition unit RM, round 1 (real media, macOS): toolkit exit and JVM exit around the JavaFX audio player, each in a child
 * JVM of its own (a toolkit exit is process-wide). The child is [AudioProcessExitAdvRm1Main]; the parent bounds every child
 * with a hard wait and kills one that does not end.
 *
 * Contract: docs/kmptoolkit-audio-player-javafx/05-platform-notes.md: "A toolkit exit during a load is different: the engine
 * watches for it and reports `RuntimeUnavailable` at once"; "Do not pass `Duration.INFINITE`" (a finite `loadTimeout` always
 * ends a load); "JVM exit: `JavaFX-KeepAlive` keeps the JVM alive" (so an app ends the process itself: `System.exit`, or the
 * toolkit's exit); `createJavaFxAudioPlayer` KDoc: "a desktop app ends the process itself". Defect class: a load or an exit
 * that never ends, or a thread of the library keeping the JVM alive once the app has released the player and ended the
 * toolkit.
 */
class JavaFxAudioProcessExitRealMediaAdvRm1Test {

    private lateinit var directory: File

    @BeforeTest
    fun setUp() {
        assumeJavaFxMedia()
        directory = AudioClips.privateDirectory()
        AudioClips.copyTo(directory, AudioClips.M4A)
    }

    @AfterTest
    fun tearDown() {
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private class Child(val exit: Int?, val output: List<String>) {
        fun results(): List<String> = output.filter { it.startsWith("RESULT ") }.map { it.removePrefix("RESULT ") }
        override fun toString(): String = "exit=$exit results=${results()} tail=${output.takeLast(6)}"
    }

    /** Runs [scenario] in a child JVM; `exit` is null when the child did not end within [boundSeconds] (it is then killed). */
    private fun child(scenario: String, boundSeconds: Long): Child {
        val java: String = ProcessHandle.current().info().command().orElse("java")
        val command: List<String> = listOf(
            java,
            "-cp", System.getProperty("java.class.path"),
            "-Djava.io.tmpdir=${directory.absolutePath}",
            "--enable-native-access=ALL-UNNAMED",
            "-XX:OnError=kill -9 %p",
            "-XX:ErrorFile=${File(directory, "hs_err_pid%p.log").absolutePath}",
            AudioProcessExitAdvRm1Main::class.java.name,
            scenario,
            directory.absolutePath,
        )
        val log = File(directory, "$scenario.log")
        val process: Process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        val ended: Boolean = process.waitFor(boundSeconds, TimeUnit.SECONDS)
        if (!ended) {
            process.destroyForcibly()
            process.waitFor(10L, TimeUnit.SECONDS)
        }
        val child = Child(if (ended) process.exitValue() else null, log.readLines())
        println("ADV-RM1-EXIT $scenario $child")
        return child
    }

    @Test
    fun `a toolkit exit during a load ends the load and later loads report the runtime unavailable`() {
        val child: Child = child("toolkit-exit-during-load", 60L)
        assertEquals(0, child.exit, "the child did not end: $child")
        val results: List<String> = child.results()
        assertTrue(results.any { it.startsWith("load ended within 15 s: true") }, "the load did not end after the toolkit exit: $child")
        assertTrue(
            results.any { it.startsWith("load ended") && it.contains("RuntimeUnavailable") },
            "the load did not end as RuntimeUnavailable: $child",
        )
        assertTrue(
            results.any { it.startsWith("a new prepare after the exit: Error") && it.contains("RuntimeUnavailable") },
            "a prepare after the toolkit exit did not report RuntimeUnavailable within 15 s: $child",
        )
    }

    @Test
    fun `System exit while playing ends the JVM`() {
        val child: Child = child("system-exit-while-playing", 30L)
        assertEquals(0, child.exit, "System.exit(0) while playing: $child")
    }

    @Test
    fun `a released player leaves nothing that keeps the JVM alive once the toolkit has exited`() {
        val child: Child = child("release-then-toolkit-exit", 30L)
        assertEquals(0, child.exit, "main returned after release() and Platform.exit(): $child")
    }

    /** Undocumented: what the player shows after the toolkit exits under it while playing. Recorded, bounded. */
    @Test
    fun `a toolkit exit while playing is survived by the process`() {
        val child: Child = child("toolkit-exit-while-playing", 40L)
        assertEquals(0, child.exit, "toolkit exit while playing: $child")
    }
}
