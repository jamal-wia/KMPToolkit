@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_set_voice_processing
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_start
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineConfigurationChangeNotification
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.Foundation.NSError
import platform.Foundation.NSMutableDictionary
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSThread
import platform.Foundation.setValue
import platform.Foundation.valueForKey
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t
import platform.darwin.dispatch_sync

/** The real engine and its private serial queue. */
internal object PlatformAudioEnginePort : AudioEnginePort {

    private const val ON_QUEUE_KEY: String = "io.github.jamal_wia.kmptoolkit.audio.engine.queue"

    private val queue: dispatch_queue_t = dispatch_queue_create(ON_QUEUE_KEY, null)

    override fun <T> onQueue(block: () -> T): T {
        // dispatch_sync onto the queue the caller is already on would deadlock; a client may call its
        // lease from one of its own callbacks.
        if (NSThread.currentThread.threadDictionary.valueForKey(ON_QUEUE_KEY) != null) return block()
        // An exception cannot propagate through a dispatch block, so it is carried out as a value.
        var result: Result<T>? = null
        dispatch_sync(queue) { marked { result = runCatching(block) } }
        return checkNotNull(result).getOrThrow()
    }

    override fun open(onConfigurationChange: () -> Unit): AudioEngineInstance =
        PlatformAudioEngineInstance {
            // Never on the posting thread: the system forbids tearing the engine down from there.
            dispatch_async(queue) { marked { val _ = runCatching(onConfigurationChange) } }
        }

    override fun observeMediaServicesReset(onReset: () -> Unit) {
        // The observer is never removed: the host that registers it lives as long as the process.
        NSNotificationCenter.defaultCenter.addObserverForName(
            AVAudioSessionMediaServicesWereResetNotification,
            null,
            null,
        ) { _: NSNotification? -> dispatch_async(queue) { marked { val _ = runCatching(onReset) } } }
    }

    private inline fun marked(block: () -> Unit) {
        val values: NSMutableDictionary = NSThread.currentThread.threadDictionary
        val before: Any? = values.valueForKey(ON_QUEUE_KEY)
        values.setValue(true, forKey = ON_QUEUE_KEY)
        try {
            block()
        } finally {
            // A null value removes the key.
            values.setValue(before, forKey = ON_QUEUE_KEY)
        }
    }
}

private class PlatformAudioEngineInstance(onConfigurationChange: () -> Unit) : AudioEngineInstance {

    override val engine: AVAudioEngine = AVAudioEngine()

    private val observer: NSObjectProtocol = NSNotificationCenter.defaultCenter.addObserverForName(
        AVAudioEngineConfigurationChangeNotification,
        engine,
        null,
    ) { _: NSNotification? -> onConfigurationChange() }

    override val isRunning: Boolean get() = engine.running

    override fun setVoiceProcessing(enabled: Boolean) {
        refuse("switch voice processing", kmpt_set_voice_processing(engine.inputNode, enabled))
    }

    override fun start() {
        refuse("start", kmpt_start(engine))
    }

    override fun stop() {
        engine.stop()
    }

    override fun close() {
        NSNotificationCenter.defaultCenter.removeObserver(observer)
    }

    private fun refuse(verb: String, outcome: Any?) {
        when (outcome) {
            null -> Unit
            is NSError -> throw AudioEngineException(
                message = "AVAudioEngine could not $verb: ${outcome.localizedDescription}",
                errorDomain = outcome.domain,
                errorCode = outcome.code,
            )
            else -> AudioGraph.check(verb, outcome.toString())
        }
    }
}
