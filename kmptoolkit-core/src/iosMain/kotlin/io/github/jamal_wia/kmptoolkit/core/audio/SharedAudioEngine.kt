@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import platform.AVFAudio.AVAudioEngine

/**
 * What a client does with the engine. There is at most one [INPUT] client at a time, and at most one
 * [MIXER_TAP] client: a bus of a node carries one tap only.
 */
@ToolkitInternalApi
public enum class AudioEngineClientKind { INPUT, PLAYER, MONITOR, MIXER_TAP }

/** The error domain of the [AudioEngineException] that refuses a second input or mixer-tap client. */
@ToolkitInternalApi
public const val AUDIO_ENGINE_BUSY_DOMAIN: String = "kmptoolkit.busy"

/** A refusal or failure of the engine. */
@ToolkitInternalApi
public class AudioEngineException(
    message: String,
    public val errorDomain: String? = null,
    public val errorCode: Long? = null,
) : IllegalStateException(message)

/** The media services were reset: the engine is dead and the lease of the client told so no longer works. */
@ToolkitInternalApi
public class AudioEngineResetException : IllegalStateException(
    "The media services were reset; the audio engine is dead and the client has to attach again.",
)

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

    /**
     * Registers [onReset], called on the engine queue after the media services have been reset. Called
     * once, by the host; the registration lasts as long as the port.
     */
    public fun observeMediaServicesReset(onReset: () -> Unit)
}

/** A user of the shared engine. Every method is called on the engine queue. */
@ToolkitInternalApi
public interface AudioEngineClient {
    public val kind: AudioEngineClientKind

    /**
     * Whether this client needs voice processing (echo cancellation). Read once, at attach, for
     * [AudioEngineClientKind.INPUT] and [AudioEngineClientKind.PLAYER]; ignored for a monitor.
     */
    public val voiceProcessing: Boolean get() = false

    /**
     * Installs taps and attaches nodes. Throwing cancels the attach, and [onDetach] is then not called:
     * the client removes what it has added before it throws.
     */
    public fun onAttach(engine: AudioEngineInstance)

    /** Removes what [onAttach] added. */
    public fun onDetach(engine: AudioEngineInstance)

    /**
     * The system changed the configuration, or the host stopped the engine to switch voice processing:
     * rebuild what depends on the formats, and resume scheduling after the engine is started again, which
     * the host does afterwards when it was running and some client needs it.
     */
    public fun onConfigurationChange(engine: AudioEngineInstance)

    /**
     * The engine could not be rebuilt or restarted, and [AudioEngineLease.start] may be tried again. With
     * an [AudioEngineResetException] the engine is gone instead: the lease is dead, [onDetach] is not
     * called, and the client attaches again.
     */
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

    /**
     * Runs [block] on the engine queue if the lease is live and the engine is running there, and says
     * whether it did. A player node may only start on a running engine, and only the engine queue can
     * tell whether it is: the system, a voice-processing switch and an interruption stop it at any time.
     */
    public fun ifRunning(block: () -> Unit): Boolean
}

/**
 * The one `AVAudioEngine` the suite's iOS audio shares, so that playback is the echo reference of the
 * capture. It is created when the first client attaches and dropped when the last one leaves. It runs
 * while any attached client needs it.
 *
 * Voice processing is on while an input client is attached and it or a player client asks for it: a
 * player's request alone never opens the microphone. It is switched only with
 * the engine stopped, and after every switch each other client gets
 * [AudioEngineClient.onConfigurationChange] before the engine is started again.
 *
 * Every client holds its own [AudioSessionHold] for as long as its lease may run, and calls
 * [AudioEngineLease.stop] or [AudioEngineLease.release] before [AudioSessionHold.release]: deactivating
 * the session stops the audio objects still running on it.
 *
 * After a media-services reset the engine is dropped, each client is told once with an
 * [AudioEngineResetException], and the next [attach] creates a new engine.
 */
@ToolkitInternalApi
public interface AudioEngineHost {
    /**
     * Attaches [client]. Throws [AudioEngineException] for a second input or mixer-tap client (with
     * [AUDIO_ENGINE_BUSY_DOMAIN] as its domain), and whatever the engine or the client throws, leaving
     * nothing attached.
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

    init {
        port.observeMediaServicesReset { mediaServicesReset() }
    }

    override fun attach(client: AudioEngineClient): AudioEngineLease = port.onQueue {
        val single: Boolean =
            client.kind == AudioEngineClientKind.INPUT || client.kind == AudioEngineClientKind.MIXER_TAP
        if (single && leases.any { it.client.kind == client.kind }) {
            throw AudioEngineException(
                message = "The shared audio engine already has a ${client.kind} client.",
                errorDomain = AUDIO_ENGINE_BUSY_DOMAIN,
            )
        }
        val engine: AudioEngineInstance = instance ?: open()
        val wasRunning: Boolean = engine.isRunning
        val lease: Lease = Lease(client)
        val switching: Boolean = !voiceProcessing && wantsVoiceProcessing(leases + lease)
        try {
            if (switching) switchVoiceProcessing(engine, true)
            client.onAttach(engine)
        } catch (failure: Throwable) {
            if (switching) {
                if (voiceProcessing) { val _ = runCatching { switchVoiceProcessing(engine, false) } }
                // The engine was stopped for the switch, whether or not it took.
                tellConfigurationChanged(engine)
            }
            if (leases.isEmpty()) close() else if (wasRunning) restart()
            throw failure
        }
        leases.add(lease)
        if (switching) tellConfigurationChanged(engine, except = lease)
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
        val _ = runCatching { if (engine.isRunning) engine.stop() }
        val _ = runCatching { engine.close() }
    }

    // A player's request takes effect only next to an input: with none there is no echo to cancel, and
    // turning voice processing on would open the microphone for an app that only plays.
    private fun wantsVoiceProcessing(attached: List<Lease>): Boolean =
        attached.any { it.isInput } && attached.any { it.asksVoiceProcessing }

    private fun switchVoiceProcessing(engine: AudioEngineInstance, enabled: Boolean) {
        if (engine.isRunning) engine.stop()
        engine.setVoiceProcessing(enabled)
        voiceProcessing = enabled
    }

    /** Starts the engine if some client needs it and it is not running; tells those clients when refused. */
    private fun restart() {
        val engine: AudioEngineInstance = instance ?: return
        if (engine.isRunning || leases.none { it.wantsRunning }) return
        runCatching { engine.start() }.onFailure { failure: Throwable ->
            leases.filter { it.wantsRunning }.forEach { val _ = runCatching { it.client.onEngineFailed(failure) } }
        }
    }

    private fun configurationChanged(source: AudioEngineInstance?) {
        // A notification of an engine that has been dropped meanwhile.
        if (source == null || instance !== source) return
        tellConfigurationChanged(source)
        if (instance === source) restart()
    }

    private fun tellConfigurationChanged(engine: AudioEngineInstance, except: Lease? = null) {
        leases.toList().forEach { lease: Lease ->
            // A callback may release leases, and the last release drops the engine.
            if (lease === except || lease !in leases) return@forEach
            runCatching { lease.client.onConfigurationChange(engine) }
                .onFailure { val _ = runCatching { lease.client.onEngineFailed(it) } }
        }
    }

    private fun mediaServicesReset() {
        val engine: AudioEngineInstance = instance ?: return
        instance = null
        voiceProcessing = false
        // Emptied first: a client may attach again from its callback.
        val dead: List<Lease> = leases.toList()
        leases.clear()
        val _ = runCatching { engine.close() }
        dead.forEach { val _ = runCatching { it.client.onEngineFailed(AudioEngineResetException()) } }
    }

    private inner class Lease(val client: AudioEngineClient) : AudioEngineLease {

        val isInput: Boolean = client.kind == AudioEngineClientKind.INPUT
        val asksVoiceProcessing: Boolean = client.kind != AudioEngineClientKind.MONITOR && client.voiceProcessing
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

        override fun ifRunning(block: () -> Unit): Boolean = port.onQueue {
            val running: Boolean = this in leases && instance?.isRunning == true
            if (running) block()
            running
        }

        override fun release() {
            port.onQueue {
                if (!leases.remove(this)) return@onQueue
                val engine: AudioEngineInstance = instance ?: return@onQueue
                val wasRunning: Boolean = engine.isRunning
                val _ = runCatching { client.onDetach(engine) }
                if (leases.isEmpty()) {
                    close()
                    return@onQueue
                }
                if (voiceProcessing && !wantsVoiceProcessing(leases)) {
                    val _ = runCatching { switchVoiceProcessing(engine, false) }
                    tellConfigurationChanged(engine)
                    // A callback may have released the remaining leases.
                    if (instance !== engine) return@onQueue
                }
                if (leases.none { it.wantsRunning }) {
                    if (engine.isRunning) { val _ = runCatching { engine.stop() } }
                } else if (wasRunning) {
                    restart()
                }
            }
        }
    }
}
