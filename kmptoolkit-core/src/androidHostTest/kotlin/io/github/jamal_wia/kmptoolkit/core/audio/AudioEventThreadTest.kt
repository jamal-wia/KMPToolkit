@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.os.Looper
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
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

    @Test
    fun `route changes are applied on neither the main looper nor the shared event thread`() {
        val looper: Looper = AudioRouteThread.handler.looper

        assertNotSame(Looper.getMainLooper(), looper)
        assertNotSame(AudioEventThread.handler.looper, looper)
    }
}
