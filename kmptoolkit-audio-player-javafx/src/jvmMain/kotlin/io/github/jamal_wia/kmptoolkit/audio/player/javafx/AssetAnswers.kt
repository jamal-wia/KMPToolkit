package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import java.net.URL
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * What the bridge's abandonable asset lookup was answered last, repeated to the video engine. The video engine asks
 * its class loader about the same name again, in a block that neither a cancel nor the load timeout can leave: a class
 * loader that stalls on that second question would hold the load, and a thread of `Dispatchers.IO`, until it returns.
 *
 * Only the latest answer is kept: loads of one engine never overlap, and each asset load records before it reaches the
 * video engine.
 */
internal class AssetAnswers {

    private class Answer(val name: String, val url: URL?)

    // A state flow, not @Volatile: written by the loading coroutine, read on the video engine's thread.
    private val latest: MutableStateFlow<Answer?> = MutableStateFlow(null)

    fun record(name: String, url: URL?) {
        latest.value = Answer(name, url)
    }

    /** [delegate], except that the recorded name is answered from the record and never asked of [delegate]. */
    fun over(delegate: ClassLoader): ClassLoader = object : ClassLoader(delegate) {
        override fun getResource(name: String): URL? {
            val answer: Answer? = latest.value
            return if (answer != null && answer.name == name) answer.url else delegate.getResource(name)
        }
    }
}
