package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.nio.file.Files
import kotlin.test.fail
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume

/** The checked-in clips: one second of silent WAV, three seconds of silent AAC in M4A, one second of a 440 Hz MP3 tone. */
internal object AudioClips {
    const val WAV: String = "silence-8khz-1s.wav"
    const val M4A: String = "silence-aac-3s.m4a"
    const val MP3: String = "tone-440hz-1s.mp3"
    const val WAV_DURATION_MS: Long = 1_000L
    const val M4A_DURATION_MS: Long = 3_000L
    const val MP3_DURATION_MS: Long = 1_000L

    /** Copies [asset] into [directory] and returns the copy, for `AudioSource.File`. */
    fun copyTo(directory: File, asset: String): File {
        val target = File(directory, asset)
        val stream = AudioClips::class.java.classLoader.getResourceAsStream(asset)
            ?: error("test clip $asset missing from the test classpath")
        stream.use { input -> target.outputStream().use { input.copyTo(it) } }
        return target
    }

    /** A directory of the calling test's own, to be deleted by it. */
    fun privateDirectory(): File =
        // timing-hygiene-ignore: TH4 private-dir the test deletes it in its finally block
        Files.createTempDirectory("kmptoolkit-audio-vlcj-").toFile()
}

internal const val VLC_REQUIRED_PROPERTY: String = "kmptoolkit.vlc.required"

/** Hard real-time bound for every wait on the native player. */
internal const val HANG_MS: Long = 30_000L

/**
 * Skips the calling test where no libVLC matching the JVM's architecture can be loaded (no VLC installed, or one of
 * another CPU architecture, as the x86_64 VLC on an arm64 Mac). With `-Pvlc.required=true` the skip becomes a failure,
 * so a machine meant to run the real-media tier cannot silently skip all of it.
 */
internal fun assumeVlc() {
    val available: Boolean = isVlcAudioPlayerAvailable()
    if (!available && System.getProperty(VLC_REQUIRED_PROPERTY).toBoolean()) {
        fail("libVLC is not available on this machine, and $VLC_REQUIRED_PROPERTY is set")
    }
    Assume.assumeTrue("libVLC matching this JVM is not available on this machine", available)
}

/** Prepares [source] and returns the state after it. */
internal fun AudioPlayer.prepareBlocking(source: AudioSource): PlayerState = HangDump.guard("prepare $source") {
    runBlocking {
        withTimeout(HANG_MS) { prepare(source) }
        stateFlow.value
    }
}

/** Waits (flow wait, hard bound) until the state is a [PlayerState.Completed] or a [PlayerState.Error]. */
internal fun AudioPlayer.awaitEnd(): PlayerState = runBlocking {
    withTimeout(HANG_MS) { stateFlow.first { it is PlayerState.Completed || it is PlayerState.Error } }
}
