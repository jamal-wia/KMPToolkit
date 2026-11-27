package io.github.jamal_wia.kmptoolkit.video.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import platform.Foundation.NSBundle

/**
 * Unit I, round 1: the control of the video release-window reproducers (suspects r1-S4 to r1-S6): the same parked
 * load, with nobody releasing it, succeeds, so the reproducers prove the release is what ends it.
 */
@OptIn(ExperimentalForeignApi::class)
class AvPlayerVideoEngineLoadControlAdvI1Test {

    private val movie: String by lazy { writeTestMovie("kmptoolkit-video-player-ios-advi1") }

    private fun newEngine(): AvPlayerVideoEngine = AvPlayerVideoEngine(
        assetBundle = NSBundle.mainBundle,
        assetSubdirectories = emptyList(),
        managesAudioSession = false,
    )

    /** Control: the same window closed by a main-thread release is handled (the release sees no session either). */
    @Test
    fun `a load that nobody releases succeeds from the same parked state`() {
        val path: String = movie
        val engine: AvPlayerVideoEngine = newEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val loading: Deferred<Result<Unit>> =
                scope.async { runCatching { engine.load(VideoSource.File(path)) } }
            assertFalse(loading.isCompleted, "control: the load is parked on its hop to main")
            assertTrue(pumpMainLoopUntil(20.0) { loading.isCompleted }, "the load never settled")
            assertTrue(loading.getCompleted().isSuccess, "control: an unreleased load must succeed")
            assertTrue(engine.durationMs() > 0L, "control: the loaded source reports its length")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainLoopUntil(0.1) { false }
        }
    }

}
