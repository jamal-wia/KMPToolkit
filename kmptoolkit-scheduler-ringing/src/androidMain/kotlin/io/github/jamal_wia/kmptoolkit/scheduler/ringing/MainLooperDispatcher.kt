package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.os.Handler
import android.os.Looper
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/** The main thread as a dispatcher, so the module needs no `kotlinx-coroutines-android`. */
internal class MainLooperDispatcher : CoroutineDispatcher() {

    private val handler = Handler(Looper.getMainLooper())

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        handler.post(block)
    }
}
