package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import java.io.FileNotFoundException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * VideoPlaybackEngine: "[load] honors cancellation, throws to report failure, and leaves nothing playable behind in
 * either case". The JavaFX audio player reaches this engine through the audio bridge, whose own contract
 * (PlaybackEngine) adds "load ... discarding anything loaded before". A second load that fails while resolving its
 * source must not leave the first source loaded.
 */
class FailedResolveKeepsSourceAdvB8ModelTest {

    @Test
    fun aLoadThatFailsToResolveLeavesNothingPlayableBehind() = fxModel {
        val backend: ComposedBackend = composeAll(ScriptedBackend(host, script = StatusScript()), timeScript = TimeScript())
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            advanceBy(50)
            assertTrue(engine.durationMs() > 0L, "control: the first source is loaded")

            val failure: Throwable? = runCatching { load(engine, VideoSource.Asset("adv-b8-missing.mp4")) }.exceptionOrNull()
            assertIs<FileNotFoundException>(failure, "control: the second load failed while resolving")
            advanceBy(50)

            assertEquals(0L, engine.durationMs(), "the source loaded before the failed load is still loaded")
        } finally {
            engine.release()
            advanceBy(50)
        }
    }
}
