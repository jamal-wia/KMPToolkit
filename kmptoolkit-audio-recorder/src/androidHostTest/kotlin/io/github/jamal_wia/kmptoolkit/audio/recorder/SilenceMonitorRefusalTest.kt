package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.media.MediaRecorder
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * `RecordingSilenceMonitor` KDoc: a platform that refuses a call, a framework lacking the method
 * included, leaves a working recorder without silence detection. Any other `Error` is no refusal.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34], shadows = [StrictShadowMediaRecorder::class])
class SilenceMonitorRefusalTest {

    @BeforeTest
    fun setUp() = StrictRecorderWorld.reset()

    @AfterTest
    fun tearDown() = StrictRecorderWorld.failures.clear()

    @Suppress("DEPRECATION")
    private fun monitor(reports: MutableList<Boolean>): RecordingSilenceMonitor =
        RecordingSilenceMonitor(MediaRecorder()) { silenced: Boolean -> reports += silenced }

    @Test
    fun `reading the current configuration is best effort for a refusal and for a missing method`() {
        val reports: MutableList<Boolean> = mutableListOf()
        val monitor: RecordingSilenceMonitor = monitor(reports)
        // Control: the injected failure really reaches the call, since a foreign Error comes through.
        StrictRecorderWorld.failures["getActiveRecordingConfiguration"] = AssertionError("reached")
        assertFailsWith<AssertionError> { monitor.checkNow() }

        for (refusal: Throwable in listOf(IllegalStateException("refused"), NoSuchMethodError("missing"))) {
            StrictRecorderWorld.failures["getActiveRecordingConfiguration"] = refusal
            monitor.checkNow()
        }

        assertTrue(reports.isEmpty(), "a refused read reports nothing, got $reports")
    }
}
