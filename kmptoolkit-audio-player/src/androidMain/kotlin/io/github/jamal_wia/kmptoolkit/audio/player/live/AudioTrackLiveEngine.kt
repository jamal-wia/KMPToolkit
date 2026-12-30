@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import android.os.Process
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

private const val BLOCK_DIVISOR: Int = 100 // blocks of 10 ms

/** How much of its volume the output keeps while another sound asks it to duck. */
private const val DUCKED_VOLUME: Float = 0.2f

/** One streaming output track in float. */
internal interface LiveTrack {
    fun play()

    /** Keeps what is queued; a blocked [write] returns early. */
    fun pause()

    /** Drops what is queued; only while paused. */
    fun flush()

    /** 0..1. */
    fun setVolume(volume: Float)

    /** Blocks until the samples are taken and returns how many, fewer when paused, negative on an error. */
    fun write(samples: FloatArray, offset: Int, size: Int): Int

    /** Frames played since the last flush, wrapping at 32 bits. */
    val playbackHeadFrames: Int

    /** The route as far as the platform says, or null. */
    val route: AudioOutputKind?

    fun setRoutingListener(listener: (() -> Unit)?)

    fun release()
}

internal fun interface LiveTrackFactory {
    /** Null when the platform cannot build a track in [format]. */
    fun create(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveTrack?
}

/** Runs a render step on a thread of its own until it answers false. */
internal fun interface RenderLoops {
    fun start(step: () -> Boolean): RenderLoop
}

internal fun interface RenderLoop {
    /**
     * Waits until the loop has ended, also when the caller is interrupted: the track is released right after. The
     * interrupt flag is kept. False when called from the loop's own thread, which cannot wait for itself.
     */
    fun join(): Boolean
}

internal object ThreadRenderLoops : RenderLoops {
    override fun start(step: () -> Boolean): RenderLoop {
        val thread = Thread(
            {
                // Scheduled late, the small track buffer underruns.
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                while (step()) {
                    // The step does the work.
                }
            },
            "kmptoolkit-live-output",
        )
        thread.start()
        return RenderLoop {
            val own: Boolean = Thread.currentThread() === thread
            if (!own) thread.joinThroughInterrupts()
            !own
        }
    }

    private fun Thread.joinThroughInterrupts() {
        var interrupted = false
        while (true) {
            try {
                join()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/** What the platform says about the audio focus of a request. */
internal enum class FocusChange {
    /** Taken for a while, as by a phone call; [REGAINED] follows. */
    LOST,

    /** Taken for good; nothing follows. */
    LOST_FOR_GOOD,

    /** Another sound plays over this one for a moment and asks it to be quieter; [REGAINED] follows. */
    DUCK,

    REGAINED,
}

internal fun interface LiveFocus {
    /**
     * Null when the platform refuses. [listener] is called on a platform thread until the request is closed. With
     * [OtherAppsAudio.MIX] nothing is asked of the platform and nothing is told.
     */
    fun request(usage: LivePlaybackUsage, focus: OtherAppsAudio?, listener: (FocusChange) -> Unit): AutoCloseable?
}

/**
 * Live playback over `AudioTrack`. Calls come from one caller at a time; a render loop pulls while started. With
 * [LivePlaybackUsage.VOICE_COMMUNICATION] it holds the communication mode (and its wish for a built-in output, which
 * yields to a recording's) while started, and only then: an idle hold
 * would keep the volume keys on the call volume and the routing of other apps changed, and Android 12 takes back the
 * mode of an app that plays nothing.
 *
 * It holds the audio focus while started. A loss pauses the output and is reported as an interruption; nothing starts
 * again by itself, the end of a passing loss is only reported. A [pause] during an interruption keeps the focus
 * request, so that the end is still heard: it stays registered until the end arrives, a later [pause] or [close].
 *
 * The render thread is never waited for under the engine's lock, so a [LiveRenderSource] may call [pause] or [close]
 * from that thread's callbacks.
 */
internal class AudioTrackLiveEngine(
    private val tracks: LiveTrackFactory,
    private val loops: RenderLoops,
    private val communicationMode: (BuiltInOutput) -> AutoCloseable,
    private val hasEarpiece: () -> Boolean,
    private val audioFocus: LiveFocus,
) : LiveOutputEngine {

    private val output: MutableStateFlow<Output?> = MutableStateFlow(null)
    private var source: LiveRenderSource? = null

    // Focus changes arrive on a platform thread; this orders them with the caller. The three fields below, and the
    // loop of an [Output], are its. Nothing waits for the render thread while holding it: that thread may want it.
    private val lock: StateMachineLock = StateMachineLock()
    private var focus: AutoCloseable? = null
    private var listening: Any? = null // identifies the request whose changes still count
    private var interrupted: Boolean = false
    private var asked: OtherAppsAudio? = null
    private var builtInOutput: BuiltInOutput = BuiltInOutput.LOUDSPEAKER

    override fun setOtherApps(otherApps: OtherAppsAudio?): LiveResult<Unit> {
        lock.exclusive { asked = otherApps }
        return LiveResult.Success(Unit)
    }

    override fun setBuiltInOutput(output: BuiltInOutput): LiveResult<Unit> {
        lock.exclusive { builtInOutput = output }
        return LiveResult.Success(Unit)
    }

    /** Media is never heard at the ear: only a call is. */
    private fun outputRefusal(usage: LivePlaybackUsage): LivePlaybackError? {
        val output: BuiltInOutput = lock.exclusive { builtInOutput }
        if (output != BuiltInOutput.EARPIECE) return null
        val code: UnsupportedCode = when {
            usage == LivePlaybackUsage.MEDIA -> UnsupportedCode.COMBINATION_NOT_OFFERED
            !hasEarpiece() -> UnsupportedCode.HARDWARE_ABSENT
            else -> return null
        }
        return LivePlaybackError.UnsupportedOutput(output, Unsupported(code))
    }

    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> {
        close()
        outputRefusal(usage)?.let { return LiveResult.Failure(it) }
        val track: LiveTrack = tracks.create(format, usage, volume)
            ?: return LiveResult.Failure(LivePlaybackError.UnsupportedFormat(format, Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)))
        val opened = Output(track, format, usage, volume)
        output.value = opened
        track.setRoutingListener {
            // A report already posted to the platform thread may run after close.
            if (output.value === opened) track.route?.let { source?.onRouteChanged(it) }
        }
        return LiveResult.Success(Unit)
    }

    override fun setRenderSource(source: LiveRenderSource) {
        this.source = source
    }

    override fun start(): LiveResult<Unit> = lock.exclusive {
        val opened: Output = output.value ?: return@exclusive closed()
        if (focus == null || interrupted) {
            val granted: AutoCloseable = requestFocus(opened.usage)
                ?: return@exclusive LiveResult.Failure(
                    LivePlaybackError.SessionRefused(domain = "android.audio_focus", code = null),
                )
            focus?.close()
            focus = granted
            interrupted = false
        }
        opened.run()
        LiveResult.Success(Unit)
    }

    override fun pause(): LiveResult<Unit> {
        var opened: Output? = null
        var retired: RenderLoop? = null
        lock.exclusive {
            val current: Output = output.value ?: return@exclusive
            opened = current
            retired = current.halt()
            current.releaseMode()
            // While interrupted the request stays, or the end of the interruption would never be heard of.
            if (!interrupted) abandonFocus()
        }
        val halted: Output = opened ?: return closed()
        halted.await(retired)
        return LiveResult.Success(Unit)
    }

    override fun flush() {
        var opened: Output? = null
        var retired: RenderLoop? = null
        var wasRunning = false
        lock.exclusive {
            val current: Output = output.value ?: return@exclusive
            opened = current
            wasRunning = current.running
            retired = current.halt()
        }
        val halted: Output = opened ?: return
        halted.await(retired)
        lock.exclusive {
            if (output.value !== halted) return@exclusive
            halted.drop()
            // A focus lost while the loop was being waited for keeps the output paused.
            if (wasRunning && focus != null && !interrupted) halted.run()
        }
    }

    override suspend fun drain() {
        val opened: Output = output.value ?: return
        val target: Int = opened.rendered.value
        // Wrap-safe: the difference of two 32 bit positions. A failed output never plays the rest.
        while (output.value === opened && !opened.failed.value && target - opened.track.playbackHeadFrames > 0) {
            delay(10.milliseconds)
        }
    }

    override fun close() {
        var closing: Output? = null
        var retired: RenderLoop? = null
        lock.exclusive {
            abandonFocus()
            closing = output.getAndUpdate { null }
            retired = closing?.halt()
            closing?.releaseMode()
        }
        val closed: Output = closing ?: return
        closed.await(retired)
        closed.release()
    }

    private fun requestFocus(usage: LivePlaybackUsage): AutoCloseable? {
        val token = Any()
        val previous: Any? = listening
        listening = token
        val granted: AutoCloseable? = audioFocus.request(usage, asked) { onFocus(token, it) }
        if (granted == null) listening = previous
        return granted
    }

    private fun abandonFocus() {
        output.value?.restoreVolume()
        listening = null
        interrupted = false
        focus?.close()
        focus = null
    }

    private fun onFocus(token: Any, change: FocusChange) {
        var halted: Output? = null
        var retired: RenderLoop? = null
        // The source is told outside the lock, so that it may take locks of its own.
        val report: Report? = lock.exclusive {
            val opened: Output? = output.value
            if (opened == null || listening !== token) return@exclusive null
            val wasInterrupted: Boolean = interrupted
            when (change) {
                FocusChange.LOST -> {
                    interrupted = true
                    halted = opened
                    retired = opened.halt()
                    opened.releaseMode()
                }
                FocusChange.LOST_FOR_GOOD -> {
                    halted = opened
                    retired = opened.halt()
                    opened.releaseMode()
                    abandonFocus()
                }
                FocusChange.DUCK -> {
                    opened.duck()
                    return@exclusive null
                }
                FocusChange.REGAINED -> {
                    opened.restoreVolume()
                    interrupted = false
                }
            }
            when {
                change != FocusChange.REGAINED && !wasInterrupted -> Report.INTERRUPTED
                change == FocusChange.REGAINED && wasInterrupted -> Report.ENDED
                else -> null
            }
        }
        // Nothing is pulled after the interruption has been reported.
        halted?.await(retired)
        when (report) {
            Report.INTERRUPTED -> source?.onInterrupted()
            Report.ENDED -> source?.onInterruptionEnded(shouldResume = true)
            null -> Unit
        }
    }

    private enum class Report { INTERRUPTED, ENDED }

    private fun closed(): LiveResult<Unit> = LiveResult.Failure(LivePlaybackError.OutputUnavailable(platformCode = null))

    private inner class Output(
        val track: LiveTrack,
        format: LiveAudioFormat,
        val usage: LivePlaybackUsage,
        private val volume: Float,
    ) {
        val failed: MutableStateFlow<Boolean> = MutableStateFlow(false)

        private val channels: Int = format.channelCount
        private val blockFrames: Int = maxOf(1, format.sampleRate / BLOCK_DIVISOR)
        private val block: FloatArray = FloatArray(blockFrames * channels)

        // Owned by the loop while it runs, by whoever waited for its end afterwards. A block cut short by a pause is
        // finished by the next loop, so that nothing taken from the queue is lost.
        private var pendingOffset: Int = 0
        private var pendingSize: Int = 0

        /** Frames pulled from the source since the last flush, as the 32 bit position the track counts in. */
        val rendered: MutableStateFlow<Int> = MutableStateFlow(0)

        private var mode: AutoCloseable? = null // under the lock
        private var ducked: Boolean = false // under the lock
        private var loop: RenderLoop? = null
        private var ending: RenderLoop? = null // told to stop and not yet known to have ended
        private var halting: MutableStateFlow<Boolean> = MutableStateFlow(false) // replaced by every run

        val running: Boolean get() = loop != null

        fun run() {
            if (loop != null) return
            if (mode == null && usage == LivePlaybackUsage.VOICE_COMMUNICATION) mode = communicationMode(builtInOutput)
            val stopping = MutableStateFlow(false)
            var predecessor: RenderLoop? = ending
            halting = stopping
            track.play()
            loop = loops.start {
                // Two loops never share the block: the new one first sees the old one out, on its own thread.
                predecessor?.join()
                predecessor = null
                step(stopping)
            }
        }

        /** Under the lock: tells the loop to stop and returns what [await] has to wait for, once unlocked. */
        fun halt(): RenderLoop? {
            val current: RenderLoop = loop ?: return ending
            loop = null
            ending = current
            halting.value = true
            // Unblocks a write in progress.
            track.pause()
            return current
        }

        /** Never under the lock. */
        fun await(retired: RenderLoop?) {
            if (retired == null || !retired.join()) return
            lock.exclusive { if (ending === retired) ending = null }
        }

        /** Under the lock, with the loop ended: drops what was pulled and not played. */
        fun drop() {
            track.pause()
            track.flush()
            pendingSize = 0
            rendered.value = 0
        }

        /** Under the lock. */
        fun duck() {
            ducked = true
            track.setVolume(volume * DUCKED_VOLUME)
        }

        /** Under the lock. */
        fun restoreVolume() {
            if (!ducked) return
            ducked = false
            track.setVolume(volume)
        }

        /** Under the lock: gives the communication mode back until the next [run]. */
        fun releaseMode() {
            mode?.close()
            mode = null
        }

        fun release() {
            track.setRoutingListener(null)
            track.release()
        }

        private fun step(stopping: MutableStateFlow<Boolean>): Boolean {
            if (stopping.value) return false
            if (pendingSize == 0) {
                val from: LiveRenderSource = source ?: return false
                from.render(block, 0, blockFrames)
                pendingOffset = 0
                pendingSize = block.size
                rendered.update { it + blockFrames }
            }
            val written: Int = track.write(block, pendingOffset, pendingSize)
            if (written < 0) {
                failed.value = true
                if (!stopping.value) source?.onFailed(LivePlaybackError.OutputUnavailable(written))
                return false
            }
            pendingOffset += written
            pendingSize -= written
            return true
        }
    }
}
