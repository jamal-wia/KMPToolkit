package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Hard real-time bound for every test that waits on another thread. */
internal const val HANG_BOUND_MS: Long = 10_000L

internal val DEFAULT_RANGE: ClosedFloatingPointRange<Float> = 0.5f..4f

/** Every failure the bridge maps is wrapped in this, so a test can tell a mapped throwable from a raw one. */
internal class Mapped(val original: Throwable) : Exception("mapped: ${original.message}", original)

@OptIn(ToolkitInternalApi::class)
internal fun bridgeOver(
    video: VideoPlaybackEngine,
    classLoader: ClassLoader = ClassLoader.getSystemClassLoader(),
    assetDirectories: List<String> = emptyList(),
    range: ClosedFloatingPointRange<Float> = DEFAULT_RANGE,
    mapFailure: (Throwable) -> Throwable = { cause: Throwable -> Mapped(cause) },
): PlaybackEngine = videoBackedPlaybackEngine(video, classLoader, assetDirectories, range, mapFailure)

/** Records what the audio engine reports. */
internal class RecordingListener : PlaybackEngineListener {
    val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
    val failures: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()

    override fun onCompleted() {
        events += "completed"
    }

    override fun onFailed(cause: Throwable) {
        events += "failed"
        failures += cause
    }

    override fun onBufferingChanged(isBuffering: Boolean) {
        events += "buffering=$isBuffering"
    }
}

/**
 * A video engine the test scripts completely: every call is logged, the installed listener can be reached even after
 * it was detached (a callback queued on a platform thread), and `load` and `release` run a hook.
 */
internal class ScriptedVideoEngine : VideoPlaybackEngine {
    val calls: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
    val loaded: CopyOnWriteArrayList<VideoSource> = CopyOnWriteArrayList()
    val disposeCount: AtomicInteger = AtomicInteger()
    val releaseCount: AtomicInteger = AtomicInteger()

    @Volatile
    var current: VideoPlaybackEngineListener? = null

    /** The last non-null listener ever installed, kept after a detach. */
    @Volatile
    var lastInstalled: VideoPlaybackEngineListener? = null

    @Volatile
    var onLoad: suspend (VideoSource) -> Unit = {}

    @Volatile
    var onRelease: () -> Unit = {}

    @Volatile
    var seekTargets: List<Long> = emptyList()

    override fun setListener(listener: VideoPlaybackEngineListener?) {
        current = listener
        if (listener != null) lastInstalled = listener
    }

    override suspend fun load(source: VideoSource) {
        loaded += source
        onLoad(source)
    }

    override fun start() {
        calls += "start"
    }

    override fun pause() {
        calls += "pause"
    }

    override fun seekTo(positionMs: Long) {
        calls += "seekTo($positionMs)"
        seekTargets = seekTargets + positionMs
    }

    override fun setSpeed(speed: Float) {
        calls += "setSpeed($speed)"
    }

    override fun setVolume(volume: Float) {
        calls += "setVolume($volume)"
    }

    override fun setLooping(looping: Boolean) {
        calls += "setLooping($looping)"
    }

    override fun durationMs(): Long = 4_200L

    override fun positionMs(): Long = 1_300L

    override fun bufferedPositionMs(): Long = 9_999L

    override fun release() {
        releaseCount.incrementAndGet()
        calls += "release"
        onRelease()
    }

    override fun dispose() {
        disposeCount.incrementAndGet()
        calls += "dispose"
    }
}

internal val ALL_SOURCES: List<AudioSource> = listOf(
    AudioSource.Asset("tone.mp3"),
    AudioSource.File("/tmp/none/tone.mp3"),
    AudioSource.Remote("https://example.test/tone.mp3"),
)

/** A class loader over `root` whose parent is the bootstrap loader, so the test classpath never answers. */
internal fun isolatedLoader(root: File): URLClassLoader = URLClassLoader(arrayOf(root.toURI().toURL()), null)

internal fun privateDir(): File = Files.createTempDirectory("kmptoolkit-bridge-test").toFile()

internal fun File.writeResource(name: String): File {
    val file = File(this, name)
    file.parentFile.mkdirs()
    file.writeText("x")
    return file
}

internal fun buildJar(jar: File, entries: List<String>) {
    JarOutputStream(jar.outputStream()).use { out: JarOutputStream ->
        for (name in entries) {
            out.putNextEntry(JarEntry(name))
            out.write(1)
            out.closeEntry()
        }
    }
}

internal fun jarLoader(jar: File): URLClassLoader = URLClassLoader(arrayOf(jar.toURI().toURL()), null)
