package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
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
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.MixGap
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.Mixed
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.TrackAligner
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.TrackMixer
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.LevelMeter
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.ProcessorRunner
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.framesOf
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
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

    data object MonitoringStopped : PipelineMessage

    /** The last message: [keepTail] delivers the partial chunk, [done] gets what was recorded. */
    class Finish(val keepTail: Boolean, val done: (PipelineResult) -> Unit) : PipelineMessage
}

/** The queue of one pipeline. A message taken off it by a resumption that was then cancelled is not lost. */
internal class PipelineInbox {
    // A cell: the channel may report the element from the thread that cancelled, not the one that reads.
    private val undelivered: MutableStateFlow<PipelineMessage?> = MutableStateFlow(null)

    val messages: Channel<PipelineMessage> =
        Channel(Channel.UNLIMITED, onUndeliveredElement = { undelivered.value = it })

    fun takeUndelivered(): PipelineMessage? = undelivered.getAndUpdate { null }
}

/** @param frames position reached, losses included. */
internal class PipelineResult(
    val frames: Long,
    val preRollFrames: Long,
    val lostFrames: Long,
    val files: List<RecordedFile>,
    /** Something the pipeline could not carry out; the recording is then not reported as a success. */
    val failure: Throwable? = null,
)

/** What the pipeline hands back to the recorder, on the pipeline coroutine. */
internal interface PipelineListener {
    fun onChunk(chunk: AudioChunk)
    fun onRecordingEvent(event: RecordingEvent)
    fun onLevel(reading: LevelReading)

    /** The level of the input while the recording waits for sound; nothing is recorded, so it has no position. */
    fun onWaitingLevel(normalized: Float)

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
    private val inbox: PipelineInbox,
    private val ingest: FrameIngest,
    sinks: List<Pair<OutputId, FileSink>>,
    private val listener: PipelineListener,
    /** Set for two sources recorded into one track. */
    private val mixer: TrackMixer? = null,
    /** Set for two sources recorded as separate tracks. */
    private val aligner: TrackAligner? = null,
) {
    /** The position on the common time line that is frame 0, once known. */
    private var origin: Long? = null

    /** Tracks already put at their place on the common time line, and the frames still to cut from each. */
    private val placedTracks: MutableSet<Int> = mutableSetOf()
    private val overlap: MutableMap<Int, Long> = mutableMapOf()
    /** Tracks whose next platform gap is the interruption, while mixing. */
    private val interruptedTracks: MutableSet<Int> = mutableSetOf()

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

    /** Sinks that threw on a write: no longer fed, still to be closed. */
    private val brokenSinks: MutableList<Pair<OutputId, FileSink>> = mutableListOf()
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

    private val waitingMeter: LevelMeter = LevelMeter(
        settings = request.level,
        sampleRate = sampleRate,
        channelCount = channelCount,
        onReading = { listener.onWaitingLevel(it.normalized) },
        onSilence = { _, _ -> },
    )

    private var failure: Throwable? = null
    private var finished: Boolean = false
    private var phase: Phase = Phase.Idle
    private var lostFrames: Long = 0
    private var recordedPreRoll: Long = 0
    private var restartGap: Long = 0
    private var interruptionGap: Boolean = false
    private var inCall: Boolean = false

    private val position: Long get() = assemblers[0]?.position ?: 0L

    /**
     * Runs until [PipelineMessage.Finish] and completes [result] with what was recorded.
     *
     * A worker that stops accepting work must not leave the files open. The coroutine is entered on the caller
     * ([CoroutineStart.UNDISPATCHED]); when a dispatch is refused, kotlinx.coroutines cancels the job being resumed
     * and moves it to its fallback dispatcher, so the reading starts again there, with the message that was on its
     * way kept by [PipelineInbox]. The end is written without dispatching at all.
     */
    fun start(scope: CoroutineScope, result: CompletableDeferred<PipelineResult>): Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (!result.isCompleted) {
                    try {
                        withContext(NonCancellable) { consume(result) }
                    } catch (@Suppress("SwallowedException") refused: CancellationException) {
                        // The dispatcher refused to resume: read on where the coroutine now runs.
                    }
                }
            } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
                failure = failure ?: thrown
                result.complete(snapshot())
            }
        }

    private suspend fun consume(result: CompletableDeferred<PipelineResult>) {
        while (true) {
            val message: PipelineMessage = inbox.takeUndelivered() ?: inbox.messages.receive()
            if (message is PipelineMessage.Finish) {
                withContext(NonCancellable + Dispatchers.Unconfined) {
                    val done: PipelineResult = finish(message.keepTail)
                    message.done(done)
                    result.complete(done)
                }
                return
            }
            try {
                handle(message)
            } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
                // The next message, the end above all, is still handled.
                failure = failure ?: thrown
            }
        }
    }

    private fun snapshot(): PipelineResult =
        PipelineResult(position, recordedPreRoll, lostFrames, closedFiles.toList(), failure)

    private suspend fun handle(message: PipelineMessage) {
        when (message) {
            is PipelineMessage.Audio -> {
                ingest.taken()
                when {
                    mixer != null -> mix(mixer, message.block)
                    aligner == null -> onBlock(message.block)
                    phase != Phase.Paused -> aligner.place(message.block)?.let(::onBlock)
                }
            }

            is PipelineMessage.Engine -> onEngineEvent(message.track, message.event)
            is PipelineMessage.Start -> if (message.waitForSound) {
                phase = Phase.Buffering
            } else {
                record()
            }

            is PipelineMessage.Pause -> {
                if (mixer != null) {
                    mixer.drain().forEach(::onMixed)
                    mixer.reset()
                }
                if (aligner != null) parkTracks(aligner)
                phase = Phase.Paused
                trigger?.reset()
                waitingMeter.reset()
                ring.clear()
                listener.onPaused(message.token, elapsedFrames())
            }

            is PipelineMessage.Resume -> phase = if (message.waitForSound) Phase.Buffering else Phase.Running
            PipelineMessage.ExpectInterruptionGap -> {
                interruptionGap = mixer == null
                if (mixer != null) interruptedTracks += listOf(0, 1)
            }
            is PipelineMessage.Interrupted ->
                emit { RecordingEvent.Interrupted(request.id, it, message.reason) }

            is PipelineMessage.InterruptionEnded ->
                emit { RecordingEvent.InterruptionEnded(request.id, it, message.resumed) }

            PipelineMessage.MonitoringStopped -> emit { RecordingEvent.MonitoringStopped(request.id, it) }
            is PipelineMessage.SinkFailed -> fail(message.output, message.error)
            is PipelineMessage.PartCompleted ->
                emit { RecordingEvent.PartCompleted(request.id, it, message.output, message.file) }

            PipelineMessage.StorageLow -> withContext(NonCancellable + Dispatchers.Unconfined) {
                for ((id, sink) in openSinks.toList()) {
                    openSinks.removeAll { it.first == id }
                    closedFiles += lastPartsFailed(finishSink(id, sink), OutputError.StorageLow)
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

            is EngineEvent.OutputChanged -> emit { RecordingEvent.OutputChanged(request.id, it, event.output) }
            is EngineEvent.Silenced -> emit { RecordingEvent.InputSilenced(request.id, it, event.silenced) }
            is EngineEvent.ProcessingChanged ->
                emit { RecordingEvent.ProcessingChanged(request.id, it, event.applied) }

            is EngineEvent.Interrupted -> if (!ignores(event.reason)) {
                emit { RecordingEvent.Interrupted(request.id, it, event.reason) }
            }
            // A pause before the start is no pause, so there is nothing to tell.
            EngineEvent.DeviceLost -> if (request.interruptions.inputLost == InterruptionAction.STOP ||
                request.interruptions.inputLost == InterruptionAction.PAUSE && phase != Phase.Idle
            ) {
                emit { RecordingEvent.Interrupted(request.id, it, InterruptionReason.InputDeviceLost) }
            }

            is EngineEvent.InPhoneCall -> inCall = event.active

            // Only before the start does it end the recording; later the pause for the loss has been told.
            is EngineEvent.InputGone -> if (phase == Phase.Idle) {
                emit { RecordingEvent.Interrupted(request.id, it, InterruptionReason.EngineDied(event.platformCode)) }
            }

            is EngineEvent.Died -> emit {
                RecordingEvent.Interrupted(request.id, it, InterruptionReason.EngineDied(event.platformCode))
            }

            is EngineEvent.Restarted -> if (phase == Phase.Running) restartGap += event.gapFrames
            EngineEvent.ExtensionFileFailed -> emit { RecordingEvent.ExtensionFileFailed(request.id, it) }
            // The recorder decides whether the recording resumed and says so itself.
            is EngineEvent.InterruptionEnded -> Unit
        }
    }

    /** A silenced microphone that does not end a recording which is not capturing is not an interruption. */
    private fun ignores(reason: InterruptionReason): Boolean =
        reason == InterruptionReason.MicrophoneSilenced &&
            request.interruptions.ruleFor(inCall) != InterruptionAction.CONTINUE && phase != Phase.Running && phase != Phase.Buffering

    private fun onBlock(block: FrameBlock) {
        when (phase) {
            Phase.Idle -> ring.add(block, preRollFrames)
            Phase.Buffering -> buffer(block)
            Phase.Running -> process(block)
            Phase.Paused -> Unit
        }
    }

    private fun mix(mixer: TrackMixer, block: FrameBlock) {
        if (phase == Phase.Paused) return
        val cause: LossCause =
            if (block.track in interruptedTracks) LossCause.INTERRUPTION else LossCause.PLATFORM_OVERRUN
        if (block.frameCount > 0) interruptedTracks -= block.track
        mixer.add(
            track = block.track,
            samples = block.samples,
            captureNanos = block.captureTimeNanos,
            arrivalNanos = block.arrivalNanos,
            gapFrames = block.platformGapFrames,
            cause = cause,
            droppedFrames = block.ingestLostFrames,
        ).forEach(::onMixed)
    }

    private fun onMixed(mixed: Mixed) {
        quantizeInPlace(mixed.samples, 0, mixed.samples.size, request.format.sampleFormat)
        onBlock(
            FrameBlock(
                track = 0,
                samples = mixed.samples,
                channelCount = channelCount,
                captureTimeNanos = mixed.captureTimeNanos,
                platformGapFrames = 0,
                ingestLostFrames = 0,
                mixGaps = mixed.gaps,
            ),
        )
    }

    /** Waiting for sound: keeps the pre-roll and the sound that may fire the trigger. */
    private fun buffer(block: FrameBlock) {
        ring.add(block, Long.MAX_VALUE)
        val detector: SoundTrigger = trigger ?: return
        if (block.track != 0) return
        waitingMeter.feed(block.samples, 0)
        val consumed: Int = detector.feed(block.samples, block.channelCount)
        if (consumed == SoundTrigger.NOT_FIRED) {
            ring.trimAll(preRollFrames + detector.retainFrames)
            return
        }
        val afterTrigger: Int = block.frameCount - consumed
        val soundFrames: Long = detector.retainFrames + afterTrigger
        ring.trimAll(preRollFrames + soundFrames)
        listener.onTriggerFired()
        record(soundFrames)
        emit { RecordingEvent.TriggerFired(request.id, it - afterTrigger) }
    }

    /**
     * The buffered audio becomes the start of the recording. The last [soundFrames] of it are the sound that fired
     * the trigger, which is not pre-roll.
     */
    private fun record(soundFrames: Long = 0) {
        phase = Phase.Running
        waitingMeter.reset()
        val buffered: List<FrameBlock> = ring.drain()
        var frames: Long = buffered.filter { it.track == 0 }.sumOf { it.frameCount.toLong() }
        // Frame 0 is the earliest buffered instant of either track; the other one is preceded by silence.
        val heads: List<Long> = buffered.mapNotNull { it.start }
        if (heads.isNotEmpty()) {
            val first: Long = heads.min()
            origin = first - position
            frames += buffered.firstOrNull { it.track == 0 }?.start?.minus(first) ?: 0L
        }
        recordedPreRoll = (frames - soundFrames).coerceAtLeast(0)
        for (block in buffered) process(block)
    }

    private fun assembler(track: Int): ChunkAssembler = assemblers.getOrPut(track) {
        ChunkAssembler(chunkFrames, channelCount, sampleRate) { samples, start, dropped, time ->
            val chunk = AudioChunk(request.id, track, samples, channelCount, sampleRate, start, dropped, time)
            if (request.outputs.stream != null) listener.onChunk(chunk)
            processors.process(chunk)
        }
    }

    /** Ends both tracks at one position before a pause; the shorter tail is silence and no loss. */
    private fun parkTracks(aligner: TrackAligner) {
        val reached: Long = assemblers.values.maxOfOrNull { it.position } ?: 0L
        if (phase == Phase.Running) {
            for ((track, assembler) in assemblers) {
                val missing: Long = reached - assembler.position
                if (missing == 0L) continue
                assembler.gap(missing)
                toSinks { it.writeSilence(track, missing) }
            }
        }
        aligner.reset(reached)
        origin = 0
        placedTracks.clear()
        overlap.clear()
    }

    /**
     * Puts a block of a separate track where the common time line has it: a track that started later is preceded by
     * silence and reported, one that started earlier than frame 0 loses its head. `null` when nothing is left.
     */
    private fun line(block: FrameBlock, assembler: ChunkAssembler): FrameBlock? {
        val start: Long = block.start ?: return block
        if (placedTracks.add(block.track)) {
            val from: Long = origin ?: (start - assembler.position).also { origin = it }
            val missing: Long = start - from - assembler.position
            if (missing > 0) lose(assembler, block.track, missing, LossCause.SOURCE_STALLED)
            if (missing < 0) overlap[block.track] = -missing
        }
        val cut: Long = overlap[block.track] ?: return block
        val frames: Long = minOf(cut, block.frameCount.toLong())
        if (cut > frames) overlap[block.track] = cut - frames else overlap.remove(block.track)
        return if (frames == block.frameCount.toLong()) null else block.dropFirst(frames.toInt(), sampleRate)
    }

    /**
     * Silence already stands in the mix for what one source lacked: only reported. A stall can have begun before
     * this block, or before frame 0, where it is cut.
     */
    private fun report(gaps: List<MixGap>, at: Long) {
        for (gap in gaps) {
            if (gap.tail) continue
            val start: Long = (at + gap.offset).coerceAtLeast(0)
            val frames: Long = at + gap.offset + gap.frames - start
            if (frames <= 0) continue
            lostFrames += frames
            listener.onRecordingEvent(RecordingEvent.AudioLost(request.id, start, gap.track, frames, gap.cause))
        }
    }

    private fun process(input: FrameBlock) {
        val assembler: ChunkAssembler = assembler(input.track)
        val block: FrameBlock = line(input, assembler) ?: return
        if (block.ingestLostFrames > 0) lose(assembler, block.track, block.ingestLostFrames, LossCause.INGEST_OVERFLOW)
        if (block.platformGapFrames > 0) {
            val cause: LossCause =
                if (interruptionGap) LossCause.INTERRUPTION else LossCause.PLATFORM_OVERRUN
            lose(assembler, block.track, block.platformGapFrames, cause)
        }
        if (block.frameCount == 0) {
            report(block.mixGaps, assembler.position)
            return
        }
        interruptionGap = false
        if (restartGap > 0) {
            lose(assembler, block.track, restartGap, LossCause.ENGINE_RESTART)
            restartGap = 0
        }
        report(block.mixGaps, assembler.position)
        toSinks { it.write(block.track, block.samples) }
        val at: Long = assembler.position
        assembler.append(block.samples, block.captureTimeNanos)
        // After the chunks: what the meter says about a frame follows the chunk that holds it.
        if (block.track == 0) meter.feed(block.samples, at)
        if (block.track == 0) listener.onElapsed(elapsedFrames())
    }

    private fun lose(assembler: ChunkAssembler, track: Int, frames: Long, cause: LossCause) {
        val at: Long = assembler.position
        assembler.gap(frames)
        lostFrames += frames
        if (track == 0) meter.reset()
        toSinks { it.writeSilence(track, frames) }
        listener.onRecordingEvent(RecordingEvent.AudioLost(request.id, at, track, frames, cause))
    }

    /** A sink that throws is a failed output, not a failed recording. */
    private inline fun toSinks(write: (FileSink) -> Unit) {
        for ((id, sink) in openSinks.toList()) {
            try {
                write(sink)
            } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
                val error: OutputError = sinkError(sink, thrown)
                fail(id, error)
                openSinks.removeAll { it.first == id }
                brokenSinks += id to sink
                closedFiles += unfinished(id, sink, error)
            }
        }
    }

    private suspend fun finishSink(id: OutputId, sink: FileSink): List<RecordedFile> =
        try {
            sink.finish()
        } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
            val error: OutputError = sinkError(sink, thrown)
            fail(id, error, stillOpen = false)
            unfinished(id, sink, error)
        }

    private fun sinkError(sink: FileSink, cause: Throwable): OutputError =
        OutputError.File(FileError.Io(sink.files.firstOrNull()?.path, cause = cause))

    /** What can be said about the files of a sink that could not close them. */
    private fun unfinished(id: OutputId, sink: FileSink, error: OutputError): List<RecordedFile> =
        sink.files.groupBy { it.track }.values.flatMap { track ->
            track.mapIndexed { index, file ->
                RecordedFile(id, file.path, index + 1, file.track, 0, 0, complete = false, error = error)
            }
        }

    private fun elapsedFrames(): Long = (position - recordedPreRoll).coerceAtLeast(0)

    private fun emit(event: (position: Long) -> RecordingEvent) {
        listener.onRecordingEvent(event(position))
    }

    private fun fail(id: OutputId, error: OutputError, stillOpen: Boolean = true) {
        if ((stillOpen && openSinks.none { it.first == id }) || id in failures) return
        failures[id] = error
        emit { RecordingEvent.OutputFailed(request.id, it, id, error) }
    }

    private suspend fun finish(keepTail: Boolean): PipelineResult {
        check(!finished)
        finished = true
        val started: Boolean = phase == Phase.Running || phase == Phase.Paused
        ring.clear()
        // Loss that no later block could report still happened.
        if (started) {
            for ((track, frames) in ingest.takeLost()) {
                if (mixer == null) {
                    lose(assembler(track), track, frames, LossCause.INGEST_OVERFLOW)
                } else {
                    mixer.add(track, FloatArray(0), droppedFrames = frames).forEach(::onMixed)
                }
            }
            mixer?.drain()?.forEach(::onMixed)
        }
        if (keepTail) assemblers.values.forEach { it.flush() }
        // Each sink says which of its files its failure reached: parts completed before it stay complete.
        for ((id, sink) in openSinks) closedFiles += finishSink(id, sink)
        openSinks.clear()
        // Closed for their handles only: what they held is already reported as incomplete.
        for ((id, sink) in brokenSinks) finishSink(id, sink)
        brokenSinks.clear()
        if (keepTail) listener.onElapsed(elapsedFrames())
        return snapshot()
    }

    /** For what the sinks cannot know of: the part each track had open is the one that was cut. */
    private fun lastPartsFailed(files: List<RecordedFile>, error: OutputError): List<RecordedFile> {
        val last: Map<Int, Int> = files.groupBy { it.track }.mapValues { entry -> entry.value.maxOf { it.part } }
        return files.map { file ->
            if (file.part != last[file.track]) {
                file
            } else {
                RecordedFile(
                    file.output, file.path, file.part, file.track, file.startFrame, file.frames,
                    complete = false, error = file.error ?: error,
                )
            }
        }
    }
}
