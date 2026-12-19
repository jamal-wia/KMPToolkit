package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.os.Looper
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioEventThreadTest {

    @Test
    fun `device and routing callbacks are heard off the main looper on one shared thread`() {
        val looper: Looper = AudioEventThread.handler.looper

        assertNotSame(Looper.getMainLooper(), looper)
        assertSame(looper, AudioEventThread.handler.looper)
    }
}
