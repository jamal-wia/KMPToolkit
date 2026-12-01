package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import com.sun.net.httpserver.HttpServer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The child JVM of [JavaFxAudioProcessExitRealMediaAdvRm1Test]: one scenario per run, named by the first argument, the clip
 * directory by the second. It prints `RESULT <text>` lines for the parent and leaves by returning from `main` (the parent
 * then sees whether anything keeps the JVM alive) or by `System.exit`, as the scenario says.
 */
object AudioProcessExitAdvRm1Main {

    private fun player(loadTimeoutSeconds: Int = 30): AudioPlayer =
        createJavaFxAudioPlayer(AudioPlayerConfig(positionUpdateIntervalMs = 25L, loadTimeout = loadTimeoutSeconds.seconds))

    private fun exitToolkit() {
        // Platform.exit() by reflection: the main code of this module names no JavaFX type, nor does this file.
        Class.forName("javafx.application.Platform").getMethod("exit").invoke(null)
    }

    private fun clip(directory: File): AudioSource = AudioSource.File(File(directory, AudioClips.M4A).absolutePath)

    @JvmStatic
    fun main(args: Array<String>) {
        val directory = File(args[1])
        when (args[0]) {
            "toolkit-exit-during-load" -> toolkitExitDuringLoad()
            "toolkit-exit-while-playing" -> toolkitExitWhilePlaying(directory)
            "system-exit-while-playing" -> {
                val player: AudioPlayer = player()
                runBlocking { player.prepare(clip(directory)) }
                player.play()
                println("RESULT playing ${player.stateFlow.value}")
                System.exit(0)
            }
            "release-then-toolkit-exit" -> {
                val player: AudioPlayer = player()
                runBlocking { player.prepare(clip(directory)) }
                player.play()
                userRest(300L)
                player.release()
                exitToolkit()
                println("RESULT returned from main")
            }
            else -> error("unknown scenario ${args[0]}")
        }
    }

    /** A remote source whose server never answers, so the load is still waiting when the toolkit exits. */
    private fun toolkitExitDuringLoad() {
        val gate = CompletableDeferred<Unit>()
        val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { _ -> runBlocking { gate.await() } }
        server.start()
        try {
            val player: AudioPlayer = player(loadTimeoutSeconds = 60)
            // Start the toolkit first, so that the exit races the load and not the start.
            println("RESULT available ${isJavaFxAudioPlayerAvailable()}")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val load: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                player.prepare(AudioSource.Remote("http://127.0.0.1:${server.address.port}/silent.mp3"))
            }
            userRest(500L)
            exitToolkit()
            val ended: Boolean = runBlocking { withTimeoutOrNull(15_000L) { load.join() } } != null
            println("RESULT load ended within 15 s: $ended, state ${player.stateFlow.value}")
            val second: AudioPlayer = player(loadTimeoutSeconds = 60)
            val secondState: PlayerState? = runBlocking {
                withTimeoutOrNull(15_000L) {
                    second.prepare(AudioSource.Asset(AudioClips.WAV))
                    second.stateFlow.value
                }
            }
            println("RESULT a new prepare after the exit: $secondState")
            println("RESULT available after the exit ${isJavaFxAudioPlayerAvailable()}")
            player.release()
            second.release()
        } finally {
            gate.complete(Unit)
            server.stop(0)
        }
        System.exit(0)
    }

    private fun toolkitExitWhilePlaying(directory: File) {
        val player: AudioPlayer = player()
        runBlocking { player.prepare(clip(directory)) }
        player.play()
        userRest(300L)
        exitToolkit()
        val settled: PlayerState? = runBlocking {
            withTimeoutOrNull(8_000L) { player.stateFlow.first { it !is PlayerState.Playing } }
        }
        println("RESULT after a toolkit exit while playing: settled $settled, state ${player.stateFlow.value}, playhead ${player.playbackPositionFlow.value}")
        player.release()
        System.exit(0)
    }
}
