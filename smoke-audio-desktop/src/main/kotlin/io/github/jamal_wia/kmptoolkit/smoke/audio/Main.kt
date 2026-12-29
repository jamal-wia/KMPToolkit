package io.github.jamal_wia.kmptoolkit.smoke.audio

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.javafx.createJavaFxAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.javafx.isJavaFxAudioPlayerAvailable
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioBackend
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioFormat
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackError
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackState
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveResult
import io.github.jamal_wia.kmptoolkit.audio.player.live.createLiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.vlcj.createVlcjAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.vlcj.isVlcAudioPlayerAvailable
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.opus.OpusEncoding
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/*
 * JVM publication smoke of the desktop audio player (plan 5.9). Not a test and not published: a plain JVM program that proves the
 * desktop engine artifacts resolve (project dependencies by default, the released coordinates with -PusePublishedArtifacts) and
 * run. It creates both players (creation touches no native code), prints both probes, and for every engine whose probe says it can
 * run, plays a generated one-second WAV through prepare, play, Completed and release. Then the recorder takes two seconds of the
 * default input into a WAV and a FLAC file of equal length; a machine with no usable microphone skips that step. Last, the
 * live player plays a second of a tone and drains; a machine with no usable output skips that step.
 *
 *   SMOKE-RESULT: PASS                  every engine passed
 *   SMOKE-RESULT: PASS-WITH-SKIP (...)  the named engines were unavailable here, at least one other passed
 *   SMOKE-RESULT: FAIL <reason>         anything else (no engine played at all; also a skip, with -Pkmptoolkit.smoke.required=true); exit code 1
 */

private const val SAMPLE_RATE: Int = 8_000
private const val LIVE_SAMPLE_RATE: Int = 16_000
private const val STEP_BOUND_SECONDS: Int = 30
private const val BLOCKING_BOUND_SECONDS: Int = 30

/**
 * With the smoke required, macOS and Linux must record and play through their native host: `Auto` could fall back to
 * Java Sound and pass without having run it.
 */
private fun nativeRequired(required: Boolean): Boolean {
    val os: String = System.getProperty("os.name").lowercase()
    return required && (os.startsWith("mac") || os.startsWith("linux"))
}

private fun runRecorder(directory: File, native: Boolean): EngineOutcome {
    val backend: DesktopAudioBackend = if (native) DesktopAudioBackend.NATIVE else DesktopAudioBackend.AUTO
    println("recorder: backend=$backend")
    var recorder: AudioRecorder? = null
    var outcome: EngineOutcome = try {
        val created: AudioRecorder = createAudioRecorder(backend = backend, encoders = listOf(OpusEncoding)).also { recorder = it }
        runBlocking { withTimeout(STEP_BOUND_SECONDS.seconds) { recordToFiles(created, directory) } }
    } catch (e: Throwable) {
        EngineOutcome.Failed("${e::class.java.name}: ${e.message}")
    }
    try {
        bounded("recorder release") { recorder?.release() }
    } catch (e: Throwable) {
        outcome = EngineOutcome.Failed("release: ${e::class.java.name}: ${e.message}")
    }
    return outcome
}

/** Queues one second of a 440 Hz tone into the live player and waits until it has been played. */
private suspend fun playLiveTone(player: LiveAudioPlayer): EngineOutcome {
    val tone = FloatArray(LIVE_SAMPLE_RATE) { (0.25 * sin(2.0 * PI * 440.0 * it / LIVE_SAMPLE_RATE)).toFloat() }
    val started: LiveResult<Unit> = player.start()
    if (started is LiveResult.Failure) {
        return if (started.error is LivePlaybackError.OutputUnavailable) {
            EngineOutcome.Unavailable
        } else {
            EngineOutcome.Failed("start: ${started.error}")
        }
    }
    val written: LiveResult<Unit> = player.writeAll(tone)
    if (written is LiveResult.Failure) return EngineOutcome.Failed("write: ${written.error}")
    val drained: LiveResult<Unit> = player.drain()
    if (drained is LiveResult.Failure) return EngineOutcome.Failed("drain: ${drained.error}")
    val end: LivePlaybackState = player.state.value
    return if (end is LivePlaybackState.Ended) EngineOutcome.Passed else EngineOutcome.Failed("ended in $end")
}

private fun runLivePlayer(native: Boolean): EngineOutcome {
    val backend: DesktopAudioBackend = if (native) DesktopAudioBackend.NATIVE else DesktopAudioBackend.AUTO
    println("live: backend=$backend")
    var player: LiveAudioPlayer? = null
    var outcome: EngineOutcome = try {
        val config = LivePlaybackConfig(LiveAudioFormat(LIVE_SAMPLE_RATE, channelCount = 1))
        val created: LiveAudioPlayer = createLiveAudioPlayer(config, backend).also { player = it }
        runBlocking { withTimeout(STEP_BOUND_SECONDS.seconds) { playLiveTone(created) } }
    } catch (e: Throwable) {
        EngineOutcome.Failed("${e::class.java.name}: ${e.message}")
    }
    try {
        bounded("live release") { player?.release() }
    } catch (e: Throwable) {
        outcome = EngineOutcome.Failed("release: ${e::class.java.name}: ${e.message}")
    }
    return outcome
}

/** A one-second 16-bit mono 440 Hz tone as a WAV file image. */
private fun oneSecondWav(): ByteArray {
    val samples: Int = SAMPLE_RATE
    val dataBytes: Int = samples * 2
    val buffer: ByteBuffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
    buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
    buffer.put("data".toByteArray()).putInt(dataBytes)
    for (i: Int in 0 until samples) buffer.putShort((sin(2.0 * PI * 440.0 * i / SAMPLE_RATE) * 8_000).toInt().toShort())
    return buffer.array()
}

private suspend fun playToCompletion(player: AudioPlayer, file: File): EngineOutcome {
    // One bound over the whole path, so a load whose own deadline stopped working ends as a FAIL line, not a hung task.
    val end: PlayerState = withTimeout(STEP_BOUND_SECONDS.seconds) {
        player.prepare(AudioSource.File(file.absolutePath))
        player.play()
        player.stateFlow.first { it is PlayerState.Completed || it is PlayerState.Error }
    }
    return if (end is PlayerState.Completed) EngineOutcome.Passed else EngineOutcome.Failed("ended in $end")
}

/** Where blocking library calls (the probes, release) run, so that a bound can abandon them without waiting for them. */
private val blockingScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Runs a blocking [block] with a bound: a call that does not return in [BLOCKING_BOUND_SECONDS] is abandoned (its thread is left
 * to the process exit) and counts as a failure of [what].
 */
private fun <T> bounded(what: String, block: () -> T): T = runBlocking {
    val deferred: Deferred<T> = blockingScope.async { block() }
    try {
        withTimeout(BLOCKING_BOUND_SECONDS.seconds) { deferred.await() }
    } catch (e: TimeoutCancellationException) {
        throw IllegalStateException("$what did not return within $BLOCKING_BOUND_SECONDS s", e)
    }
}

private fun runEngine(name: String, probe: () -> Boolean, player: AudioPlayer, directory: File): EngineOutcome {
    var outcome: EngineOutcome = try {
        val available: Boolean = bounded("$name probe", probe)
        println("probe $name: available=$available")
        if (!available) {
            EngineOutcome.Unavailable
        } else {
            val wav: File = File(directory, "$name.wav").also { it.writeBytes(oneSecondWav()) }
            runBlocking { playToCompletion(player, wav) }
        }
    } catch (e: Throwable) {
        EngineOutcome.Failed("${e::class.java.name}: ${e.message}")
    }
    // The release is the last step of an engine's pass (plan 5.9 step 3), and it runs whatever happened before: a release that
    // throws or hangs turns a Passed into a Failed, and never hides an earlier failure.
    val releaseFailure: Throwable? = try {
        bounded("$name release") { player.release() }
        null
    } catch (e: Throwable) {
        e
    }
    if (releaseFailure != null) {
        val reason: String = "release: ${releaseFailure::class.java.name}: ${releaseFailure.message}"
        outcome = when (outcome) {
            is EngineOutcome.Passed -> EngineOutcome.Failed(reason)
            is EngineOutcome.Failed -> EngineOutcome.Failed("${outcome.reason}; $reason")
            // An unavailable engine never started; a failing release of it is still a defect of the published artifact.
            is EngineOutcome.Unavailable -> EngineOutcome.Failed(reason)
        }
    }
    return outcome
}

fun main() {
    val required: Boolean = System.getProperty("kmptoolkit.smoke.required") == "true"
    val directory: File = Files.createTempDirectory("kmptoolkit-smoke-audio-").toFile()
    val created: MutableList<AudioPlayer> = mutableListOf()
    val verdict: Verdict = try {
        // Creation must not touch native code: both players exist before either probe runs.
        val javafx: AudioPlayer = createJavaFxAudioPlayer().also { created.add(it) }
        val vlcj: AudioPlayer = createVlcjAudioPlayer().also { created.add(it) }
        val outcomes: Map<String, EngineOutcome> = linkedMapOf(
            "javafx" to runEngine("javafx", ::isJavaFxAudioPlayerAvailable, javafx, directory),
            "vlcj" to runEngine("vlcj", ::isVlcAudioPlayerAvailable, vlcj, directory),
            "recorder" to runRecorder(directory, nativeRequired(required)),
            "live" to runLivePlayer(nativeRequired(required)),
        )
        judge(outcomes, required)
    } catch (e: Throwable) {
        Verdict("SMOKE-RESULT: FAIL ${e::class.java.name}: ${e.message}", ok = false)
    } finally {
        // Release is idempotent: this covers a player whose engine never ran and a creation that threw half-way.
        created.forEach { player: AudioPlayer -> val _ = runCatching { bounded("release") { player.release() } } }
        directory.deleteRecursively()
    }
    println(verdict.line)
    // Native engines may leave non-daemon threads: end the process by the verdict, not by their shutdown.
    exitProcess(if (verdict.ok) 0 else 1)
}
