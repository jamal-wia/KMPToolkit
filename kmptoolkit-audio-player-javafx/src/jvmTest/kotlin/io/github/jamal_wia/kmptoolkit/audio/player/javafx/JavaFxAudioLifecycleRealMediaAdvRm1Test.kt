package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.createJavaFxVideoEngine
import java.io.File
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Competition unit RM, round 1 (real media, macOS): load, switch, unload and release of the JavaFX audio player through
 * its public API, with file, asset (also from a jar) and local `http:` sources and with sources JavaFX cannot play.
 *
 * Contract: docs/kmptoolkit-audio-player/04-api-reference.md, `prepare`: "A newer `prepare` replaces this one — the older load
 * is cancelled and fully unwound before the newer one starts; the replaced call returns normally without writing any state";
 * "Honors cancellation ... the state returns to `Idle`"; "A load is bounded by `AudioPlayerConfig.loadTimeout`"; `unload()`
 * "the next `prepare` works"; `release()` "Idempotent". docs/kmptoolkit-audio-player-javafx/05-platform-notes.md: protocols
 * `file:`, `http:`, `jar:`; "Cleartext `http://` allowed"; a source JavaFX neither opens nor rejects ends as
 * `AudioPlayerLoadTimeoutException` after `loadTimeout`. A load that never ends, a lost completion or a player left in a
 * state other than the documented one is the defect class. Seeded randomness: the seed is in every failure message.
 */
class JavaFxAudioLifecycleRealMediaAdvRm1Test {

    private lateinit var directory: File
    private val players: MutableList<AudioPlayer> = mutableListOf()
    private var server: HttpServer? = null

    @BeforeTest
    fun setUp() {
        assumeJavaFxMedia()
        directory = AudioClips.privateDirectory()
    }

    @AfterTest
    fun tearDown() {
        players.forEach { it.release() }
        server?.stop(0)
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun player(config: AudioPlayerConfig = AudioPlayerConfig(positionUpdateIntervalMs = 25L)): AudioPlayer =
        createJavaFxAudioPlayer(config).also { players += it }

    private fun mixedSources(): List<AudioSource> = listOf(
        AudioSource.Asset(AudioClips.WAV),
        AudioSource.Asset(AudioClips.M4A),
        AudioSource.Asset(AudioClips.MP3),
        AudioSource.File(AudioClips.copyTo(directory, AudioClips.MP3).absolutePath),
        AudioSource.File(GeneratedMedia.toneWav(File(directory, "tone.wav"), 700L).absolutePath),
    )

    /** A user skipping through a playlist faster than tracks load: each skip replaces the load in flight. */
    @Test
    fun `rapid skips through a playlist end with the last track playing to Completed`() {
        val seed = 20_261_127L
        val random = Random(seed)
        val sources: List<AudioSource> = mixedSources()
        val player: AudioPlayer = player()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (round in 0 until 1) {
                val jobs: MutableList<Job> = mutableListOf()
                repeat(3) {
                    val source: AudioSource = sources[random.nextInt(sources.size)]
                    jobs += scope.launch { player.prepare(source) }
                    userRest(random.nextLong(0L, 40L))
                }
                val last: AudioSource = sources[random.nextInt(sources.size)]
                runBlocking {
                    withTimeout(HANG_MS) {
                        player.prepare(last)
                        jobs.forEach { it.join() }
                    }
                }
                assertIs<PlayerState.Ready>(player.stateFlow.value, "seed $seed round $round after skipping to $last")
                player.play()
                assertIs<PlayerState.Completed>(player.awaitEnd(), "seed $seed round $round: $last")
            }
        } finally {
            scope.cancel()
        }
    }

    /** Skipping while a track plays: prepare the next one straight from `Playing`, then play it. */
    @Test
    fun `switching tracks while playing plays every new track to Completed`() {
        val sources: List<AudioSource> = mixedSources()
        val player: AudioPlayer = player()
        player.setPlaybackSpeed(1.5f)
        for (index in sources.indices) {
            val source: AudioSource = sources[index % sources.size]
            assertIs<PlayerState.Ready>(player.prepareBlocking(source), "switch $index to $source")
            assertEquals(0L, player.playbackPositionFlow.value, "switch $index: the playhead after prepare")
            player.play()
            if (index % 3 == 2) {
                assertIs<PlayerState.Completed>(player.awaitEnd(), "switch $index: $source")
            } else {
                assertTrue(player.playheadMoves(advanceMs = 100L), "switch $index: $source never moved")
            }
        }
    }

    /** Unload during a load and during playback, and release during a load, then the player (or a new one) works. */
    @Test
    fun `unload and release in the middle of loads and playback leave working players`() {
        val sources: List<AudioSource> = mixedSources()
        val player: AudioPlayer = player()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (index in 0 until 2) {
                val source: AudioSource = sources[index % sources.size]
                val load: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { player.prepare(source) }
                if (index % 2 == 0) userRest((index % 4) * 10L)
                player.unload()
                runBlocking { withTimeout(HANG_MS) { load.join() } }
                assertIs<PlayerState.Idle>(player.stateFlow.value, "unload during load $index")
                assertIs<PlayerState.Ready>(player.prepareBlocking(source), "prepare after unload $index")
                player.play()
                assertTrue(player.playheadMoves(advanceMs = 100L), "play after unload $index")
                player.unload()
                assertIs<PlayerState.Idle>(player.stateFlow.value)
                assertEquals(0L, player.playbackPositionFlow.value)
            }
            for (index in 0 until 1) {
                val doomed: AudioPlayer = player()
                val load: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { doomed.prepare(sources[index % sources.size]) }
                userRest((index % 3) * 15L)
                doomed.release()
                doomed.release()
                runBlocking { withTimeout(HANG_MS) { load.join() } }
                assertIs<PlayerState.Idle>(doomed.stateFlow.value, "release during load $index")
            }
            val fresh: AudioPlayer = player()
            assertIs<PlayerState.Ready>(fresh.prepareBlocking(sources[2]))
            fresh.play()
            assertIs<PlayerState.Completed>(fresh.awaitEnd())
        } finally {
            scope.cancel()
        }
    }

    /** A well-behaved local server: `HEAD` without a body, `Range` answered with 206, like an ordinary web server. */
    private fun serve(file: File, contentType: String, ranges: Boolean = true): String {
        val started: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val bytes: ByteArray = file.readBytes()
        started.createContext("/") { exchange: HttpExchange ->
            exchange.responseHeaders.add("Content-Type", contentType)
            if (ranges) exchange.responseHeaders.add("Accept-Ranges", "bytes")
            val range: MatchResult? = exchange.requestHeaders.getFirst("Range")?.takeIf { ranges }?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
            val from: Int = range?.groupValues?.get(1)?.toInt() ?: 0
            val to: Int = range?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toInt()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
            val body: ByteArray = bytes.copyOfRange(from, to + 1)
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $from-$to/${bytes.size}")
            val status: Int = if (range != null) 206 else 200
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Content-Length", body.size.toString())
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            } else {
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        started.start()
        server = started
        return "http://127.0.0.1:${started.address.port}/${file.name}"
    }

    /** A cleartext `http:` source from a local server plays to `Completed`, twice, and a seek while playing works. */
    @Test
    fun `an http source from a local server plays to Completed`() {
        val url: String = serve(AudioClips.copyTo(directory, AudioClips.MP3), "audio/mpeg")
        val player: AudioPlayer = player()
        assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Remote(url)), "prepare of $url")
        for (run in 0 until 2) {
            if (run == 0) player.play() else player.replay()
            val end: PlayerState? = runBlocking {
                withTimeoutOrNull(10_000L) { player.stateFlow.first { it is PlayerState.Completed || it is PlayerState.Error } }
            }
            assertIs<PlayerState.Completed>(
                end,
                "run $run of $url: state ${player.stateFlow.value}, playhead ${player.playbackPositionFlow.value}",
            )
        }
    }

    /** `AudioSource.Asset` inside a jar on the player's class loader ("jar entries play through `jar:`"). */
    @Test
    fun `an asset inside a jar plays to Completed`() {
        val jar = File(directory, "sounds.jar")
        JarOutputStream(jar.outputStream()).use { out: JarOutputStream ->
            out.putNextEntry(JarEntry("sounds/click sound.wav"))
            out.write(GeneratedMedia.toneWav(File(directory, "click.wav"), 600L).readBytes())
            out.closeEntry()
        }
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader: URLClassLoader ->
            val player: AudioPlayer =
                createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L), classLoader = loader,
                    assetDirectories = listOf("sounds")).also { players += it }
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset("click sound.wav")))
            player.play()
            assertIs<PlayerState.Completed>(player.awaitEnd())
            player.release()
        }
    }

    /** Sources JavaFX cannot play end, by an error or by `loadTimeout`, never by hanging; the player then works again. */
    @Test
    fun `broken files end by an error or the load timeout and the player recovers`() {
        val wavHeaderOnly = File(directory, "empty.wav").also { GeneratedMedia.toneWav(it, 0L) }
        val truncated = File(directory, "truncated.wav").also {
            val full: ByteArray = GeneratedMedia.toneWav(File(directory, "full.wav"), 1_000L).readBytes()
            it.writeBytes(full.copyOf(30))
        }
        val garbage = File(directory, "garbage.mp3").also { file: File ->
            file.writeBytes(Random(7L).nextBytes(20_000))
        }
        val emptyFile = File(directory, "zero.m4a").also { it.writeBytes(ByteArray(0)) }
        val missing = File(directory, "missing.mp3")
        val player: AudioPlayer = player(AudioPlayerConfig(positionUpdateIntervalMs = 25L, loadTimeout = LOAD_TIMEOUT))
        val outcomes: MutableList<String> = mutableListOf()
        for (file in listOf(wavHeaderOnly, truncated, garbage, emptyFile, missing)) {
            val state: PlayerState = runBlocking {
                withTimeout(LOAD_TIMEOUT.inWholeMilliseconds + 15_000L) { player.prepare(AudioSource.File(file.absolutePath)) }
                player.stateFlow.value
            }
            outcomes += "${file.name}: $state"
            when (state) {
                is PlayerState.Error -> Unit
                is PlayerState.Ready -> {
                    // Accepted by the decoder: it must still end when played.
                    player.play()
                    val end: PlayerState = player.awaitEnd()
                    outcomes += "${file.name} played: $end"
                }
                else -> error("${file.name}: prepare ended in $state")
            }
            assertIs<PlayerState.Ready>(player.prepareBlocking(AudioSource.Asset(AudioClips.WAV)), "recovery after ${file.name}")
        }
        println("ADV-RM1-LIFE broken outcomes $outcomes")
        val timeouts: Int = outcomes.count { it.contains(AudioPlayerLoadTimeoutException::class.simpleName!!) }
        println("ADV-RM1-LIFE timeouts $timeouts")
    }

    /** A cancelled `prepare` returns to `Idle` at once and the next `prepare` works, for every source kind. */
    @Test
    fun `a cancelled prepare returns to Idle and the next prepare works`() {
        val url: String = serve(AudioClips.copyTo(directory, AudioClips.WAV), "audio/wav")
        val sources: List<AudioSource> = mixedSources() + AudioSource.Remote(url)
        val player: AudioPlayer = player()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (index in sources.indices) {
                val source: AudioSource = sources[index % sources.size]
                val load: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { player.prepare(source) }
                userRest((index % 3) * 5L)
                runBlocking {
                    withTimeout(HANG_MS) {
                        load.cancel()
                        load.join()
                    }
                }
                val state: PlayerState = player.stateFlow.value
                assertTrue(state is PlayerState.Idle || state is PlayerState.Ready, "cancel $index of $source left $state")
                assertIs<PlayerState.Ready>(player.prepareBlocking(source), "prepare after cancel $index of $source")
            }
            player.play()
            runBlocking { withTimeout(HANG_MS) { player.stateFlow.first { it is PlayerState.Completed } } }
        } finally {
            scope.cancel()
        }
    }

    /** `JavaFxVideoEngine.inspectPlayback()` (internal, suspend), read by reflection: the native player's volume and cycle count. */
    private fun inspect(video: VideoPlaybackEngine): Pair<Double, Int>? = runBlocking {
        withTimeout(HANG_MS) {
            val method: Method = video.javaClass.declaredMethods.single { it.name.startsWith("inspectPlayback") }
            method.isAccessible = true
            val inspection: Any? = suspendCoroutineUninterceptedOrReturn<Any?> { continuation -> method.invoke(video, continuation) }
            inspection?.let { value: Any ->
                fun read(getter: String): Any? = value.javaClass.getDeclaredMethod(getter).also { it.isAccessible = true }.invoke(value)
                (read("getVolume") as Double) to (read("getCycleCount") as Int)
            }
        }
    }

    /**
     * Volume, mute and repeat changed while a load is in flight reach the native player of that load ("applies the speed,
     * volume, mute and repeat mode before `Ready`"; `setVolume` "otherwise it is applied to the next source"). Seeded rests
     * put the changes at different points of the load.
     */
    @OptIn(ToolkitInternalApi::class)
    @Test
    fun `settings changed while a track loads reach its native player`() {
        val seed = 4_711L
        val random = Random(seed)
        val sources: List<AudioSource> = mixedSources()
        lateinit var video: VideoPlaybackEngine
        val player: AudioPlayer = createAudioPlayer(
            javaFxAudioEngine(null, emptyList()) { loader: ClassLoader, readyMs: Long ->
                createJavaFxVideoEngine(loader, readyMs).also { video = it }
            },
            AudioPlayerConfig(positionUpdateIntervalMs = 25L),
        ).also { players += it }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (index in 0 until 2) {
                val volume: Float = 0.1f + (index % 5) * 0.2f
                val muted: Boolean = index % 3 == 0
                val looping: Boolean = index % 2 == 0
                val load: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { player.prepare(sources[index % sources.size]) }
                userRest(random.nextLong(0L, 30L))
                player.setVolume(volume)
                player.setMuted(muted)
                player.setRepeatMode(if (looping) RepeatMode.One else RepeatMode.Off)
                runBlocking { withTimeout(HANG_MS) { load.join() } }
                assertIs<PlayerState.Ready>(player.stateFlow.value, "seed $seed load $index")
                val native: Pair<Double, Int>? = inspect(video)
                val expectedVolume: Double = if (muted) 0.0 else volume.toDouble()
                assertTrue(
                    native != null && kotlin.math.abs(native.first - expectedVolume) < 1e-6 && native.second == (if (looping) -1 else 1),
                    "seed $seed load $index: native (volume, cycleCount) $native, expected ($expectedVolume, ${if (looping) -1 else 1})",
                )
            }
        } finally {
            scope.cancel()
        }
    }

    /** A server without byte ranges (dynamic endpoints): it answers every GET with the whole file and status 200. */
    @Test
    fun `an http source from a server without byte ranges ends`() {
        for ((asset, type) in listOf(AudioClips.MP3 to "audio/mpeg", AudioClips.M4A to "audio/mp4", AudioClips.WAV to "audio/wav")) {
            val url: String = serve(AudioClips.copyTo(directory, asset), type, ranges = false)
            val player: AudioPlayer = player(AudioPlayerConfig(positionUpdateIntervalMs = 25L, loadTimeout = LOAD_TIMEOUT))
            val prepared: PlayerState = runBlocking {
                withTimeout(LOAD_TIMEOUT.inWholeMilliseconds + 15_000L) { player.prepare(AudioSource.Remote(url)) }
                player.stateFlow.value
            }
            if (prepared is PlayerState.Ready) {
                player.play()
                val end: PlayerState? = runBlocking {
                    withTimeoutOrNull(10_000L) { player.stateFlow.first { it is PlayerState.Completed || it is PlayerState.Error } }
                }
                println("ADV-RM1-LIFE no-range $asset: prepared $prepared, end $end, playhead ${player.playbackPositionFlow.value}")
                assertTrue(end != null, "$asset over a server without ranges: Ready, then no end: state ${player.stateFlow.value}")
            } else {
                println("ADV-RM1-LIFE no-range $asset: prepared $prepared")
                assertIs<PlayerState.Error>(prepared, "$asset over a server without ranges")
            }
            player.release()
            server?.stop(0)
            server = null
        }
    }

    private companion object {
        val LOAD_TIMEOUT = 3.seconds
    }
}
