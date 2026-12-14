@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

private const val BLOCK_DIVISOR: Int = 100 // blocks of 10 ms

/** One streaming output track in float. */
internal interface LiveTrack {
    fun play()

    /** Keeps what is queued; a blocked [write] returns early. */
    fun pause()

    /** Drops what is queued; only while paused. */
    fun flush()

    /** Blocks until the samples are taken and returns how many, fewer when paused, negative on an error. */
    fun write(samples: FloatArray, offset: Int, size: Int): Int

    /** Frames played since the last flush, wrapping at 32 bits. */
    val playbackHeadFrames: Int

    /** The route as far as the platform says, or null. */
    val route: LiveOutputRoute?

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
    /** Returns once the loop has ended. */
    fun join()
}

internal object ThreadRenderLoops : RenderLoops {
    override fun start(step: () -> Boolean): RenderLoop {
        val thread = Thread(
            {
                while (step()) {
                    // The step does the work.
                }
            },
            "kmptoolkit-live-output",
        )
        thread.start()
        return RenderLoop { if (Thread.currentThread() !== thread) thread.join() }
    }
}

/**
 * Live playback over `AudioTrack`. Calls come from one caller at a time; a render loop pulls while started. With
 * [LivePlaybackUsage.VoiceCommunication] it holds the communication mode while the output is open.
 */
internal class AudioTrackLiveEngine(
    private val tracks: LiveTrackFactory,
    private val loops: RenderLoops,
    private val communicationMode: () -> AutoCloseable,
) : LiveOutputEngine {

    private val output: MutableStateFlow<Output?> = MutableStateFlow(null)
    private var source: LiveRenderSource? = null

    override fun open(format: LiveAudioFormat, usage: LivePlaybackUsage, volume: Float): LiveResult<Unit> {
        close()
        val track: LiveTrack = tracks.create(format, usage, volume)
            ?: return LiveResult.Failure(LivePlaybackError.UnsupportedFormat(format, reason = null))
        var mode: AutoCloseable? = null
        if (usage == LivePlaybackUsage.VoiceCommunication) {
            var held = false
            try {
                mode = communicationMode()
                held = true
            } finally {
                if (!held) track.release()
            }
        }
        val opened = Output(track, mode, format)
        output.value = opened
        track.setRoutingListener { track.route?.let { source?.onRouteChanged(it) } }
        return LiveResult.Success(Unit)
    }

    override fun setRenderSource(source: LiveRenderSource) {
        this.source = source
    }

    override fun start(): LiveResult<Unit> = output.value?.let { it.run(); LiveResult.Success(Unit) } ?: closed()

    override fun pause(): LiveResult<Unit> = output.value?.let { it.halt(); LiveResult.Success(Unit) } ?: closed()

    override fun flush() {
        output.value?.flush()
    }

    override suspend fun drain() {
        val opened: Output = output.value ?: return
        val target: Int = opened.rendered.value
        // Wrap-safe: the difference of two 32 bit positions.
        while (output.value === opened && target - opened.track.playbackHeadFrames > 0) {
            delay(10.milliseconds)
        }
    }

    override fun close() {
        output.getAndUpdate { null }?.dispose()
    }

    private fun closed(): LiveResult<Unit> = LiveResult.Failure(LivePlaybackError.OutputUnavailable(platformCode = null))

    private inner class Output(
        val track: LiveTrack,
        private val mode: AutoCloseable?,
        format: LiveAudioFormat,
    ) {
        private val channels: Int = format.channelCount
        private val blockFrames: Int = maxOf(1, format.sampleRate / BLOCK_DIVISOR)
        private val block: FloatArray = FloatArray(blockFrames * channels)

        // Owned by the loop while it runs, by the caller after it was joined. A block cut short by a pause is finished
        // by the next loop, so that nothing taken from the queue is lost.
        private var pendingOffset: Int = 0
        private var pendingSize: Int = 0

        /** Frames pulled from the source since the last flush, as the 32 bit position the track counts in. */
        val rendered: MutableStateFlow<Int> = MutableStateFlow(0)

        private var loop: RenderLoop? = null
        private var halting: MutableStateFlow<Boolean> = MutableStateFlow(false) // replaced by every run

        fun run() {
            if (loop != null) return
            val stopping = MutableStateFlow(false)
            halting = stopping
            track.play()
            loop = loops.start { step(stopping) }
        }

        fun halt() {
            val running: RenderLoop = loop ?: return
            loop = null
            halting.value = true
            // Unblocks a write in progress.
            track.pause()
            running.join()
        }

        fun flush() {
            val wasRunning: Boolean = loop != null
            halt()
            track.pause()
            track.flush()
            pendingSize = 0
            rendered.value = 0
            if (wasRunning) run()
        }

        fun dispose() {
            halt()
            track.setRoutingListener(null)
            track.release()
            mode?.close()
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
                if (!stopping.value) source?.onFailed(LivePlaybackError.OutputUnavailable(written))
                return false
            }
            pendingOffset += written
            pendingSize -= written
            return true
        }
    }
}
