package io.github.jamal_wia.kmptoolkit.smoke.audio

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Breaker test, review round 2 of grp-h. Plan 5.9 step 3: an engine passes by "prepare, play, `Completed`, release". A release
 * that fails is a defect of the published engine the smoke exists to catch, so it must not leave that engine `Passed`.
 *
 * `runEngine` is private in Main.kt, so it is reached by reflection, with a proxy `AudioPlayer` whose `prepare` and `play`
 * succeed, whose state is already `Completed`, and whose `release` throws.
 */
class ReleaseBreakerR2Test {
    private class BrokenReleasePlayer : InvocationHandler {
        val state: MutableStateFlow<PlayerState> = MutableStateFlow(PlayerState.Completed(1_000))

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
            "getStateFlow" -> state
            "prepare", "play" -> Unit
            "release" -> throw IllegalStateException("release broke")
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.get(0)
            "toString" -> "BrokenReleasePlayer"
            else -> throw UnsupportedOperationException(method.name)
        }
    }

    @Test
    fun aReleaseThatThrowsIsNotAPass() {
        val player: AudioPlayer = Proxy.newProxyInstance(
            AudioPlayer::class.java.classLoader,
            arrayOf(AudioPlayer::class.java),
            BrokenReleasePlayer(),
        ) as AudioPlayer
        val directory: File = Files.createTempDirectory("smoke-audio-breaker-r2-").toFile()
        try {
            val runEngine: Method = Class.forName("io.github.jamal_wia.kmptoolkit.smoke.audio.MainKt").declaredMethods
                .single { it.name == "runEngine" }
                .apply { isAccessible = true }
            val probe: () -> Boolean = { true }
            val outcome: Any? = runEngine.invoke(null, "fake", probe, player, directory)
            assertTrue(outcome is EngineOutcome.Failed, "release threw, yet the engine outcome is $outcome")
        } finally {
            directory.deleteRecursively()
        }
    }
}
