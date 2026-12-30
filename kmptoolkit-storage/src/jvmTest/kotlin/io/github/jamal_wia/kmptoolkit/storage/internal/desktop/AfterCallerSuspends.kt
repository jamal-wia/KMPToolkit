package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * This dispatcher, handing each task over only through [loop], the event loop of the calling thread. A caller of
 * `withContext` on it has therefore suspended before the block can run: an `Unconfined` caller then resumes inline on
 * the thread that ran the block, on every run. Without this a quick block can finish before the caller suspends, and the
 * caller goes on where it was.
 */
internal fun CoroutineDispatcher.afterCallerSuspends(loop: CoroutineScope): CoroutineDispatcher {
    val target: CoroutineDispatcher = this
    return object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            loop.launch { target.dispatch(context, block) }
        }
    }
}
