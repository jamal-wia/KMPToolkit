package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackRefusedException
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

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

    override fun onStartRefused(refusal: PlaybackRefusedException) {
        events += "refused ${refusal.domain} ${refusal.code}"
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

    // A fresh holder per write: an equal (equals()) listener must replace the old one, as the volatile field did.
    private class CurrentSlot(val listener: VideoPlaybackEngineListener?)
    private val currentCell: MutableStateFlow<CurrentSlot> = MutableStateFlow(CurrentSlot(null))
    var current: VideoPlaybackEngineListener?
        get() = currentCell.value.listener
        set(value) { currentCell.value = CurrentSlot(value) }

    /** The last non-null listener ever installed, kept after a detach. */
    // A fresh holder per write: an equal (equals()) listener must replace the old one, as the volatile field did.
    private class LastinstalledSlot(val listener: VideoPlaybackEngineListener?)
    private val lastInstalledCell: MutableStateFlow<LastinstalledSlot> = MutableStateFlow(LastinstalledSlot(null))
    var lastInstalled: VideoPlaybackEngineListener?
        get() = lastInstalledCell.value.listener
        set(value) { lastInstalledCell.value = LastinstalledSlot(value) }

    /** True from the moment a load reaches the engine until `release()`: the engine's handle on a source. */
    var holdsSource: Boolean by stateCell(false)

    var onLoad: suspend (VideoSource) -> Unit by stateCell({})

    var onRelease: () -> Unit by stateCell({})

    private val seekTargetsCell: MutableStateFlow<List<Long>> = MutableStateFlow(emptyList())

    /** Every seek target in call order. An accumulated list: the cell is appended to atomically, never read-then-set. */
    val seekTargets: List<Long> get() = seekTargetsCell.value

    override fun setListener(listener: VideoPlaybackEngineListener?) {
        current = listener
        if (listener != null) lastInstalled = listener
    }

    override suspend fun load(source: VideoSource) {
        loaded += source
        holdsSource = true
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
        seekTargetsCell.update { it + positionMs }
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

    override fun durationMs(): Long = if (holdsSource) 4_200L else 0L

    override fun positionMs(): Long = if (holdsSource) 1_300L else 0L

    override fun bufferedPositionMs(): Long = 9_999L

    override fun release() {
        releaseCount.incrementAndGet()
        holdsSource = false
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

/**
 * The real "nothing is loaded" check the plan asks of a conformance subclass: the playhead is 0 and the video engine
 * holds no source (the default of the base class in `kmptoolkit-audio-player` checks the playhead only).
 */
internal fun assertNothingLoaded(engine: PlaybackEngine, video: ScriptedVideoEngine) {
    kotlin.test.assertEquals(0L, engine.positionMs(), "playhead")
    kotlin.test.assertFalse(video.holdsSource, "the video engine still holds a source")
}
