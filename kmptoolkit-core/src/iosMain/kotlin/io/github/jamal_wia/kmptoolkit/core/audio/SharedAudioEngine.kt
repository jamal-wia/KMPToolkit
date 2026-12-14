@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import platform.AVFAudio.AVAudioEngine

/** What a client does with the engine; there is at most one [INPUT] client at a time. */
@ToolkitInternalApi
public enum class AudioEngineClientKind { INPUT, PLAYER, MONITOR }

/** A refusal or failure of the engine. */
@ToolkitInternalApi
public class AudioEngineException(
    message: String,
    public val errorDomain: String? = null,
    public val errorCode: Long? = null,
) : IllegalStateException(message)

/** A running or stopped `AVAudioEngine`, behind a seam. Used only on the engine queue. */
@ToolkitInternalApi
public interface AudioEngineInstance {
    /** The engine itself, for installing taps and attaching nodes; null for a fake. */
    public val engine: AVAudioEngine?

    public val isRunning: Boolean

    /** Turns voice processing of the input on or off; the engine is stopped when called. */
    public fun setVoiceProcessing(enabled: Boolean)

    /** Prepares and starts; throws [AudioEngineException] when the system refuses. */
    public fun start()

    public fun stop()

    /** Stops observing the engine. */
    public fun close()
}

/** Where the engine comes from and on which queue it is used. */
@ToolkitInternalApi
public interface AudioEnginePort {
    /** Runs [block] on the engine's serial queue and waits for it; runs it directly when already there. */
    public fun <T> onQueue(block: () -> T): T

    /**
     * A new engine. [onConfigurationChange] is called on the engine queue after the system has changed
     * the configuration (and stopped the engine).
     */
    public fun open(onConfigurationChange: () -> Unit): AudioEngineInstance
}

/** A user of the shared engine. Every method is called on the engine queue. */
@ToolkitInternalApi
public interface AudioEngineClient {
    public val kind: AudioEngineClientKind

    /** Whether the input needs voice processing (echo cancellation); read for [AudioEngineClientKind.INPUT] only. */
    public val voiceProcessing: Boolean get() = false

    /** Installs taps and attaches nodes. Throwing undoes the attach. */
    public fun onAttach(engine: AudioEngineInstance)

    /** Removes what [onAttach] added. */
    public fun onDetach(engine: AudioEngineInstance)

    /** The configuration changed; rebuild what depends on the formats. The engine is restarted afterwards. */
    public fun onConfigurationChange(engine: AudioEngineInstance)

    /** The engine could not be rebuilt or restarted; [AudioEngineLease.start] may be tried again. */
    public fun onEngineFailed(error: Throwable)
}

/** One attached client. */
@ToolkitInternalApi
public interface AudioEngineLease {
    /** Says that this client needs the engine running and starts it if it is not; throws when refused. */
    public fun start()

    /** Says that this client no longer needs it; the engine stops when no client does. */
    public fun stop()

    /** Detaches the client; the last release stops and drops the engine. Idempotent, never throws. */
    public fun release()
}

/**
 * The one `AVAudioEngine` the suite's iOS audio shares, so that playback is the echo reference of the
 * capture. It is created when the first client attaches and dropped when the last one leaves. It runs
 * while any attached client needs it. Voice processing follows the input client and is changed only
 * while the engine is stopped.
 */
@ToolkitInternalApi
public interface AudioEngineHost {
    /**
     * Attaches [client]. Throws [AudioEngineException] for a second input client, and whatever the engine
     * or the client throws, leaving nothing attached.
     */
    public fun attach(client: AudioEngineClient): AudioEngineLease
}

/** The process-wide host over a real `AVAudioEngine`. */
@ToolkitInternalApi
public val SharedAudioEngine: AudioEngineHost = newAudioEngineHost(PlatformAudioEnginePort)

/** A host over another [port], for tests. */
@ToolkitInternalApi
public fun newAudioEngineHost(port: AudioEnginePort): AudioEngineHost = DefaultAudioEngineHost(port)

/** All state is read and written on the port's serial queue only. */
internal class DefaultAudioEngineHost(private val port: AudioEnginePort) : AudioEngineHost {

    private val leases: MutableList<Lease> = mutableListOf()
    private var instance: AudioEngineInstance? = null
    private var voiceProcessing: Boolean = false

    override fun attach(client: AudioEngineClient): AudioEngineLease = port.onQueue {
        if (client.kind == AudioEngineClientKind.INPUT && leases.any { it.isInput }) {
            throw AudioEngineException("The shared audio engine already has an input client.")
        }
        val engine: AudioEngineInstance = instance ?: open()
        val wasRunning: Boolean = engine.isRunning
        val wantsVoiceProcessing: Boolean = client.kind == AudioEngineClientKind.INPUT && client.voiceProcessing
        try {
            if (wantsVoiceProcessing) changeVoiceProcessing(engine, true)
            client.onAttach(engine)
        } catch (failure: Throwable) {
            if (wantsVoiceProcessing && voiceProcessing) runCatching { changeVoiceProcessing(engine, false) }
            if (leases.isEmpty()) close() else if (wasRunning) restart()
            throw failure
        }
        val lease: Lease = Lease(client)
        leases.add(lease)
        if (wasRunning) restart()
        lease
    }

    private fun open(): AudioEngineInstance {
        var opened: AudioEngineInstance? = null
        val created: AudioEngineInstance = port.open { configurationChanged(opened) }
        opened = created
        instance = created
        return created
    }

    private fun close() {
        val engine: AudioEngineInstance = instance ?: return
        instance = null
        voiceProcessing = false
        runCatching { if (engine.isRunning) engine.stop() }
        runCatching { engine.close() }
    }

    private fun changeVoiceProcessing(engine: AudioEngineInstance, enabled: Boolean) {
        if (engine.isRunning) engine.stop()
        engine.setVoiceProcessing(enabled)
        voiceProcessing = enabled
    }

    /** Starts the engine if some client needs it and it is not running; tells those clients when refused. */
    private fun restart() {
        val engine: AudioEngineInstance = instance ?: return
        if (engine.isRunning || leases.none { it.wantsRunning }) return
        runCatching { engine.start() }.onFailure { failure: Throwable ->
            leases.filter { it.wantsRunning }.forEach { runCatching { it.client.onEngineFailed(failure) } }
        }
    }

    private fun configurationChanged(source: AudioEngineInstance?) {
        // A notification of an engine that has been dropped meanwhile.
        if (source == null || instance !== source) return
        leases.toList().forEach { lease: Lease ->
            // A callback may release leases, and the last release drops the engine.
            if (lease !in leases) return@forEach
            runCatching { lease.client.onConfigurationChange(source) }
                .onFailure { runCatching { lease.client.onEngineFailed(it) } }
        }
        if (instance === source) restart()
    }

    private inner class Lease(val client: AudioEngineClient) : AudioEngineLease {

        val isInput: Boolean = client.kind == AudioEngineClientKind.INPUT
        var wantsRunning: Boolean = false

        override fun start() {
            port.onQueue {
                if (this !in leases) throw AudioEngineException("The audio engine lease has been released.")
                val engine: AudioEngineInstance = checkNotNull(instance)
                if (!engine.isRunning) engine.start()
                wantsRunning = true
            }
        }

        override fun stop() {
            port.onQueue {
                if (this !in leases) return@onQueue
                wantsRunning = false
                val engine: AudioEngineInstance = checkNotNull(instance)
                if (leases.none { it.wantsRunning } && engine.isRunning) engine.stop()
            }
        }

        override fun release() {
            port.onQueue {
                if (!leases.remove(this)) return@onQueue
                val engine: AudioEngineInstance = instance ?: return@onQueue
                val wasRunning: Boolean = engine.isRunning
                runCatching { client.onDetach(engine) }
                if (leases.isEmpty()) {
                    close()
                    return@onQueue
                }
                if (isInput && voiceProcessing) runCatching { changeVoiceProcessing(engine, false) }
                if (leases.none { it.wantsRunning }) {
                    if (engine.isRunning) runCatching { engine.stop() }
                } else if (wasRunning) {
                    restart()
                }
            }
        }
    }
}
