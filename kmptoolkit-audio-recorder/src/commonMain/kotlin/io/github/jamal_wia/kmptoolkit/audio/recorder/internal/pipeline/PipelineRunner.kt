package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.LevelReading
import io.github.jamal_wia.kmptoolkit.audio.recorder.LossCause
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartTrigger
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.LevelMeter
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.ProcessorRunner
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.framesOf
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the pipeline coroutine is told, in the order it happened. */
@OptIn(ToolkitInternalApi::class)
internal sealed interface PipelineMessage {
    class Audio(val block: FrameBlock) : PipelineMessage

    class Engine(val track: Int, val event: EngineEvent) : PipelineMessage

    /** The app started; [waitForSound] keeps buffering until the trigger fires. */
    class Start(val waitForSound: Boolean) : PipelineMessage

    class Pause(val token: Long) : PipelineMessage

    class Resume(val waitForSound: Boolean) : PipelineMessage

    /** The next platform gap is the interruption. */
    data object ExpectInterruptionGap : PipelineMessage

    class Interrupted(val reason: InterruptionReason) : PipelineMessage

    class InterruptionEnded(val resumed: Boolean) : PipelineMessage

    class SinkFailed(val output: OutputId, val error: OutputError) : PipelineMessage

    class PartCompleted(val output: OutputId, val file: RecordedFile) : PipelineMessage

    /** Free space ran out: the files are closed, everything else goes on. */
    data object StorageLow : PipelineMessage

    /** The last message: [keepTail] delivers the partial chunk, [done] gets what was recorded. */
    class Finish(val keepTail: Boolean, val done: (PipelineResult) -> Unit) : PipelineMessage
}

/** @param frames position reached, losses included. */
internal class PipelineResult(
    val frames: Long,
    val preRollFrames: Long,
    val lostFrames: Long,
    val files: List<RecordedFile>,
)

/** What the pipeline hands back to the recorder, on the pipeline coroutine. */
internal interface PipelineListener {
    fun onChunk(chunk: AudioChunk)
    fun onRecordingEvent(event: RecordingEvent)
    fun onLevel(reading: LevelReading)

    /** [frames] of audio recorded so far, pre-roll excluded. */
    fun onElapsed(frames: Long)

    fun onPaused(token: Long, frames: Long)
    fun onTriggerFired()
}

/**
 * The single coroutine of one recording: orders the audio and the events, re-chunks, positions, accounts for losses
 * and feeds every output. All its state is its own.
 */
@OptIn(ToolkitInternalApi::class)
internal class PipelineRunner(
    private val request: RecordingRequest,
    private val format: ActualFormat,
    private var input: ActualInput?,
    private val messages: Channel<PipelineMessage>,
    private val ingest: FrameIngest,
    sinks: List<Pair<OutputId, FileSink>>,
    private val listener: PipelineListener,
) {
    private enum class Phase { Idle, Buffering, Running, Paused }

    private val sampleRate: Int = request.format.sampleRate
    private val channelCount: Int = request.format.channelCount
    private val chunkFrames: Int =
        framesOf(request.format.chunkDuration, sampleRate).coerceAtLeast(1).toInt()
    private val preRollFrames: Long = framesOf(request.preRoll, sampleRate)

    private val trigger: SoundTrigger? = (request.trigger as? StartTrigger.OnSound)?.let { onSound ->
        SoundTrigger(
            thresholdDbfs = onSound.thresholdDbfs,
            holdFrames = framesOf(onSound.hold, sampleRate),
            windowFrames = framesOf(request.level.window, sampleRate).coerceAtLeast(1).toInt(),
        )
    }
    private val ring: PreRollRing = PreRollRing(sampleRate)

    private val openSinks: MutableList<Pair<OutputId, FileSink>> = sinks.toMutableList()
    private val failures: MutableMap<OutputId, OutputError> = mutableMapOf()
    private val closedFiles: MutableList<RecordedFile> = mutableListOf()
    private val assemblers: MutableMap<Int, ChunkAssembler> = mutableMapOf()
    private val processors: ProcessorRunner = ProcessorRunner(request.outputs.processors) { id, cause ->
        emit { position -> RecordingEvent.OutputFailed(request.id, position, id, OutputError.Processor(cause)) }
    }
    private val meter: LevelMeter = LevelMeter(
        settings = request.level,
        sampleRate = sampleRate,
        channelCount = channelCount,
        onReading = listener::onLevel,
        onSilence = { silent, position ->
            listener.onRecordingEvent(RecordingEvent.SilenceChanged(request.id, position, silent))
        },
    )

    private var phase: Phase = Phase.Idle
    private var lostFrames: Long = 0
    private var recordedPreRoll: Long = 0
    private var restartGap: Long = 0
    private var interruptionGap: Boolean = false

    private val position: Long get() = assemblers[0]?.position ?: 0L

    /**
     * Runs until [PipelineMessage.Finish]. If [scope] cannot run it (a dispatcher that was shut down), the
     * returned job completes without it and [result] stays empty.
     */
    fun start(scope: CoroutineScope, result: CompletableDeferred<PipelineResult>): Job {
        val job: Job = scope.launch {
            for (message in messages) {
                if (message is PipelineMessage.Finish) {
                    val finished: PipelineResult = withContext(NonCancellable) { finish(message.keepTail) }
                    message.done(finished)
                    result.complete(finished)
                    break
                }
                handle(message)
            }
        }
        job.invokeOnCompletion {
            result.complete(PipelineResult(position, recordedPreRoll, lostFrames, closedFiles.toList()))
        }
        return job
    }

    private suspend fun handle(message: PipelineMessage) {
        when (message) {
            is PipelineMessage.Audio -> {
                ingest.taken()
                onBlock(message.block)
            }

            is PipelineMessage.Engine -> onEngineEvent(message.track, message.event)
            is PipelineMessage.Start -> if (message.waitForSound) {
                phase = Phase.Buffering
            } else {
                record()
            }

            is PipelineMessage.Pause -> {
                phase = Phase.Paused
                trigger?.reset()
                ring.clear()
                listener.onPaused(message.token, elapsedFrames())
            }

            is PipelineMessage.Resume -> phase = if (message.waitForSound) Phase.Buffering else Phase.Running
            PipelineMessage.ExpectInterruptionGap -> interruptionGap = true
            is PipelineMessage.Interrupted ->
                emit { RecordingEvent.Interrupted(request.id, it, message.reason) }

            is PipelineMessage.InterruptionEnded ->
                emit { RecordingEvent.InterruptionEnded(request.id, it, message.resumed) }

            is PipelineMessage.SinkFailed -> fail(message.output, message.error)
            is PipelineMessage.PartCompleted ->
                emit { RecordingEvent.PartCompleted(request.id, it, message.output, message.file) }

            PipelineMessage.StorageLow -> {
                for ((id, sink) in openSinks.toList()) {
                    openSinks.removeAll { it.first == id }
                    closedFiles += sink.finish().map { it.failedWith(OutputError.StorageLow) }
                    emit { RecordingEvent.OutputFailed(request.id, it, id, OutputError.StorageLow) }
                }
            }

            is PipelineMessage.Finish -> Unit
        }
    }

    private fun onEngineEvent(track: Int, event: EngineEvent) {
        when (event) {
            EngineEvent.FirstAudio -> emit { RecordingEvent.InputStarted(request.id, it, input, format) }
            is EngineEvent.InputChanged -> {
                input = event.input
                emit { RecordingEvent.InputChanged(request.id, it, event.input) }
            }

            is EngineEvent.Silenced -> emit { RecordingEvent.InputSilenced(request.id, it, event.silenced) }
            is EngineEvent.ProcessingChanged ->
                emit { RecordingEvent.ProcessingChanged(request.id, it, event.applied) }

            is EngineEvent.Interrupted -> emit { RecordingEvent.Interrupted(request.id, it, event.reason) }
            EngineEvent.DeviceLost -> if (request.deviceLoss == DeviceLossPolicy.Stop) {
                emit { RecordingEvent.Interrupted(request.id, it, InterruptionReason.InputDeviceLost) }
            }

            is EngineEvent.Died -> emit {
                RecordingEvent.Interrupted(request.id, it, InterruptionReason.EngineDied(event.platformCode))
            }

            is EngineEvent.Restarted -> if (phase == Phase.Running) restartGap += event.gapFrames
            // The recorder decides whether the recording resumed and says so itself.
            is EngineEvent.InterruptionEnded -> Unit
        }
    }

    private fun onBlock(block: FrameBlock) {
        when (phase) {
            Phase.Idle -> ring.add(block, preRollFrames)
            Phase.Buffering -> buffer(block)
            Phase.Running -> process(block)
            Phase.Paused -> Unit
        }
    }

    /** Waiting for sound: keeps the pre-roll and the sound that may fire the trigger. */
    private fun buffer(block: FrameBlock) {
        ring.add(block, Long.MAX_VALUE)
        val detector: SoundTrigger = trigger ?: return
        if (block.track != 0) return
        val consumed: Int = detector.feed(block.samples, block.channelCount)
        if (consumed == SoundTrigger.NOT_FIRED) {
            ring.trimAll(preRollFrames + detector.retainFrames)
            return
        }
        ring.trimAll(preRollFrames + detector.retainFrames + (block.frameCount - consumed))
        emit { RecordingEvent.TriggerFired(request.id, it) }
        listener.onTriggerFired()
        record()
    }

    /** The buffered audio becomes the start of the recording. */
    private fun record() {
        phase = Phase.Running
        val buffered: List<FrameBlock> = ring.drain()
        recordedPreRoll = buffered.filter { it.track == 0 }.sumOf { it.frameCount.toLong() }
        for (block in buffered) process(block)
    }

    private fun assembler(track: Int): ChunkAssembler = assemblers.getOrPut(track) {
        ChunkAssembler(chunkFrames, channelCount, sampleRate) { samples, start, dropped, time ->
            val chunk = AudioChunk(request.id, track, samples, channelCount, start, dropped, time)
            if (request.outputs.stream != null) listener.onChunk(chunk)
            processors.process(chunk)
        }
    }

    private fun process(block: FrameBlock) {
        val assembler: ChunkAssembler = assembler(block.track)
        if (block.ingestLostFrames > 0) lose(assembler, block.track, block.ingestLostFrames, LossCause.IngestOverflow)
        if (block.platformGapFrames > 0) {
            val cause: LossCause =
                if (interruptionGap) LossCause.Interruption else LossCause.PlatformOverrun
            lose(assembler, block.track, block.platformGapFrames, cause)
        }
        if (block.frameCount == 0) return
        interruptionGap = false
        if (restartGap > 0) {
            lose(assembler, block.track, restartGap, LossCause.EngineRestart)
            restartGap = 0
        }
        if (block.track == 0) meter.feed(block.samples, assembler.position)
        for ((_, sink) in openSinks) sink.write(block.track, block.samples)
        assembler.append(block.samples, block.captureTimeNanos)
        if (block.track == 0) listener.onElapsed(elapsedFrames())
    }

    private fun lose(assembler: ChunkAssembler, track: Int, frames: Long, cause: LossCause) {
        val at: Long = assembler.position
        assembler.gap(frames)
        lostFrames += frames
        if (track == 0) meter.reset()
        for ((_, sink) in openSinks) sink.writeSilence(track, frames)
        listener.onRecordingEvent(RecordingEvent.AudioLost(request.id, at, track, frames, cause))
    }

    private fun elapsedFrames(): Long = (position - recordedPreRoll).coerceAtLeast(0)

    private fun emit(event: (position: Long) -> RecordingEvent) {
        listener.onRecordingEvent(event(position))
    }

    private fun fail(id: OutputId, error: OutputError) {
        if (openSinks.none { it.first == id } || id in failures) return
        failures[id] = error
        emit { RecordingEvent.OutputFailed(request.id, it, id, error) }
    }

    private suspend fun finish(keepTail: Boolean): PipelineResult {
        val started: Boolean = phase == Phase.Running || phase == Phase.Paused
        ring.clear()
        // Loss that no later block could report still happened.
        if (started) {
            for ((track, frames) in ingest.takeLost()) {
                lose(assembler(track), track, frames, LossCause.IngestOverflow)
            }
        }
        if (keepTail) assemblers.values.forEach { it.flush() }
        for ((id, sink) in openSinks) {
            val error: OutputError? = failures[id]
            closedFiles += sink.finish().map { if (error == null) it else it.failedWith(error) }
        }
        openSinks.clear()
        if (keepTail) listener.onElapsed(elapsedFrames())
        return PipelineResult(position, recordedPreRoll, lostFrames, closedFiles.toList())
    }

    private fun RecordedFile.failedWith(error: OutputError): RecordedFile =
        RecordedFile(output, path, part, track, startFrame, frames, complete = false, error = this.error ?: error)
}
