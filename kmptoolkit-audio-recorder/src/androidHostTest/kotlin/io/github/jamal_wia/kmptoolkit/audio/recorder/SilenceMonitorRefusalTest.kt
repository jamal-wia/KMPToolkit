package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Parcel
import android.os.Parcelable
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * `RecordingSilenceMonitor` KDoc: a platform that refuses a call, a framework lacking the method
 * included, leaves a working recorder without silence detection. Any other `Error` is no refusal.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34], shadows = [StrictShadowMediaRecorder::class, SilencedReadShadow::class])
class SilenceMonitorRefusalTest {

    @BeforeTest
    fun setUp() {
        StrictRecorderWorld.reset()
        SilencedReadWorld.failure = null
    }

    @AfterTest
    fun tearDown() {
        StrictRecorderWorld.failures.clear()
        SilencedReadWorld.failure = null
    }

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

    @Test
    fun `a configuration callback whose read is refused reports nothing, neither silenced nor released`() {
        val reports: MutableList<Boolean> = mutableListOf()
        val recorder = MediaRecorder()
        val monitor = RecordingSilenceMonitor(recorder) { silenced: Boolean -> reports += silenced }
        monitor.register()
        val callback: AudioManager.AudioRecordingCallback = StrictRecorderWorld.instances.last().audioCallbacks.single()
        val configs: MutableList<AudioRecordingConfiguration> = mutableListOf(silencedConfiguration())
        // Control: the injected failure really reaches the callback's read, since a foreign Error comes through.
        SilencedReadWorld.failure = AssertionError("reached")
        assertFailsWith<AssertionError> { callback.onRecordingConfigChanged(configs) }

        for (refusal: Throwable in listOf(IllegalStateException("refused"), NoSuchMethodError("missing"))) {
            SilencedReadWorld.failure = refusal
            callback.onRecordingConfigChanged(configs)
        }
        assertTrue(reports.isEmpty(), "a refused read reports nothing, got $reports")

        // The next readable change is delivered as before.
        SilencedReadWorld.failure = null
        callback.onRecordingConfigChanged(configs)
        callback.onRecordingConfigChanged(mutableListOf())
        assertEquals(listOf(true, false), reports.toList())
    }

    private fun silencedConfiguration(): AudioRecordingConfiguration {
        val creator: Parcelable.Creator<*> =
            AudioRecordingConfiguration::class.java.getField("CREATOR").get(null) as Parcelable.Creator<*>
        val parcel: Parcel = Parcel.obtain()
        return try {
            creator.createFromParcel(parcel) as AudioRecordingConfiguration
        } finally {
            parcel.recycle()
        }
    }
}

