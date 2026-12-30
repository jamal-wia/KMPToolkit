package io.github.jamal_wia.kmptoolkit.video.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.createVideoPlayer
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlin.test.fail
import org.junit.Assume

/** The checked-in clip: 64×48 solid red, 3 s, H.264 baseline + silent AAC, ~4 KB. */
internal object TestClip {
    const val ASSET: String = "red-64x48-3s.mp4"
    const val WIDTH: Int = 64
    const val HEIGHT: Int = 48
    const val DURATION_MS: Long = 3_000L

    /**
     * The churn clip: 3 s of silent AAC in an `.m4a`, audio only and as long as [ASSET]. On macOS it stays on the
     * AVFoundation backend like the video clip (JavaFX hands WAV to GStreamer instead), but a player without a
     * video track never gets a CoreVideo display link, so it cannot hit the OpenJFX dispose race (see
     * `docs/kmptoolkit-video-player-javafx/05-platform-notes.md`, section "Known issue: releasing a video player on macOS can crash the JVM").
     */
    const val AUDIO_ASSET: String = "silence-aac-3s.m4a"

    /** A copy on disk, for [io.github.jamal_wia.kmptoolkit.video.player.VideoSource.File]. */
    fun copyToTempFile(): File = copyAssetToTempFile(ASSET, "kmptoolkit-clip", ".mp4")

    /** A copy of [AUDIO_ASSET] on disk. */
    fun copyAudioToTempFile(): File = copyAssetToTempFile(AUDIO_ASSET, "kmptoolkit-audio", ".m4a")

    private fun copyAssetToTempFile(asset: String, prefix: String, suffix: String): File {
        val file: File = File.createTempFile(prefix, suffix).apply { deleteOnExit() }
        val stream = TestClip::class.java.classLoader.getResourceAsStream(asset)
            ?: error("test clip $asset missing from the test classpath")
        stream.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }
}

/**
 * Skips the calling test where JavaFX cannot run — a headless CI machine, or a JDK the OpenJFX jars
 * do not load on. Everything else about the engine is asserted, never skipped.
 *
 * With `-Pjavafx.required=true` (forwarded as the [JAVAFX_REQUIRED_PROPERTY] system property) the
 * skip becomes a failure, so a machine that is meant to run the real-engine tests cannot silently
 * skip all of them.
 */
internal fun assumeJavaFxMedia() {
    val available: Boolean = isJavaFxMediaAvailable()
    if (!available && System.getProperty(JAVAFX_REQUIRED_PROPERTY).toBoolean()) {
        fail("JavaFX Media is not available on this machine, and $JAVAFX_REQUIRED_PROPERTY is set")
    }
    Assume.assumeTrue("JavaFX Media is not available on this machine", available)
}

internal const val JAVAFX_REQUIRED_PROPERTY: String = "kmptoolkit.javafx.required"

/**
 * Gate of every test that decodes or releases real video through the real OpenJFX engine. Those tests fail because of
 * OpenJFX itself (on Windows loads stall or the playhead jumps to the end after `play()`; on macOS releasing a video
 * player can crash the JVM), so they run only when asked for: `-Pkmptoolkit.test.realVideo=true`. Without it they are
 * reported as skipped. With it, [assumeJavaFxMedia] applies as well. A test that needs no real video (the model tier,
 * audio-only media, a source that never decodes) calls [assumeJavaFxMedia] or nothing, and always runs.
 */
internal fun assumeRealVideo() {
    Assume.assumeTrue(
        "real OpenJFX video is opt-in: run with -P$REAL_VIDEO_PROPERTY=true",
        System.getProperty(REAL_VIDEO_PROPERTY).toBoolean(),
    )
    assumeJavaFxMedia()
}

internal const val REAL_VIDEO_PROPERTY: String = "kmptoolkit.test.realVideo"

/** Directory the build points the JVM crash logs at (the system property is set by the module's test task). */
internal const val HS_ERR_DIR_PROPERTY: String = "kmptoolkit.test.hsErrDir"

/**
 * JVM flags for a child JVM a test starts, mirroring the test task's own: a native crash inside
 * OpenJFX's macOS media backend then ends the child with SIGKILL (no macOS crash dialog) and leaves
 * its `hs_err` log under the build directory. See `docs/kmptoolkit-video-player-javafx/05-platform-notes.md`, section "Known issue: releasing a video player on macOS can crash the JVM".
 */
internal fun childJvmCrashGuardArgs(hsErrDir: String? = System.getProperty(HS_ERR_DIR_PROPERTY)): List<String> {
    val dir: String = hsErrDir ?: return emptyList()
    return listOf("-XX:OnError=kill -9 %p", "-XX:ErrorFile=" + File(dir, "hs_err_pid%p.log").path, "-D$HS_ERR_DIR_PROPERTY=$dir")
}

internal sealed interface EngineEvent {
    data object Completed : EngineEvent
    data class Failed(val cause: Throwable) : EngineEvent
    data class Buffering(val isBuffering: Boolean) : EngineEvent
    data class Size(val size: VideoSize?) : EngineEvent
}

internal class RecordingListener : VideoPlaybackEngineListener {
    val events: MutableList<EngineEvent> = CopyOnWriteArrayList()

    override fun onCompleted() {
        events += EngineEvent.Completed
    }

    override fun onFailed(cause: Throwable) {
        events += EngineEvent.Failed(cause)
    }

    override fun onBufferingChanged(isBuffering: Boolean) {
        events += EngineEvent.Buffering(isBuffering)
    }

    override fun onVideoSizeChanged(size: VideoSize?) {
        events += EngineEvent.Size(size)
    }
}

/** Polls [condition] every 20 ms until it holds or [timeoutMs] passes; fails with [message]. */
internal fun awaitTrue(timeoutMs: Long = 5_000L, message: () -> String, condition: () -> Boolean) {
    val deadline: Long = System.nanoTime() + timeoutMs * 1_000_000L
    while (!condition()) {
        if (System.nanoTime() > deadline) fail("Timed out after $timeoutMs ms: ${message()}")
        Thread.sleep(20L)
    }
}

/**
 * How long an engine of a real-media test builds the player again after the transient decoder error of OpenJFX on Windows
 * (`ERROR_MEDIA_INVALID` before READY, see `05-platform-notes.md`, "Windows: H.264 loads that fail at random"). Far longer
 * than the longest burst measured (about 14 s inside full Gradle runs), so a load of the checked-in clip fails only for a
 * burst no run has shown; the product default is 3 s. Every retry is counted and printed, never hidden.
 */
internal const val REAL_MEDIA_RETRY_BUDGET_MS: Long = 60_000L

/** A `readyTimeoutMs` at or above this is a hang bound for a load that should succeed; a smaller one is a timeout the test is about. */
private const val HANG_BOUND_MS: Long = 10_000L

/** The retries of real-media engines in this JVM, per test class, so the rate of the OS defect stays visible. */
internal object RealMediaRetries {
    private val perClass: ConcurrentHashMap<String, AtomicInteger> = ConcurrentHashMap()

    /** Retries seen in this JVM, all classes. */
    val total: Int get() = perClass.values.sumOf { it.get() }

    /**
     * A retry callback that names the test class that built the engine: the caller is found now, on the test thread, because
     * the callback itself runs on a coroutine thread whose stack names no test.
     */
    fun recorder(): (Int, Throwable) -> Unit {
        val owner: String = StackWalker.getInstance().walk { frames ->
            frames.map { it.className }.filter { it.startsWith(PACKAGE) && !it.contains("RealMediaRetries") && !it.contains("TestSupportKt") }
                .findFirst().orElse("unknown")
        }.substringAfterLast(".").substringBefore("$")
        return { attempt: Int, error: Throwable -> note(owner, attempt, error.message.orEmpty()) }
    }

    /** One retry of [owner], counted and printed: for a test that rebuilds a player itself (below the engine, where there is no retry). */
    fun note(owner: String, attempt: Int, message: String) {
        val seen: Int = perClass.computeIfAbsent(owner) { AtomicInteger() }.incrementAndGet()
        System.err.println("[javafx-retry] $owner: load attempt $attempt failed (${message.take(60)}); retries of this class so far: $seen, all classes: $total")
    }

    private const val PACKAGE: String = "io.github.jamal_wia.kmptoolkit.video.player.javafx"
}

/**
 * The engine of a test that loads the real clip: the production engine with [REAL_MEDIA_RETRY_BUDGET_MS] of retry. A
 * [readyTimeoutMs] of 10 s or more is a hang bound and is raised so that the whole budget fits; a smaller one is what the
 * test is about (a stall, a timeout) and is kept, with the retry bounded by it. A test of a failure path on purpose builds
 * `JavaFxVideoEngine(...)` itself and keeps the default budget.
 */
internal fun realMediaEngine(
    runtime: JavaFxRuntime = SystemJavaFxRuntime,
    classLoader: ClassLoader = Thread.currentThread().contextClassLoader ?: JavaFxVideoEngine::class.java.classLoader,
    maxFrameRate: Int = JavaFxVideoEngine.DEFAULT_MAX_FRAME_RATE,
    readyTimeoutMs: Long = JavaFxVideoEngine.DEFAULT_READY_TIMEOUT_MS,
): JavaFxVideoEngine = JavaFxVideoEngine(
    runtime = runtime,
    classLoader = classLoader,
    maxFrameRate = maxFrameRate,
    readyTimeoutMs = if (readyTimeoutMs >= HANG_BOUND_MS) maxOf(readyTimeoutMs, REAL_MEDIA_RETRY_BUDGET_MS + HANG_BOUND_MS) else readyTimeoutMs,
    transientRetryBudgetMs = REAL_MEDIA_RETRY_BUDGET_MS,
    onTransientRetry = RealMediaRetries.recorder(),
)

/** [createJavaFxVideoPlayer] over [realMediaEngine]. */
internal fun realMediaPlayer(
    config: VideoPlayerConfig = VideoPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
): VideoPlayer = createVideoPlayer(realMediaEngine(), config, coroutineContext)
