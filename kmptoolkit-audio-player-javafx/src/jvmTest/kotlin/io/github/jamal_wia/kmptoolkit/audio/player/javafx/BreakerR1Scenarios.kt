package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import java.util.concurrent.Callable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Group grp-f, breaker round 1. Runs inside a class loader that DOES see OpenJFX (see
 * [JavaFxAudioEngineBreakerR1Test]): creating a player, driving every transport call while nothing is loaded and
 * releasing it must not load a single JavaFX class (plan 3.7: "Never touches JavaFX here"). Returns `""` on success,
 * else what went wrong; the caller then inspects which classes the loader defined. No kotlin.test here: its asserter is
 * resolved through the context loader, and a failure must be reported as data.
 */
internal class CreationTouchesNoJavaFxScenario : Callable<String> {

    override fun call(): String {
        val player: AudioPlayer = createJavaFxAudioPlayer()
        val problems: MutableList<String> = mutableListOf()
        try {
            if (player.stateFlow.value != PlayerState.Idle) problems += "created as ${player.stateFlow.value}"
            player.setVolume(0.5f)
            player.setMuted(true)
            player.setRepeatMode(RepeatMode.One)
            player.setPlaybackSpeed(1.5f)
            player.seekTo(500L)
            player.play()
            player.pause()
            player.stop()
            player.unload()
            if (player.stateFlow.value != PlayerState.Idle) problems += "after Idle transport ${player.stateFlow.value}"
        } finally {
            player.release()
            player.release()
        }
        return problems.joinToString("; ")
    }
}

/**
 * Group grp-f, breaker round 1. Runs inside a class loader that cannot see OpenJFX: eight players prepared and eight
 * probes asked at the same time, from pool threads. Every probe answers `false` without throwing and every prepare ends
 * in `Error(JavaFxAudioPlayerException.RuntimeUnavailable)` (plan 3.7, 6.3: "the probe never throws"). Returns `""` on
 * success, else every deviation.
 */
internal class ConcurrentNoJavaFxScenario : Callable<String> {

    override fun call(): String = runBlocking(Dispatchers.Default) {
        withTimeout(BOUND_MS) {
            List(PARALLEL) { index: Int ->
                async {
                    val problems: MutableList<String> = mutableListOf()
                    val probe: Boolean = try {
                        isJavaFxAudioPlayerAvailable()
                    } catch (thrown: Throwable) {
                        problems += "probe $index threw $thrown"
                        false
                    }
                    if (probe) problems += "probe $index answered true without OpenJFX"
                    val player: AudioPlayer = createJavaFxAudioPlayer()
                    try {
                        player.prepare(AudioSource.Asset(NoJavaFxAudioScenario.ASSET))
                        val state: PlayerState = player.stateFlow.value
                        val cause: Throwable? = (state as? PlayerState.Error)?.cause
                        if (cause !is JavaFxAudioPlayerException.RuntimeUnavailable) {
                            problems += "player $index ended as $state"
                        }
                    } finally {
                        player.release()
                    }
                    problems
                }
            }.awaitAll().flatten().joinToString("; ")
        }
    }

    private companion object {
        const val PARALLEL: Int = 8
        const val BOUND_MS: Long = 30_000L
    }
}
