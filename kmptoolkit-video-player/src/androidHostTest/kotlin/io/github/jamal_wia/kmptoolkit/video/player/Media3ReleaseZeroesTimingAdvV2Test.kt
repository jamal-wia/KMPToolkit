package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.newEngine
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.offLooper
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runSuspending
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper

/**
 * Unit V round 2: `release()` from a thread that is not the looper thread takes effect for the cached timing at once,
 * before the looper has run the posted reset. Sentence: "[durationMs], [positionMs] and [bufferedPositionMs] return `0`
 * when unknown" (nothing is loaded once `release()` has returned). The main looper is paused, so the reset really has
 * not run when the getters are read. Control: the same getters describe the loaded source just before.
 */
@RunWith(AndroidJUnit4::class)
class Media3ReleaseZeroesTimingAdvV2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Remote("https://example.test/x.mp4")

    @Test
    fun `timing reads zero as soon as release returns on another thread though the posted reset has not run`() {
        val engine: Media3VideoEngine = newEngine(context)
        runSuspending { engine.load(source) }.getOrThrow()
        val before: Long = offLooper { engine.durationMs() }
        assertNotEquals(0L, before, "control: the loaded source must have a cached duration")
        val after: List<Long> = offLooper {
            engine.release()
            listOf(engine.durationMs(), engine.positionMs(), engine.bufferedPositionMs())
        }
        assertEquals(listOf(0L, 0L, 0L), after, "the timing still described the released source")
        ShadowLooper.idleMainLooper()
        engine.dispose()
    }
}
