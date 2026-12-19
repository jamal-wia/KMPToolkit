package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.createJavaFxVideoEngine
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.reflect.Method
import javax.management.ObjectName
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Breaker round 1 of group grp-f (`kmptoolkit-audio-player-javafx`, ticket 7.0.0), real-media tier (needs a display;
 * skipped without one unless `-Pjavafx.required=true`). Attacks the plan 6.4 JavaFX row and the player contract
 * (docs/kmptoolkit-audio-player/04-api-reference.md) on the real JavaFX decoder, where the existing tier checks only the
 * player's own flows: what the NATIVE `MediaPlayer` holds (rate, volume, cycle count, read through the video engine's
 * internal inspection seam), a replay from `Completed`, a seek onto the end, repeat switched off mid-loop, a seek near the
 * end under repeat, and live `MediaPlayer` objects over repeated prepare and unload. Every wait is a flow wait with a hard bound; no sleep.
 */
@OptIn(ToolkitInternalApi::class)
class JavaFxAudioRealMediaBreakerR1Test {

    @BeforeTest
    fun setUp() = assumeJavaFxMedia()

    /** A player over the real engine that also hands out the inner JavaFX video engine, for native inspection. */
    private class Rig(config: AudioPlayerConfig) {
        lateinit var video: VideoPlaybackEngine
        val player: AudioPlayer = createAudioPlayer(
            javaFxAudioEngine(null, emptyList()) { loader: ClassLoader, readyMs: Long ->
                createJavaFxVideoEngine(loader, readyMs).also { video = it }
            },
            config,
        )
    }

    private class Native(val volume: Double, val rate: Double, val cycleCount: Int, val status: String) {
        override fun toString(): String = "volume=$volume rate=$rate cycleCount=$cycleCount status=$status"
    }

    /** `JavaFxVideoEngine.inspectPlayback()` (internal, suspend), read by reflection: the native player's own values. */
    private fun inspect(video: VideoPlaybackEngine): Native? = runBlocking {
        withTimeout(HANG_MS) {
            val method: Method = video.javaClass.declaredMethods.single { it.name.startsWith("inspectPlayback") }
            method.isAccessible = true
            val inspection: Any? = suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                method.invoke(video, continuation)
            }
            inspection?.let { value: Any ->
                fun read(getter: String): Any? = value.javaClass.getDeclaredMethod(getter).also { it.isAccessible = true }
                    .invoke(value)
                Native(
                    volume = read("getVolume") as Double,
                    rate = read("getRate") as Double,
                    cycleCount = read("getCycleCount") as Int,
                    status = read("getStatus") as String,
                )
            }
        }
    }

    private fun config(): AudioPlayerConfig = AudioPlayerConfig(positionUpdateIntervalMs = 25L, maxPlaybackSpeed = 4f)

    private fun AudioPlayer.awaitPosition(predicate: (Long) -> Boolean): Long = runBlocking {
        withTimeout(HANG_MS) { playbackPositionFlow.first(predicate) }
    }

    /**
     * Contract: `play()` from `Completed` "starts over from `0`, like `replay()`". Defect class: a native player left at
     * its end (JavaFX does not rewind by itself) either hangs in `Playing` or completes without playing. A hang is the
     * failure (bounded wait).
     */
    @Test
    fun `play from Completed starts over and completes a second time`() {
        val player: AudioPlayer = createJavaFxAudioPlayer(config())
        try {
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.WAV)))
            player.play()
            assertIs<PlayerState.Completed>(player.awaitEnd(), "first run")
            player.play()
            assertIs<PlayerState.Playing>(player.stateFlow.value, "play() from Completed must enter Playing")
            val midway: Long = player.awaitPosition { it in 1L until AudioClips.WAV_DURATION_MS - 200L }
            assertTrue(midway < AudioClips.WAV_DURATION_MS, "the replay never moved off the end")
            assertIs<PlayerState.Completed>(player.awaitEnd(), "second run")
        } finally {
            player.release()
        }
    }

    /**
     * Contract: `seekTo` clamps to `0..duration` and "`Playing` stays `Playing`"; the source then ends. Defect class: a
     * seek onto the very end of a playing native player that never reports its end leaves the player in `Playing` for
     * ever.
     */
    @Test
    fun `a seek onto the end while Playing ends in Completed`() {
        val player: AudioPlayer = createJavaFxAudioPlayer(config())
        try {
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.M4A)))
            player.play()
            player.awaitPosition { it > 200L }
            player.seekTo(Long.MAX_VALUE)
            assertIs<PlayerState.Completed>(player.awaitEnd(), "after a seek onto the end")
        } finally {
            player.release()
        }
    }

    /**
     * Contract: `setRepeatMode` "takes effect for the loaded source". Defect class: `setLooping(false)` not reaching the
     * native player (cycle count left `INDEFINITE`): the source loops for ever and `Completed` never comes.
     */
    @Test
    fun `repeat One switched Off after a real wrap lets the source complete`() {
        val rig = Rig(config())
        val player: AudioPlayer = rig.player
        try {
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.WAV)))
            player.setRepeatMode(RepeatMode.One)
            player.play()
            var previous = 0L
            player.awaitPosition { position: Long ->
                val wrapped: Boolean = position < previous - WRAP_DROP_MS
                previous = position
                wrapped
            }
            assertIs<PlayerState.Playing>(player.stateFlow.value, "repeat One must not complete")
            player.setRepeatMode(RepeatMode.Off)
            assertEquals(1, assertNotNull(inspect(rig.video)).cycleCount, "the native cycle count after Off")
            assertIs<PlayerState.Completed>(player.awaitEnd(), "after repeat was switched off")
        } finally {
            player.release()
        }
    }

    /**
     * Plan 6.4: "speed 1.5 holds after resume". The existing test checks only `playbackSpeedFlow`, the player's own
     * value. Defect class: the native rate falls back to 1 after pause/play while the flow still says 1.5.
     */
    @Test
    fun `the native rate is still one and a half after a pause and a resume`() {
        val rig = Rig(config())
        val player: AudioPlayer = rig.player
        try {
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.M4A)))
            player.setPlaybackSpeed(1.5f)
            player.play()
            player.awaitPosition { it > 300L }
            player.pause()
            runBlocking { withTimeout(HANG_MS) { player.stateFlow.first { it is PlayerState.Paused } } }
            val pausedAt: Long = player.playbackPositionFlow.value
            player.play()
            player.awaitPosition { it > pausedAt + 300L }
            val native: Native = assertNotNull(inspect(rig.video), "no native player while Playing")
            assertEquals(1.5, native.rate, "native player after resume: $native")
            assertEquals(1.5f, player.playbackSpeedFlow.value)
        } finally {
            player.release()
        }
    }

    /**
     * Contract: volume and repeat "take effect for the loaded source and later ones"; mute folds to volume 0. Defect
     * class: settings applied to the player's flows but lost at the native player across a new load.
     */
    @Test
    fun `volume mute and looping reach the native player and survive a new load`() {
        val rig = Rig(config())
        val player: AudioPlayer = rig.player
        try {
            player.setVolume(0.25f)
            player.setRepeatMode(RepeatMode.One)
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.WAV)))
            val first: Native = assertNotNull(inspect(rig.video))
            assertEquals(0.25, first.volume, "first load: $first")
            assertEquals(INDEFINITE, first.cycleCount, "first load: $first")
            player.unload()
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.MP3)))
            val second: Native = assertNotNull(inspect(rig.video))
            assertEquals(0.25, second.volume, "second load: $second")
            assertEquals(INDEFINITE, second.cycleCount, "second load: $second")
            player.setMuted(true)
            assertEquals(0.0, assertNotNull(inspect(rig.video)).volume, "muted")
            player.setMuted(false)
            assertEquals(0.25, assertNotNull(inspect(rig.video)).volume, "unmuted")
        } finally {
            player.release()
        }
    }

    /**
     * Plan 2.8 under repeat: a seek near the end while Playing with `RepeatMode.One` keeps playing, wraps to the start,
     * and never passes through `Completed`, `Paused` or `Error`.
     */
    @Test
    fun `a seek near the end under repeat One wraps and never completes`() {
        val player: AudioPlayer = createJavaFxAudioPlayer(config())
        try {
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.M4A)))
            player.setRepeatMode(RepeatMode.One)
            player.play()
            player.awaitPosition { it > 200L }
            runBlocking {
                withTimeout(HANG_MS) {
                    val watcher: Job = launch(start = CoroutineStart.UNDISPATCHED) {
                        player.stateFlow.collect { state: PlayerState ->
                            if (state !is PlayerState.Playing) fail("repeat One after a seek near the end produced $state")
                        }
                    }
                    player.seekTo(AudioClips.M4A_DURATION_MS - 300L)
                    var sawEnd = false
                    player.playbackPositionFlow.first { position: Long ->
                        if (position >= AudioClips.M4A_DURATION_MS - 600L) sawEnd = true
                        sawEnd && position < 1_000L
                    }
                    watcher.cancel()
                }
            }
            assertIs<PlayerState.Playing>(player.stateFlow.value)
        } finally {
            player.release()
        }
    }

    /** Live instances of [className] after the full GC that `GC.class_histogram` performs before counting. */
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

    /**
     * Plan 6.4: "live `MediaPlayer`s" counted over the cycles. The existing prepare and unload test counts calls at a decorator, which
     * cannot see a native player the engine keeps reachable after `release`. Defect class: unbounded growth of
     * engine-held `MediaPlayer`/`Media` objects (and with them their native players and open files). Control: the
     * counter sees the one player that is loaded.
     */
    @Test
    fun `prepare and unload cycles leave no live MediaPlayer behind`() {
        val directory: File = AudioClips.privateDirectory()
        val player: AudioPlayer = createJavaFxAudioPlayer(config())
        try {
            val file: File = AudioClips.copyTo(directory, AudioClips.WAV)
            val source = AudioSource.File(file.absolutePath)
            repeat(WARM_UP) { index: Int ->
                assertIs<PlayerState.Ready>(player.prepareBlocking(source), "warm-up $index")
                player.unload()
            }
            assertIs<PlayerState.Ready>(player.prepareBlocking(source), "control")
            val whileLoaded: Int = liveInstances(MEDIA_PLAYER)
            assertTrue(whileLoaded >= 1, "control: the histogram must see the loaded MediaPlayer, saw $whileLoaded")
            player.unload()
            val basePlayers: Int = liveInstances(MEDIA_PLAYER)
            val baseMedia: Int = liveInstances(MEDIA)
            for (index in 1..CYCLES) {
                assertIs<PlayerState.Ready>(player.prepareBlocking(source), "cycle $index")
                player.unload()
            }
            val endPlayers: Int = liveInstances(MEDIA_PLAYER)
            val endMedia: Int = liveInstances(MEDIA)
            assertTrue(
                endPlayers - basePlayers <= SLACK,
                "live MediaPlayers grew from $basePlayers to $endPlayers over $CYCLES cycles (loaded control $whileLoaded)",
            )
            assertTrue(endMedia - baseMedia <= SLACK, "live Media grew from $baseMedia to $endMedia over $CYCLES cycles")
        } finally {
            player.release()
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val WRAP_DROP_MS: Long = 300L
        const val INDEFINITE: Int = -1
        const val WARM_UP: Int = 10
        const val CYCLES: Int = 10
        const val SLACK: Int = 8
        const val MEDIA_PLAYER: String = "javafx.scene.media.MediaPlayer"
        const val MEDIA: String = "javafx.scene.media.Media"
    }
}
