package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.os.Handler
import android.os.HandlerThread

/**
 * The one thread of the library that hears device and routing changes. What answers them calls into the system (device
 * lists, the call mode, the communication device), which can take long, so it never runs on the main looper. One
 * thread for the whole process keeps the callbacks in order; it starts with the first observation and stays.
 */
internal object AudioEventThread {
    val handler: Handler by lazy {
        val thread = HandlerThread("kmptoolkit-audio-events")
        thread.start()
        Handler(thread.looper)
    }
}
