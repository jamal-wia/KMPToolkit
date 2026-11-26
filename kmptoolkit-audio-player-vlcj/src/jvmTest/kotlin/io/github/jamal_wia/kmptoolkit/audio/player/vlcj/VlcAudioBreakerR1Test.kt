package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcPlaybackException
import io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcUnavailableException
import java.io.DataInputStream
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Breaker round 1 of group grp-g (ticket 7.0.0, `kmptoolkit-audio-player-vlcj`), by the Opus reviewer.
 *
 * Contract: plan 3.8 (creation never touches libVLC, a missing VLC arrives on the first prepare as
 * `Error(Unavailable)`, the probe never throws), 3.2.1 with the libVLC range `1/32..32` (10.11), 6.3 (no video type
 * escapes, for every mapped failure and its causes), 2.2 (JDK 21), 10.10 (class loader, `assetDirectories` copied).
 *
 * The class-loader attacks load the module into a fresh [URLClassLoader] over the test's own classpath, so what the
 * creation loads can be observed with `findLoadedClass` and a packaging without JNA and VLCJ can be simulated without
 * any download. The isolated runs never call the probe on the full classpath: JNA's native stub may be bound to one class
 * loader per JVM, and a probe in an isolated loader would break the probe of every later test in this worker.
 */
class VlcAudioBreakerR1Test {

    /** A loader over [urls] with only the platform loader above it; [isLoaded] asks whether it defined a class. */
    private class IsolatedLoader(urls: Array<URL>) : URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
        fun isLoaded(name: String): Boolean = findLoadedClass(name) != null
    }

    private fun testClasspath(): List<File> =
        System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)

    private fun isNativeBindingJar(entry: File): Boolean = NATIVE_BINDING_JAR.matches(entry.name)

    private fun runScenario(loader: ClassLoader, method: String, vararg args: String): String {
        val scenario: Class<*> = loader.loadClass(VlcIsolatedScenario::class.java.name)
        val types: Array<Class<*>> = Array(args.size) { String::class.java }
        return scenario.getMethod(method, *types).invoke(null, *args) as String
    }

    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.javaClass.name.startsWith(VIDEO_ROOT)) leaked += current.javaClass.name
            current = current.cause
        }
        return leaked
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Creation never touches libVLC (plan 3.8)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `creating and releasing a player loads neither JNA nor any VLCJ native binding class`() {
        val classpath: List<File> = testClasspath()
        assertTrue(classpath.any(::isNativeBindingJar), "control: JNA and VLCJ are on the test classpath: $classpath")
        IsolatedLoader(classpath.map { it.toURI().toURL() }.toTypedArray()).use { loader: IsolatedLoader ->
            assertEquals("Idle", runScenario(loader, "createOnly"))
            // Control: creation did build the VLCJ video engine in this loader, so the observation below is not vacuous.
            assertTrue(loader.isLoaded(VLCJ_VIDEO_ENGINE), "control: the creation reached $VLCJ_VIDEO_ENGINE")
            for (name: String in NATIVE_CLASSES) {
                assertFalse(loader.isLoaded(name), "creating a player loaded $name")
            }
            assertEquals("released", runScenario(loader, "createAndRelease"))
            for (name: String in NATIVE_CLASSES) {
                assertFalse(loader.isLoaded(name), "creating and releasing a player loaded $name")
            }
            // Control: the loader records a VLCJ class once something asks for it (loaded, not initialised).
            Class.forName(NATIVE_CLASSES.first(), false, loader)
            assertTrue(loader.isLoaded(NATIVE_CLASSES.first()), "control: findLoadedClass sees a VLCJ class")
        }
    }

    @Test
    fun `without JNA and VLCJ on the classpath creation works, the probe answers false and prepare reports Unavailable`() {
        val classpath: List<File> = testClasspath()
        val stripped: List<File> = classpath.filterNot(::isNativeBindingJar)
        assertTrue(classpath.size - stripped.size >= 2, "control: JNA and VLCJ jars were removed from $classpath")
        val directory: File = AudioClips.privateDirectory()
        try {
            val file: File = AudioClips.copyTo(directory, AudioClips.MP3)
            IsolatedLoader(stripped.map { it.toURI().toURL() }.toTypedArray()).use { loader: IsolatedLoader ->
                // Control: the packaging really lacks the binding.
                assertFailsWith<ClassNotFoundException> { Class.forName("com.sun.jna.Native", false, loader) }
                assertFailsWith<ClassNotFoundException> { Class.forName(NATIVE_CLASSES.first(), false, loader) }
                assertEquals("Idle", runScenario(loader, "createOnly"))
                assertEquals("false", runScenario(loader, "probe"), "the probe must answer false, never throw")
                val outcome: String = runScenario(loader, "prepareFile", file.absolutePath)
                assertEquals(
                    "Error|${VlcAudioPlayerException.Unavailable::class.java.name}|video=[]",
                    outcome.substringBefore("|message="),
                    "outcome $outcome",
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Probe never throws (plan 3.8)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `the probe called from many threads at once never throws and gives one answer`() {
        val threads = 8
        // The probe is a blocking, non-suspending call: real threads released together are the only way to overlap
        // the calls, and every wait on the barrier is bounded.
        // low-level-sync: blocking-thread - the probe blocks its caller and cannot suspend.
        val barrier = CyclicBarrier(threads)
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        try {
            val answers: List<Future<Boolean>> = (0 until threads).map {
                pool.submit(Callable { barrier.await(BOUND_MS, TimeUnit.MILLISECONDS); isVlcAudioPlayerAvailable() })
            }
            val values: Set<Boolean> = answers.map { it.get(BOUND_MS, TimeUnit.MILLISECONDS) }.toSet()
            assertEquals(1, values.size, "the probe gave different answers at once: $values")
            assertEquals(values.single(), isVlcAudioPlayerAvailable(), "a later call changed the answer")
        } finally {
            pool.shutdownNow()
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Failure mapping across a dispatcher boundary (kotlinx stack-trace recovery copies the exception)
    // ---------------------------------------------------------------------------------------------------------------

    /** A fake whose load throws [failure] from another dispatcher, as the real engine does from `Dispatchers.IO`. */
    private fun throwingAcrossDispatchers(failure: () -> Throwable): VideoPlaybackEngine {
        val fake = FakeVideoPlaybackEngine(1_000L)
        return object : VideoPlaybackEngine by fake {
            override suspend fun load(source: VideoSource) {
                withContext(Dispatchers.IO) { throw failure() }
            }
        }
    }

    private fun causeAfterPrepare(video: VideoPlaybackEngine): Throwable {
        val player: AudioPlayer = createAudioPlayer(vlcjAudioEngine(emptyList(), null, emptyList()) { _, _ -> video })
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state, "state $state")
            return state.cause
        } finally {
            player.release()
        }
    }

    @Test
    fun `an Unavailable thrown from another dispatcher keeps its type and leaves no video type in the chain`() {
        val cause: Throwable = causeAfterPrepare(
            throwingAcrossDispatchers { VlcUnavailableException("libvlc could not be loaded", UnsatisfiedLinkError("x")) },
        )
        assertIs<VlcAudioPlayerException.Unavailable>(cause, "cause $cause")
        assertEquals(emptyList(), videoTypesInChain(cause), "chain of $cause")
        val chain: List<Throwable> = generateSequence<Throwable>(cause) { it.cause }.take(32).toList()
        assertTrue(chain.any { it is UnsatisfiedLinkError }, "the binding's diagnostic was lost: $chain")
    }

    @Test
    fun `a Playback failure thrown from another dispatcher keeps its type and has no cause`() {
        val cause: Throwable = causeAfterPrepare(throwingAcrossDispatchers { VlcPlaybackException("VLC could not open") })
        assertIs<VlcAudioPlayerException.Playback>(cause, "cause $cause")
        assertEquals(null, cause.cause, "Playback carries no cause (plan 3.8)")
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Speed range: config intersected with 1/32..32 (plan 3.2.1, 10.11)
    // ---------------------------------------------------------------------------------------------------------------

    private fun playerOver(fake: FakeVideoPlaybackEngine, config: AudioPlayerConfig): AudioPlayer =
        createAudioPlayer(vlcjAudioEngine(emptyList(), null, emptyList()) { _, _ -> fake }, config)

    @Test
    fun `the speed range starts at one thirty-second when the config asks for less`() {
        val player: AudioPlayer = playerOver(FakeVideoPlaybackEngine(1_000L), AudioPlayerConfig(minPlaybackSpeed = 0.001f))
        try {
            assertEquals(0.03125f..AudioPlayerConfig.DEFAULT_MAX_PLAYBACK_SPEED, player.playbackSpeedRange)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a config wholly above libVLC collapses to 32 and a wholly lower one to one thirty-second`() {
        val above: AudioPlayer =
            playerOver(FakeVideoPlaybackEngine(1_000L), AudioPlayerConfig(minPlaybackSpeed = 40f, maxPlaybackSpeed = 64f))
        val below: AudioPlayer =
            playerOver(FakeVideoPlaybackEngine(1_000L), AudioPlayerConfig(minPlaybackSpeed = 0.001f, maxPlaybackSpeed = 0.01f))
        try {
            assertEquals(32f..32f, above.playbackSpeedRange)
            assertEquals(32f, above.playbackSpeedFlow.value, "the initial rate 1.0 clamped into the range")
            assertEquals(0.03125f..0.03125f, below.playbackSpeedRange)
            assertEquals(0.03125f, below.playbackSpeedFlow.value, "the initial rate 1.0 clamped into the range")
        } finally {
            above.release()
            below.release()
        }
    }

    @Test
    fun `a speed above 32 reaches libVLC as 32 and one below one thirty-second as one thirty-second`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        val player: AudioPlayer =
            playerOver(fake, AudioPlayerConfig(minPlaybackSpeed = 0.001f, maxPlaybackSpeed = 1_000f))
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
            assertIs<PlayerState.Ready>(player.stateFlow.value, "state ${player.stateFlow.value}")
            // The rate reaches the engine while playing (and at the next load or start).
            player.play()
            assertIs<PlayerState.Playing>(player.stateFlow.value, "state ${player.stateFlow.value}")
            player.setPlaybackSpeed(1_000f)
            assertEquals(32f, player.playbackSpeedFlow.value)
            assertEquals(32f, fake.appliedSpeed, "the engine was handed a rate libVLC refuses")
            player.setPlaybackSpeed(0.001f)
            assertEquals(0.03125f, player.playbackSpeedFlow.value)
            assertEquals(0.03125f, fake.appliedSpeed, "the engine was handed a rate libVLC refuses")
        } finally {
            player.release()
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Asset class loader and assetDirectories (plan 3.6 asset row, 10.10)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `an asset only under a directory of the explicit loader is found there even after the caller clears its list`() {
        val directory: File = AudioClips.privateDirectory()
        try {
            val sounds = File(directory, "sounds")
            assertTrue(sounds.mkdirs(), "control: created $sounds")
            AudioClips.copyTo(sounds, AudioClips.MP3)
            // The app loader of this test has the same name at its root; the explicit loader (no parent) has it only
            // under sounds/. A lookup through the wrong loader would pick the root name.
            assertTrue(javaClass.classLoader.getResource(AudioClips.MP3) != null, "control: the root name exists")
            URLClassLoader(arrayOf(directory.toURI().toURL()), null).use { explicit: URLClassLoader ->
                val fake = FakeVideoPlaybackEngine(1_000L)
                val directories: MutableList<String> = mutableListOf("missing/", "/sounds/")
                val engine: PlaybackEngine = vlcjAudioEngine(emptyList(), explicit, directories) { _, _ -> fake }
                directories.clear()
                runBlocking { withTimeout(BOUND_MS) { engine.load(AudioSource.Asset(AudioClips.MP3)) } }
                assertEquals(listOf<VideoSource>(VideoSource.Asset("sounds/${AudioClips.MP3}")), fake.loadedSources.toList())
                engine.dispose()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // JDK floor (plan 2.2: the VLCJ engine runs on JDK 21)
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `every class on the engine's runtime path loads on JDK 21`() {
        val loader: ClassLoader = javaClass.classLoader
        for (name: String in RUNTIME_PATH_CLASSES) {
            val resource: String = name.replace('.', '/') + ".class"
            val major: Int = (loader.getResourceAsStream(resource) ?: error("missing $resource")).use { stream ->
                val data = DataInputStream(stream)
                assertEquals(0xCAFEBABE.toInt(), data.readInt(), "control: $resource is a class file")
                data.readUnsignedShort()
                data.readUnsignedShort()
            }
            assertTrue(major <= JDK_21_CLASS_MAJOR, "$name is class file version $major, newer than JDK 21 (65)")
        }
    }

    private companion object {
        const val BOUND_MS: Long = 30_000L
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
        const val VLCJ_VIDEO_ENGINE: String = "io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcjVideoEngine"
        const val JDK_21_CLASS_MAJOR: Int = 65

        /** The jars of the native binding: JNA (any flavour) and VLCJ with its natives. */
        val NATIVE_BINDING_JAR: Regex = Regex("""^(jna|jna-jpms|jna-platform|jna-platform-jpms|vlcj|vlcj-natives)-\d.*\.jar$""")

        /** Classes whose loading means libVLC or JNA was reached. The first must be loadable without initialisation. */
        val NATIVE_CLASSES: List<String> = listOf(
            "uk.co.caprica.vlcj.factory.discovery.NativeDiscovery",
            "uk.co.caprica.vlcj.factory.MediaPlayerFactory",
            "uk.co.caprica.vlcj.binding.lib.LibVlc",
            "com.sun.jna.Native",
            "com.sun.jna.NativeLibrary",
        )

        val RUNTIME_PATH_CLASSES: List<String> = listOf(
            "io.github.jamal_wia.kmptoolkit.audio.player.vlcj.VlcjAudioPlayerKt",
            "io.github.jamal_wia.kmptoolkit.audio.player.vlcj.VlcjAudioEngineKt",
            "io.github.jamal_wia.kmptoolkit.audio.player.vlcj.VlcAudioPlayerException",
            "io.github.jamal_wia.kmptoolkit.audio.player.bridge.VideoBackedPlaybackEngine",
            "io.github.jamal_wia.kmptoolkit.audio.player.EngineAudioPlayer",
            "io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcjVideoEngine",
            "io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcjRuntime",
            "io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi",
            "uk.co.caprica.vlcj.factory.MediaPlayerFactory",
            "com.sun.jna.Native",
            "kotlinx.coroutines.Dispatchers",
        )
    }
}

/**
 * Runs inside the isolated class loaders of [VlcAudioBreakerR1Test]: only `java.*` types cross the boundary. Part of the
 * grp-g breaker round 1.
 */
internal object VlcIsolatedScenario {

    @JvmStatic
    fun createOnly(): String {
        val player: AudioPlayer = createVlcjAudioPlayer()
        val state: String = player.stateFlow.value.javaClass.simpleName
        // Released by the caller's next scenario only when it asks; an Idle player holds no native resource.
        return state
    }

    @JvmStatic
    fun createAndRelease(): String {
        createVlcjAudioPlayer().release()
        return "released"
    }

    @JvmStatic
    fun probe(): String = isVlcAudioPlayerAvailable().toString()

    @JvmStatic
    fun prepareFile(path: String): String {
        val player: AudioPlayer = createVlcjAudioPlayer()
        try {
            runBlocking { withTimeout(30_000L) { player.prepare(AudioSource.File(path)) } }
            val state: PlayerState = player.stateFlow.value
            if (state !is PlayerState.Error) return state.javaClass.simpleName
            val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
            val video: MutableList<String> = mutableListOf()
            var current: Throwable? = state.cause
            while (current != null && seen.add(current)) {
                if (current.javaClass.name.startsWith("io.github.jamal_wia.kmptoolkit.video.")) video += current.javaClass.name
                current = current.cause
            }
            return "Error|${state.cause.javaClass.name}|video=$video|message=${state.cause.message}"
        } finally {
            player.release()
        }
    }
}
