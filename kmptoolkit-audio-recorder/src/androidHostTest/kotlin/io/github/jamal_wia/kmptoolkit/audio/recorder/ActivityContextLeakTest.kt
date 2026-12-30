@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.Manifest
import android.app.Activity
import android.app.Application
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEventThread
import java.lang.reflect.Field
import kotlin.test.assertEquals
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.atomic.AtomicReference
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.nio.channels.FileChannel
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
        // Objects that may hold something and could not be read: with any of them "no path" proves nothing.
        val closed: MutableList<String> = mutableListOf()
        val queue = ArrayDeque<Pair<Any, String>>()
        fun visit(value: Any?, path: String) {
            if (value == null || value is Application || value is Class<*> || value is ClassLoader) return
            // Holds characters or a number, nothing that could lead to a screen; a weak reference holds nothing.
            if (value is String || value is Number || value is Boolean || value is WeakReference<*>) return
            // A lock keeps only the thread that holds it, and the main looper and thread are the app's whatever the
            // library does.
            // The suite's one audio event thread is started once for the process and is made from no screen. Its looper and
            // queue are still walked: a message or a callback waiting there could hold one.
            if (value === AudioEventThread.handler.looper.thread) return
            // An open file is the platform's object, it is handed nothing of the app's.
            if (value is ReentrantLock || value is FileChannel) return
            if (value === application.mainLooper || value === application.mainLooper.thread) return
            if (seen.put(value, Unit) == null) queue.add(value to path)
        }
        visit(root, name)
        while (queue.isNotEmpty()) {
            val (value, path) = queue.removeFirst()
            if (value === target) return path
            // A thread and a thread local keep what they hold out of reach of the walk.
            // The coroutine library sets its thread local only while the coroutine runs on that thread.
            if (value is Thread || value is ThreadLocal<*> && !path.endsWith(".threadStateToRecover")) closed += "$path: ${value.javaClass.name}"
            when (value) {
                is AtomicReference<*> -> visit(value.get(), "$path.get()")
                is AtomicReferenceArray<*> -> repeat(value.length()) { visit(value.get(it), "$path[$it]") }
                is Array<*> -> value.forEach { visit(it, "$path[]") }
                is Collection<*> -> value.forEach { visit(it, "$path[]") }
                is Map<*, *> -> value.forEach { (key, held) ->
                    visit(key, "$path.key")
                    visit(held, "$path.value")
                }
            }
            var type: Class<*>? = value.javaClass
            val walked: Boolean = value is Collection<*> || value is Map<*, *> || value is AtomicReference<*> ||
                value is AtomicReferenceArray<*>
            // An enum constant's own name and number are all its base class has.
            while (type != null && type != Enum::class.java) {
                for (field: Field in type.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    if (runCatching { field.isAccessible = true }.isSuccess) {
                        visit(field.get(value), "$path.${field.name}")
                    } else if (!walked) {
                        // What a collection or an atomic reference holds is read above; anything else is not.
                        closed += "$path.${field.name}: ${value.javaClass.name}"
                    }
                }
                type = type.superclass
            }
        }
        assertEquals(emptyList(), closed, "not walked from $name")
        return null
    }
}
