package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.Manifest
import android.app.Activity
import android.app.Application
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class LeakProbeActivity : Activity()

/**
 * A recorder or device list made from a screen and kept across its destruction (a view model surviving a configuration
 * change) must not hold the screen. What they hold is walked field by field, so the verdict does not depend on when a
 * collector runs.
 */
@RunWith(RobolectricTestRunner::class)
// API 28: from 29 the record asks the audio service for its configuration, which Robolectric does not implement.
@Config(sdk = [28])
class ActivityContextLeakTest {

    private val application: Application = RuntimeEnvironment.getApplication()

    @Test
    fun `a prepared recorder and the device list do not hold the screen they were made from`() = runTest {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val controller = Robolectric.buildActivity(LeakProbeActivity::class.java).setup()
        val activity: Activity = controller.get()
        val recorder: AudioRecorder = createAudioRecorder(activity, StandardTestDispatcher(testScheduler))
        val inputs: AudioInputs = createAudioInputs(activity)
        val request = RecordingRequest(RecordingOutputs(files = listOf(WavOutput())), monitoring = null)
        assertIs<RecorderResult.Success<PreparedRecording>>(recorder.prepare(request))

        controller.pause().stop().destroy()
        // The walk does find a screen that is held, through a field and a list.
        assertNotNull(pathTo(activity, listOf(Pair(recorder, activity)), "held"))

        assertNull(pathTo(activity, recorder, "recorder"))
        assertNull(pathTo(activity, inputs, "inputs"))
        recorder.release()
        inputs.release()
    }

    /** The field path from [root] to [target], or null when there is none. */
    private fun pathTo(target: Any, root: Any, name: String): String? {
        val seen = IdentityHashMap<Any, Unit>()
        val queue = ArrayDeque<Pair<Any, String>>()
        fun visit(value: Any?, path: String) {
            if (value == null || value is Application || value is Class<*> || value is ClassLoader) return
            if (seen.put(value, Unit) == null) queue.add(value to path)
        }
        visit(root, name)
        while (queue.isNotEmpty()) {
            val (value, path) = queue.removeFirst()
            if (value === target) return path
            when (value) {
                is Array<*> -> value.forEach { visit(it, "$path[]") }
                is Collection<*> -> value.forEach { visit(it, "$path[]") }
                is Map<*, *> -> value.forEach { (key, held) ->
                    visit(key, "$path.key")
                    visit(held, "$path.value")
                }
            }
            var type: Class<*>? = value.javaClass
            while (type != null) {
                for (field: Field in type.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    // A field of the JDK\x27s own closed modules cannot be read; its collections are walked above.
                    if (runCatching { field.isAccessible = true }.isSuccess) visit(field.get(value), "$path.${field.name}")
                }
                type = type.superclass
            }
        }
        return null
    }
}
