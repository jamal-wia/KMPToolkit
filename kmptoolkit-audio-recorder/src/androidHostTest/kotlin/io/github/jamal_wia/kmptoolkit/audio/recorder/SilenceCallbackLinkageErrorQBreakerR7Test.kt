// r7-Q13: copy to kmptoolkit-audio-recorder/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/recorder/SilenceCallbackLinkageErrorQBreakerR7Test.kt (package ...audio.recorder) then:
// cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-recorder:testAndroidHostTest --tests 'io.github.jamal_wia.kmptoolkit.audio.recorder.SilenceCallbackLinkageErrorQBreakerR7Test' --rerun   (2 of 2 red: SDK 29 and 34)
package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Parcel
import android.os.Parcelable
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** What `AudioRecordingConfiguration.isClientSilenced` does: throws [failure] when set, otherwise answers `true`. */
internal object SilencedReadWorld {
    var failure: Throwable? = null
}

@Implements(AudioRecordingConfiguration::class)
class SilencedReadShadow {
    @Implementation(minSdk = 29)
    protected fun isClientSilenced(): Boolean {
        SilencedReadWorld.failure?.let { throw it }
        return true
    }
}

/**
 * `RecordingSilenceMonitor` KDoc: "Registration is best effort: a platform that refuses it leaves a recorder that works and
 * merely cannot tell it was silenced ... A framework that lacks one of these methods (a LinkageError) is such a refusal too."
 * `isClientSilenced` is read on two paths: `checkNow` and the platform's configuration callback. The platform runs the
 * callback on its own HandlerThread, where anything thrown ends the process.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34], shadows = [StrictShadowMediaRecorder::class, SilencedReadShadow::class])
class SilenceCallbackLinkageErrorQBreakerR7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val output: File = File.createTempFile("silence-callback-q-r7", ".m4a")

    @BeforeTest
    fun setUp() {
        StrictRecorderWorld.reset()
        SilencedReadWorld.failure = null
    }

    @AfterTest
    fun tearDown() {
        StrictRecorderWorld.failures.clear()
        SilencedReadWorld.failure = null
        output.delete()
    }

    /** A configuration object built the way the platform builds one, from a parcel (an empty one is enough). */
    private fun configuration(): AudioRecordingConfiguration {
        val creator: Parcelable.Creator<*> =
            AudioRecordingConfiguration::class.java.getField("CREATOR").get(null) as Parcelable.Creator<*>
        val parcel: Parcel = Parcel.obtain()
        return try {
            creator.createFromParcel(parcel) as AudioRecordingConfiguration
        } finally {
            parcel.recycle()
        }
    }

    private suspend fun registeredCallback(engine: MediaRecorderEngine, events: MutableList<EngineEvent>): AudioManager.AudioRecordingCallback {
        engine.prepare(output.absolutePath, AudioRecorderConfig(), null)
        engine.setEventListener { event: EngineEvent -> events += event }
        engine.start()
        return StrictRecorderWorld.instances.last().audioCallbacks.single()
    }

    private fun deliveryOutcome(failure: Throwable): Throwable? = runCatching {
        val engine = MediaRecorderEngine(context)
        val events: MutableList<EngineEvent> = mutableListOf()
        var thrown: Throwable? = null
        runTest {
            val callback: AudioManager.AudioRecordingCallback = registeredCallback(engine, events)
            val configs: MutableList<AudioRecordingConfiguration> = mutableListOf(configuration())
            // Control: the callback path really reads isClientSilenced and reports it.
            callback.onRecordingConfigChanged(configs)
            assertEquals(listOf<EngineEvent>(EngineEvent.InputSilenced(true)), events.toList(), "control: the callback is live")
            SilencedReadWorld.failure = failure
            thrown = runCatching { callback.onRecordingConfigChanged(configs) }.exceptionOrNull()
            SilencedReadWorld.failure = null
            engine.release()
        }
        thrown
    }.getOrThrow()

    @Test
    fun `a configuration callback on a framework lacking the silenced read throws nothing into the platform thread`() {
        val thrown: Throwable? = deliveryOutcome(NoSuchMethodError("AudioRecordingConfiguration.isClientSilenced"))
        assertNull(thrown, "the platform callback threw: $thrown")
    }
}
