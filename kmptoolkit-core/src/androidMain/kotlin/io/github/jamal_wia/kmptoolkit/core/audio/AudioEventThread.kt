package io.github.jamal_wia.kmptoolkit.core.audio

import android.os.Handler
import android.os.HandlerThread
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * The one thread of the suite that hears device and routing changes. What answers them calls into the system (device
 * lists, the call mode, the communication device), which can take long, so it never runs on the main looper. One
 * thread for the whole process keeps the callbacks in order; it starts with the first observation and stays.
 */
@ToolkitInternalApi
public object AudioEventThread {
    public val handler: Handler by lazy {
        val thread = HandlerThread("kmptoolkit-audio-events")
        thread.start()
        Handler(thread.looper)
    }
}
