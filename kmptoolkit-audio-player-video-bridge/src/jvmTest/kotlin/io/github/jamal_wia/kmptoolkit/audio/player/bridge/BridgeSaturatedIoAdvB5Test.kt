package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 5, unit B, character hostile-engine (hostile environment): the application has saturated
 * `Dispatchers.IO` with blocked work of its own.
 *
 * Sentence checked (bridge KDoc / 01-overview): "Lookups run on views of `Dispatchers.IO` that are not its own limit ...
 * and never starve the application's own use of `Dispatchers.IO`": the two uses are independent of each other, so an
 * application that parks more tasks than `Dispatchers.IO` has threads must not stall the asset lookup of a `load`.
 */
class BridgeSaturatedIoAdvB5Test {

    @Test
    fun `an asset lookup completes while the application has parked every Dispatchers IO thread`() {
        val root: File = privateDir()
        try {
            root.writeResource("tone.mp3")
            val video = ScriptedVideoEngine()
            val engine: PlaybackEngine = bridgeOver(video, classLoader = isolatedLoader(root))
            val release = CountDownLatch(1)
            val parked = AtomicInteger()
            val app: MutableList<Job> = mutableListOf()
            val total = 200
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                repeat(total) {
                    app += appScope.launch {
                        parked.incrementAndGet()
                        release.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                    }
                }
                // control: the application really holds more threads than the default parallelism of Dispatchers.IO
                val settle = CountDownLatch(1)
                var waited = 0L
                while (parked.get() < 64 && waited < HANG_BOUND_MS) {
                    settle.await(10, TimeUnit.MILLISECONDS)
                    waited += 10
                }
                assertTrue(parked.get() >= 64, "control: only ${parked.get()} application tasks are parked")
                val loaded: Boolean? = runBlocking {
                    withTimeoutOrNull(HANG_BOUND_MS) { engine.load(AudioSource.Asset("tone.mp3")); true }
                }
                assertEquals(true, loaded, "the asset lookup stalled behind ${parked.get()} parked application tasks")
                assertEquals(listOf<VideoSource>(VideoSource.Asset("tone.mp3")), video.loaded.toList())
            } finally {
                release.countDown()
                appScope.cancel()
                runBlocking { withTimeoutOrNull(HANG_BOUND_MS) { app.forEach { it.join() } } }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
