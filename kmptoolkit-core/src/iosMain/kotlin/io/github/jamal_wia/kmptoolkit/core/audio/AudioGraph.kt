@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_attach
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_connect
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_detach
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_install_tap
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_pause
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_play
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_remove_tap
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_schedule
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_set_ducking
import io.github.jamal_wia.kmptoolkit.core.audio.objc.kmpt_stop
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioInputNode
import platform.AVFAudio.AVAudioNode
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPlayerNode
import platform.AVFAudio.AVAudioPlayerNodeCompletionCallbackType
import platform.AVFAudio.AVAudioTime

/**
 * The mutations of an `AVAudioEngine` graph, with the `NSException` the system raises for an invalid one
 * turned into an [AudioEngineException] instead of ending the process. Every module of the suite goes
 * through it.
 */
@ToolkitInternalApi
public object AudioGraph {

    public fun attach(engine: AVAudioEngine, node: AVAudioNode) {
        check("attach a node", kmpt_attach(engine, node))
    }

    public fun detach(engine: AVAudioEngine, node: AVAudioNode) {
        check("detach a node", kmpt_detach(engine, node))
    }

    public fun connect(engine: AVAudioEngine, from: AVAudioNode, to: AVAudioNode, format: AVAudioFormat?) {
        check("connect two nodes", kmpt_connect(engine, from, to, format))
    }

    /** [block] runs on the system's tap thread and must not throw. */
    public fun installTap(
        node: AVAudioNode,
        bufferSize: UInt,
        format: AVAudioFormat?,
        block: (AVAudioPCMBuffer?, AVAudioTime?) -> Unit,
    ) {
        check("install a tap", kmpt_install_tap(node, 0u, bufferSize, format, block))
    }

    public fun removeTap(node: AVAudioNode) {
        check("remove a tap", kmpt_remove_tap(node, 0u))
    }

    public fun play(player: AVAudioPlayerNode) {
        check("play a player node", kmpt_play(player))
    }

    public fun pause(player: AVAudioPlayerNode) {
        check("pause a player node", kmpt_pause(player))
    }

    public fun stop(player: AVAudioPlayerNode) {
        check("stop a player node", kmpt_stop(player))
    }

    /** [onDone] runs on a thread of the system and must not throw. */
    public fun schedule(
        player: AVAudioPlayerNode,
        buffer: AVAudioPCMBuffer,
        type: AVAudioPlayerNodeCompletionCallbackType,
        onDone: () -> Unit,
    ) {
        check("schedule a buffer", kmpt_schedule(player, buffer, type) { _ -> onDone() })
    }

    /** How much voice processing lowers other audio. Nothing before iOS 17. */
    public fun setVoiceProcessingDucking(node: AVAudioInputNode, strong: Boolean) {
        kmpt_set_ducking(node, strong)
    }

    internal fun check(verb: String, raised: String?) {
        if (raised != null) throw AudioEngineException("AVAudioEngine could not $verb: $raised")
    }
}
