package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.lang.management.ManagementFactory
import javax.management.ObjectName
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Competition unit RM, round 1 (real media, macOS): load churn over all three formats and both source kinds, with a play in
 * every cycle and the player released and created again every [RECREATE_EVERY] cycles. What the engine owns must come back
 * to its baseline: live `MediaPlayer` and `Media` objects (after the full GC of `GC.class_histogram`) and threads named
 * `kmptoolkit-*`. Control: the histogram sees the players that are loaded at the same time.
 *
 * Contract: PLAN 6.4 ("`unload`/`prepare` x 200 with engine-owned resource counting"), docs/kmptoolkit-audio-player/04-api-reference.md
 * `release()` "Takes the native handle out of service ... disposes the engine", `unload()` "takes the loaded source's native
 * handle out of service". The existing churn classes use one WAV file and never play; this one mixes formats and plays.
 */
class JavaFxAudioMixedChurnRealMediaAdvRm1Test {

    private lateinit var directory: File

    @BeforeTest
    fun setUp() {
        assumeJavaFxMedia()
        directory = AudioClips.privateDirectory()
    }

    @AfterTest
    fun tearDown() {
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun liveInstances(className: String): Int {
        val histogram: String = ManagementFactory.getPlatformMBeanServer().invoke(
            ObjectName("com.sun.management:type=DiagnosticCommand"),
            "gcClassHistogram",
            arrayOf<Any>(arrayOf<String>()),
            arrayOf(Array<String>::class.java.name),
        ) as String
        return histogram.lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { columns: List<String> -> columns.size >= 4 && columns[3] == className }
            ?.get(1)?.toInt() ?: 0
    }

    private fun toolkitThreads(): Int = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("kmptoolkit-") }

    private fun newPlayer(): AudioPlayer = createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L))

    @Test
    fun `mixed format churn with play and re-creation returns the engine's resources to the baseline`() {
        val sources: List<AudioSource> = listOf(
            AudioSource.Asset(AudioClips.WAV),
            AudioSource.Asset(AudioClips.M4A),
            AudioSource.Asset(AudioClips.MP3),
            AudioSource.File(AudioClips.copyTo(directory, AudioClips.M4A).absolutePath),
            AudioSource.File(AudioClips.copyTo(directory, AudioClips.MP3).absolutePath),
        )
        // Warm-up, so that lazily created OpenJFX state is in the baseline.
        var player: AudioPlayer = newPlayer()
        sources.forEach { source: AudioSource ->
            assertIs<PlayerState.Ready>(player.prepareBlocking(source))
            player.unload()
        }
        player.release()
        val basePlayers: Int = liveInstances(MEDIA_PLAYER)
        val baseMedia: Int = liveInstances(MEDIA)
        val baseThreads: Int = toolkitThreads()
        val controls: List<AudioPlayer> = List(3) { newPlayer() }
        controls.forEachIndexed { index: Int, control: AudioPlayer ->
            assertIs<PlayerState.Ready>(control.prepareBlocking(sources[index]))
        }
        val whileLoaded: Int = liveInstances(MEDIA_PLAYER)
        controls.forEach { it.release() }
        assertTrue(whileLoaded >= basePlayers + 3, "control: three loaded players must be seen, saw $whileLoaded over a base of $basePlayers")

        player = newPlayer()
        for (cycle in 1..CYCLES) {
            val source: AudioSource = sources[cycle % sources.size]
            assertIs<PlayerState.Ready>(player.prepareBlocking(source), "cycle $cycle: $source")
            player.play()
            when (cycle % 3) {
                0 -> player.unload()
                1 -> player.pause()
                else -> player.stop()
            }
            if (cycle % RECREATE_EVERY == 0) {
                player.release()
                player = newPlayer()
            }
        }
        player.release()
        val endPlayers: Int = liveInstances(MEDIA_PLAYER)
        val endMedia: Int = liveInstances(MEDIA)
        val endThreads: Int = toolkitThreads()
        assertTrue(endPlayers - basePlayers <= SLACK, "live MediaPlayers $basePlayers -> $endPlayers over $CYCLES cycles (control $whileLoaded)")
        assertTrue(endMedia - baseMedia <= SLACK, "live Media $baseMedia -> $endMedia over $CYCLES cycles")
        assertTrue(endThreads <= baseThreads + 1, "kmptoolkit threads $baseThreads -> $endThreads over $CYCLES cycles")
        println("ADV-RM1-CHURN players $basePlayers -> $endPlayers, media $baseMedia -> $endMedia, threads $baseThreads -> $endThreads")
    }

    private companion object {
        const val CYCLES: Int = 300
        const val RECREATE_EVERY: Int = 25
        const val SLACK: Int = 8
        const val MEDIA_PLAYER: String = "javafx.scene.media.MediaPlayer"
        const val MEDIA: String = "javafx.scene.media.Media"
    }
}
