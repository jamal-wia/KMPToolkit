package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoPlayerException
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlinx.coroutines.awaitCancellation
import kotlin.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * Breaker round 1 of group grp-f (`kmptoolkit-audio-player-javafx`, ticket 7.0.0). Default gate, no display needed:
 * every attack goes through the factory's video-engine seam with `FakeVideoPlaybackEngine`, or through an isolated class
 * loader. Derived from plan 3.7 and 6.3 ("no video type escapes: for every mapped failure, `cause::class.qualifiedName`
 * does not start with `…video.`"; creation never touches JavaFX; the probe never throws; `readyTimeoutMs =
 * Long.MAX_VALUE` so the common `loadTimeout` governs; the class-loader rule).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JavaFxAudioEngineBreakerR1Test {

    // ---- helpers -------------------------------------------------------------------------------------------------

    /** The JavaFX video engine's own "busy FX thread" type: `internal`, so its constructor is public in the bytecode. */
    private fun fxThreadUnresponsive(): Throwable =
        Class.forName("$VIDEO_JAVAFX.FxThreadUnresponsiveException")
            .getDeclaredConstructor(String::class.java)
            .newInstance("The JavaFX application thread did not respond within 10 s") as Throwable

    /** What `ToolkitJavaFxRuntime.ensureStartedLocked` throws when the first start finds the FX thread busy. */
    private fun videoRuntimeUnavailable(cause: Throwable): JavaFxVideoPlayerException.RuntimeUnavailable =
        JavaFxVideoPlayerException.RuntimeUnavailable::class.java
            .getDeclaredConstructor(Throwable::class.java)
            .newInstance(cause)

    /** Every class in the cause chain (cycle-safe) whose name lies in a video package of the suite. */
    private fun videoTypesInChain(failure: Throwable): List<String> {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        val leaked: MutableList<String> = mutableListOf()
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            val name: String = current::class.java.name
            if (name.startsWith(VIDEO_ROOT)) leaked += name
            current = current.cause
        }
        return leaked
    }

    private fun engineOver(
        fake: FakeVideoPlaybackEngine,
        classLoader: ClassLoader? = null,
        assetDirectories: List<String> = emptyList(),
        seenLoader: (ClassLoader) -> Unit = {},
    ): PlaybackEngine = javaFxAudioEngine(classLoader, assetDirectories) { loader: ClassLoader, _: Long ->
        seenLoader(loader)
        fake
    }

    private class InspectableLoader(urls: Array<URL>, parent: ClassLoader?) : URLClassLoader(urls, parent) {
        fun defined(name: String): Boolean = findLoadedClass(name) != null
    }

    private fun classpath(keepJavaFx: Boolean): Array<URL> {
        val entries: List<String> = System.getProperty("java.class.path").split(File.pathSeparator)
        val javaFx: List<String> = entries.filter { File(it).name.startsWith("javafx-") }
        assertTrue(javaFx.isNotEmpty(), "control: expected the OpenJFX jars on the test classpath: $entries")
        val kept: List<String> = if (keepJavaFx) entries else entries - javaFx.toSet()
        return kept.map { File(it).toURI().toURL() }.toTypedArray()
    }

    private fun runIsolated(loader: ClassLoader, scenario: Class<*>): String {
        @Suppress("UNCHECKED_CAST")
        val callable: Callable<String> =
            loader.loadClass(scenario.name).getDeclaredConstructor().newInstance() as Callable<String>
        assertSame(loader, callable.javaClass.classLoader, "control: the scenario must be defined by the isolated loader")
        val thread: Thread = Thread.currentThread()
        val previous: ClassLoader? = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            return callable.call()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    // ---- F-1: a video type in the cause chain ---------------------------------------------------------------------

    /**
     * Defect class: video type escaping through a cause. `ToolkitJavaFxRuntime` wraps a busy FX thread at the first start
     * as `RuntimeUnavailable(FxThreadUnresponsiveException)`; the audio mapping copies `cause` as is, so the consumer's
     * `Error.cause.cause` is `…video.player.javafx.FxThreadUnresponsiveException`. Red while `mapJavaFxFailure` passes
     * a video-package cause through.
     */
    @Test
    fun `a busy FX thread at the first start leaves no video type in the mapped cause chain`() {
        val mapped: Throwable = mapJavaFxFailure(videoRuntimeUnavailable(fxThreadUnresponsive()))
        assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(mapped)
        assertEquals(emptyList(), videoTypesInChain(mapped), "video types in the chain of $mapped")
        // The diagnostic survives the mapping: the developer still learns that the FX thread was busy.
        assertTrue(
            generateSequence<Throwable>(mapped) { it.cause }.take(10).any { "did not respond" in it.message.orEmpty() },
            "the busy-thread diagnostic was lost from the chain of $mapped",
        )
    }

    /** The same leak end to end: what a consumer reads from `stateFlow` after `prepare`. */
    @Test
    fun `a prepare failing on a busy FX thread reports no video type anywhere in the error cause chain`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        fake.loadFailure = videoRuntimeUnavailable(fxThreadUnresponsive())
        val player: AudioPlayer = createAudioPlayer(engineOver(fake))
        try {
            runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(state.cause)
            assertEquals(emptyList(), videoTypesInChain(state.cause), "video types in the chain of ${state.cause}")
        } finally {
            player.release()
        }
    }

    // ---- the common deadline governs ------------------------------------------------------------------------------

    /**
     * Defect class: two deadlines racing (plan 2.6). A load the video engine never ends must end by the common
     * `loadTimeout` as `AudioPlayerLoadTimeoutException(loadTimeout)`, and not one virtual millisecond earlier. Turns red if
     * the factory hands the video engine a finite ready bound that the seam honours, or if a mapped timeout replaces the
     * configured one.
     */
    @Test
    fun `a load the video engine never ends is ended by the common load timeout exactly`() = runTest {
        val fake = FakeVideoPlaybackEngine(1_000L)
        fake.suspendLoads = true
        var readyBound: Long = 0L
        val engine: PlaybackEngine = javaFxAudioEngine(null, emptyList()) { _: ClassLoader, ready: Long ->
            readyBound = ready
            fake
        }
        val player: AudioPlayer = createAudioPlayer(
            engine,
            AudioPlayerConfig(loadTimeout = 2.seconds),
            StandardTestDispatcher(testScheduler),
        )
        try {
            assertEquals(Long.MAX_VALUE, readyBound)
            val prepare = launch { player.prepare(AudioSource.File("/never.mp3")) }
            advanceTimeBy(1_999L)
            runCurrent()
            assertIs<PlayerState.Preparing>(player.stateFlow.value, "ended before the deadline")
            advanceTimeBy(2L)
            runCurrent()
            prepare.join()
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            val cause: Throwable = state.cause
            assertIs<AudioPlayerLoadTimeoutException>(cause)
            assertEquals(2.seconds, cause.timeout)
        } finally {
            player.release()
        }
    }

    // ---- toolkit exit during a load (plan 10.7, module 05-platform-notes "Load deadline") ------------------------

    /** A proxy of one of the JavaFX video engine's internal ports, answering by method name. */
    private fun port(name: String, answer: (String, Array<out Any?>) -> Any?): Any {
        val type: Class<*> = Class.forName("$VIDEO_JAVAFX.$name")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self: Any, method: Method, args: Array<out Any?>? ->
            when (method.name) {
                "toString" -> "fake $name"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.get(0)
                else -> answer(method.name, args ?: emptyArray())
            }
        }
    }

    /**
     * The 10.7 race modelled exactly: the runtime check passed, then the toolkit exited, so the FX thread drops the
     * block that builds the player (`host.call` never resumes) and the exit probe answers `true`. With
     * `loadTimeout = Duration.INFINITE` the module docs (05-platform-notes, "Load deadline and silent sources") say
     * such a load ends "never"; the engine's exit watch (FxPlayback.open) ends it as `RuntimeUnavailable`. This test
     * pins what the code does (green) and is the evidence of the docs finding; it also checks that cause chain.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a toolkit exit racing a load ends as RuntimeUnavailable even with an infinite load timeout`() {
        val directory: File = AudioClips.privateDirectory()
        try {
            val clip: File = AudioClips.copyTo(directory, AudioClips.WAV)
            val runtime: Any = port("JavaFxRuntime") { _: String, _: Array<out Any?> -> Unit }
            // The exited toolkit dropped the block: the call never resumes, but stays cancellable like FxQueue.call.
            val never: suspend () -> Nothing = { awaitCancellation() }
            val startNever = never as (Continuation<Any?>) -> Any?
            val host: Any = port("FxHost") { method: String, args: Array<out Any?> ->
                when (method) {
                    "call" -> startNever(args.last() as Continuation<Any?>)
                    "hasExitedNow" -> true
                    "nanoTime" -> 0L
                    else -> Unit
                }
            }
            val source: Any = port("NativeSource") { _: String, _: Array<out Any?> -> Unit }
            val backend: Any = port("NativeBackend") { method: String, _: Array<out Any?> ->
                when (method) {
                    "getHost" -> host
                    "probe" -> source
                    else -> error("the player must never be built: $method")
                }
            }
            val engineClass: Class<*> = Class.forName("$VIDEO_JAVAFX.JavaFxVideoEngine")
            // The primary constructor (the one without the synthetic default-argument mask): runtime, class loader,
            // frame rate, ready timeout, backend, transient-retry budget and retry listener. A budget of 0 is "no retry".
            val constructor = engineClass.declaredConstructors.single { it.parameterCount == ENGINE_CONSTRUCTOR_PARAMETERS }
            val provider: () -> Any = { backend }
            val noRetryListener: (Int, Throwable) -> Unit = { _: Int, _: Throwable -> }
            val video = constructor.newInstance(
                runtime,
                javaClass.classLoader,
                30,
                ENGINE_READY_TIMEOUT_MS,
                provider,
                0L,
                noRetryListener,
            ) as VideoPlaybackEngine
            val player: AudioPlayer = createAudioPlayer(
                javaFxAudioEngine(null, emptyList()) { _: ClassLoader, _: Long -> video },
                AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            )
            try {
                runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File(clip.absolutePath)) } }
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Error>(state)
                assertIs<JavaFxAudioPlayerException.RuntimeUnavailable>(state.cause, "cause ${state.cause}")
                assertEquals(emptyList(), videoTypesInChain(state.cause))
            } finally {
                player.release()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    // ---- class-loader rules: no hardcoded root --------------------------------------------------------------------

    /**
     * Defect class: hardcoded asset root / wrong loader. An explicit loader whose only resource lives under a custom
     * prefix resolves through `assetDirectories` given with stray slashes, while the calling thread's context loader
     * (which also has a same-named resource at its root) is ignored; the video engine gets that same explicit loader.
     */
    @Test
    fun `an explicit loader under a custom root wins over the context loader`() {
        val explicitRoot: File = AudioClips.privateDirectory()
        val contextRoot: File = AudioClips.privateDirectory()
        val thread: Thread = Thread.currentThread()
        val previous: ClassLoader? = thread.contextClassLoader
        try {
            File(explicitRoot, "game/sfx").mkdirs()
            File(explicitRoot, "game/sfx/beep.mp3").writeBytes(byteArrayOf(1))
            File(contextRoot, "beep.mp3").writeBytes(byteArrayOf(2))
            URLClassLoader(arrayOf(explicitRoot.toURI().toURL()), null).use { explicit: URLClassLoader ->
                URLClassLoader(arrayOf(contextRoot.toURI().toURL()), null).use { context: URLClassLoader ->
                    thread.contextClassLoader = context
                    val fake = FakeVideoPlaybackEngine(1_000L)
                    var handed: ClassLoader? = null
                    val engine: PlaybackEngine =
                        engineOver(fake, explicit, listOf("/missing/", "/game/sfx/")) { handed = it }
                    runBlocking { withTimeout(BOUND_MS) { engine.load(AudioSource.Asset("/beep.mp3")) } }
                    assertSame(explicit, handed)
                    assertEquals(listOf<VideoSource>(VideoSource.Asset("game/sfx/beep.mp3")), fake.loadedSources.toList())
                }
            }
        } finally {
            thread.contextClassLoader = previous
            explicitRoot.deleteRecursively()
            contextRoot.deleteRecursively()
        }
    }

    /**
     * Defect class: loader resolved lazily. `null` means the context loader of the thread that CREATED the player; a
     * later change of that thread's context loader, or a load from another thread, must not change where assets
     * resolve.
     */
    @Test
    fun `the context loader is captured at creation and not at load`() {
        val atCreation: File = AudioClips.privateDirectory()
        val atLoad: File = AudioClips.privateDirectory()
        val thread: Thread = Thread.currentThread()
        val previous: ClassLoader? = thread.contextClassLoader
        try {
            File(atCreation, "a").mkdirs()
            File(atCreation, "a/click.wav").writeBytes(byteArrayOf(1))
            File(atLoad, "b").mkdirs()
            File(atLoad, "b/click.wav").writeBytes(byteArrayOf(2))
            URLClassLoader(arrayOf(atCreation.toURI().toURL()), null).use { first: URLClassLoader ->
                URLClassLoader(arrayOf(atLoad.toURI().toURL()), null).use { second: URLClassLoader ->
                    thread.contextClassLoader = first
                    val fake = FakeVideoPlaybackEngine(1_000L)
                    val engine: PlaybackEngine = engineOver(fake, null, listOf("b", "a"))
                    thread.contextClassLoader = second
                    runBlocking { withTimeout(BOUND_MS) { engine.load(AudioSource.Asset("click.wav")) } }
                    assertEquals(listOf<VideoSource>(VideoSource.Asset("a/click.wav")), fake.loadedSources.toList())
                }
            }
        } finally {
            thread.contextClassLoader = previous
            atCreation.deleteRecursively()
            atLoad.deleteRecursively()
        }
    }

    // ---- ownership -------------------------------------------------------------------------------------------------

    /** Defect class: double dispose / missing dispose of the engine-owned video engine through the public player. */
    @Test
    fun `releasing the player twice disposes the video engine exactly once`() {
        val fake = FakeVideoPlaybackEngine(1_000L)
        val player: AudioPlayer = createAudioPlayer(engineOver(fake))
        runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.File("/clip.mp3")) } }
        assertIs<PlayerState.Ready>(player.stateFlow.value, "control: the fake must load")
        player.release()
        player.release()
        assertEquals(1, fake.disposeCount, "the video engine must be disposed exactly once")
        assertTrue(fake.releaseCount >= 1, "the loaded source must be released")
    }

    // ---- creation never touches JavaFX, the probe never throws ----------------------------------------------------

    /**
     * Defect class: native/JavaFX code touched at creation. With OpenJFX ON the classpath (the case the existing test
     * cannot see: it removes the jars), creating a player, every transport call while `Idle` and a double release must
     * define no JavaFX class and none of the video engine's toolkit classes. Red if the factory, `resolveClassLoader`
     * or the engine constructor ever reaches `FxThread`, `JavaFxBackend` or a `javafx.*` class.
     */
    @Test
    fun `creating and releasing a player with OpenJFX on the classpath defines no JavaFX class`() {
        InspectableLoader(classpath(keepJavaFx = true), ClassLoader.getPlatformClassLoader()).use { loader ->
            assertEquals("", runIsolated(loader, CreationTouchesNoJavaFxScenario::class.java))
            assertTrue(
                loader.defined("$VIDEO_JAVAFX.JavaFxVideoEngine"),
                "control: the scenario must have built the JavaFX video engine in this loader",
            )
            val touched: List<String> = JAVAFX_MARKERS.filter { loader.defined(it) }
            assertEquals(emptyList(), touched, "classes defined by creating and releasing a player")
        }
    }

    /** Defect class: probe throwing / racing under concurrency on a machine without OpenJFX. */
    @Test
    fun `eight concurrent probes and prepares without OpenJFX all answer typed and none throws`() {
        URLClassLoader(classpath(keepJavaFx = false), ClassLoader.getPlatformClassLoader()).use { loader ->
            assertEquals("", runIsolated(loader, ConcurrentNoJavaFxScenario::class.java))
        }
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val ENGINE_CONSTRUCTOR_PARAMETERS: Int = 7
        const val VIDEO_ROOT: String = "io.github.jamal_wia.kmptoolkit.video."
        const val VIDEO_JAVAFX: String = "io.github.jamal_wia.kmptoolkit.video.player.javafx"
        val JAVAFX_MARKERS: List<String> = listOf(
            "javafx.application.Platform",
            "javafx.scene.media.Media",
            "javafx.scene.media.MediaPlayer",
            "com.sun.javafx.application.PlatformImpl",
            "$VIDEO_JAVAFX.FxThread",
            "$VIDEO_JAVAFX.JavaFxBackend",
            "$VIDEO_JAVAFX.JavaFxHost",
        )
    }
}
