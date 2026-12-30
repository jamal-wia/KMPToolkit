@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioMixerNode

/** No audio hardware is touched: the graph is never prepared or started. */
class AudioGraphTest {

    @Test
    fun `an exception the system raises comes back as an engine error`() {
        val engine = AVAudioEngine()
        val node = AVAudioMixerNode()
        AudioGraph.attach(engine, node)
        AudioGraph.installTap(node, 1024u, format = null) { _, _ -> }

        // A second tap on a bus raises NSInvalidArgumentException, which would end the process.
        val refused = assertFailsWith<AudioEngineException> {
            AudioGraph.installTap(node, 1024u, format = null) { _, _ -> }
        }

        assertTrue("install a tap" in refused.message.orEmpty(), refused.message)
        AudioGraph.removeTap(node)
        AudioGraph.detach(engine, node)
    }
}
