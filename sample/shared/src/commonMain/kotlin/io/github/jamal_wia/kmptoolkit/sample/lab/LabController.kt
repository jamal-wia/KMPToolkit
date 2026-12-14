package io.github.jamal_wia.kmptoolkit.sample.lab

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioFormat
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveAudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackConfig
import io.github.jamal_wia.kmptoolkit.audio.player.live.LivePlaybackUsage
import io.github.jamal_wia.kmptoolkit.audio.player.live.LiveResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioProcessor
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.Paths
import io.github.jamal_wia.kmptoolkit.files.withIo
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.PI
import kotlin.math.sin
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the screen shows of the live stream. */
public data class StreamStats(
    public val chunks: Int = 0,
    public val droppedFrames: Long = 0,
    public val position: Long = 0,
    public val frequency: Float? = null,
    public val captureTimeNanos: Long? = null,
    public val slowChunks: Int = 0,
    public val slowDroppedFrames: Long = 0,
    public val processorChunks: Int = 0,
    public val silent: Boolean = false,
)

/** Where the live player takes its sound from. */
public enum class LiveFeed(public val label: String) {
    OFF("Off"),
    LOOP("Loop the stream"),
}

private const val LOG_LIMIT: Int = 400
private const val COMPARE_LIMIT_BYTES: Long = 128L * 1024 * 1024
private const val TONE_HERTZ: Int = 440
private const val TONE_SECONDS: Int = 10
private const val CYCLES: Int = 20

/**
 * Everything the Audio Lab screen does with the library, outside the composition so that a rotation or a recreated
 * activity (row A15) does not end a recording. [scope] outlives the screen.
 */
public class LabController(
    public val platform: LabPlatform,
    private val scope: CoroutineScope,
) {
    private val started: TimeMark = TimeSource.Monotonic.markNow()

    private val _settings: MutableStateFlow<LabSettings> = MutableStateFlow(LabSettings())
    public val settings: StateFlow<LabSettings> = _settings.asStateFlow()

    private val _recorder: MutableStateFlow<AudioRecorder> =
        MutableStateFlow(platform.createRecorder(managesAudioSession = true))
    public val recorder: StateFlow<AudioRecorder> = _recorder.asStateFlow()

    private val _inputs: MutableStateFlow<AudioInputs> =
        MutableStateFlow(platform.createInputs(managesAudioSession = true))
    public val inputs: StateFlow<AudioInputs> = _inputs.asStateFlow()

    private val _log: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
    public val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _stats: MutableStateFlow<StreamStats> = MutableStateFlow(StreamStats())
    public val stats: StateFlow<StreamStats> = _stats.asStateFlow()

    private val _report: MutableStateFlow<String> = MutableStateFlow("")
    public val report: StateFlow<String> = _report.asStateFlow()

    private val _result: MutableStateFlow<RecordingResult?> = MutableStateFlow(null)
    public val result: StateFlow<RecordingResult?> = _result.asStateFlow()

    private val _checklist: MutableStateFlow<Map<String, ChecklistEntry>> = MutableStateFlow(emptyMap())
    public val checklist: StateFlow<Map<String, ChecklistEntry>> = _checklist.asStateFlow()

    private val _device: MutableStateFlow<String> = MutableStateFlow("")
    public val device: StateFlow<String> = _device.asStateFlow()

    private val _slowCollector: MutableStateFlow<Boolean> = MutableStateFlow(false)
    public val slowCollector: StateFlow<Boolean> = _slowCollector.asStateFlow()

    private val _feed: MutableStateFlow<LiveFeed> = MutableStateFlow(LiveFeed.OFF)
    public val feed: StateFlow<LiveFeed> = _feed.asStateFlow()

    private val _liveUsage: MutableStateFlow<LivePlaybackUsage> = MutableStateFlow(LivePlaybackUsage.Media)
    public val liveUsage: StateFlow<LivePlaybackUsage> = _liveUsage.asStateFlow()

    private val checkLock: Mutex = Mutex()
    private val check: StreamCheck = StreamCheck()

    private val checklistLock: Mutex = Mutex()
    private val livePlayer: MutableStateFlow<LiveAudioPlayer?> = MutableStateFlow(null)
    private val filePlayer: MutableStateFlow<AudioPlayer?> = MutableStateFlow(null)
    private val secondRecorder: MutableStateFlow<AudioRecorder?> = MutableStateFlow(null)
    private val collectors: MutableStateFlow<List<Job>> = MutableStateFlow(emptyList())
    private val slowJob: MutableStateFlow<Job?> = MutableStateFlow(null)
    private val livePlayerJobs: MutableStateFlow<List<Job>> = MutableStateFlow(emptyList())

    init {
        observe(_recorder.value)
        scope.launch { loadChecklist() }
    }

    public fun note(line: String) {
        val stamp: Long = started.elapsedNow().inWholeMilliseconds
        _log.update { lines: List<String> -> (lines + "${stamp / 1000}.${(stamp % 1000).toString().padStart(3, '0')} $line").takeLast(LOG_LIMIT) }
    }

    public fun clearLog() {
        _log.value = emptyList()
    }

    public fun change(transform: (LabSettings) -> LabSettings) {
        val before: LabSettings = _settings.value
        val after: LabSettings = transform(before)
        _settings.value = after
        if (before.managesAudioSession != after.managesAudioSession) {
            releasePlayers()
            recreate(after.managesAudioSession)
        }
    }

    /** A new recorder and inputs; the players are left alone, so that row I14b can release one side only. */
    private fun recreate(managesAudioSession: Boolean) {
        collectors.value.forEach { it.cancel() }
        slowJob.value?.cancel()
        _recorder.value.release()
        _inputs.value.release()
        _recorder.value = platform.createRecorder(managesAudioSession)
        _inputs.value = platform.createInputs(managesAudioSession)
        observe(_recorder.value)
        if (_slowCollector.value) startSlowCollector()
        note("new recorder and inputs, managesAudioSession=$managesAudioSession")
    }

    private fun observe(recorder: AudioRecorder) {
        collectors.value = listOf(
            // UNDISPATCHED: each collector is subscribed when this returns, so nothing of the first recording is lost.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                recorder.state.collect { state: RecorderState ->
                    note("state: $state")
                    val finished: RecordingResult? = when (state) {
                        is RecorderState.Completed -> state.result
                        is RecorderState.Interrupted -> state.result
                        is RecorderState.Failed -> state.partial
                        else -> null
                    }
                    if (finished != null) _result.value = finished
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                recorder.events.collect { event: RecordingEvent ->
                    note("event: $event")
                    if (event is RecordingEvent.SilenceChanged) _stats.update { it.copy(silent = event.silent) }
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                recorder.input.collect { input -> if (input != null) note("input: $input") }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                recorder.processing.collect { applied -> if (applied != null) note("processing: $applied") }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                recorder.audio.collect { chunk: AudioChunk -> receive(chunk) }
            },
        )
    }

    private suspend fun receive(chunk: AudioChunk) {
        checkLock.withLock { check.add(chunk) }
        val format = _settings.value
        _stats.update { stats: StreamStats ->
            stats.copy(
                chunks = stats.chunks + 1,
                droppedFrames = stats.droppedFrames + chunk.droppedFrames,
                position = chunk.startFrame + chunk.frameCount,
                frequency = dominantFrequency(chunk.samples, chunk.channelCount, format.sampleRate),
                captureTimeNanos = chunk.captureTimeNanos,
            )
        }
        if (_feed.value == LiveFeed.LOOP && chunk.track == 0) {
            val written: LiveResult<Int>? = livePlayer.value?.write(chunk.samples)
            if (written is LiveResult.Failure) note("live write: ${written.error}")
        }
    }

    public fun requestPermission() {
        platform.requestPermission { line: String -> note(line) }
    }

    /** The request the form describes now, or null with the reason logged. */
    private fun request(): RecordingRequest? {
        val settings: LabSettings = _settings.value
        return try {
            val device: AudioSources? = if (settings.source == SourceMode.MICROPHONE) {
                null
            } else {
                platform.deviceSources(settings.deviceOption, settings.processId.trim().toLongOrNull())
            }
            settings.toRequest(device, AudioProcessor { _stats.update { it.copy(processorChunks = it.processorChunks + 1) } })
        } catch (invalid: IllegalArgumentException) {
            note("request refused: ${invalid.message}")
            null
        }
    }

    public fun prepare() {
        val request: RecordingRequest = request() ?: return
        scope.launch {
            checkLock.withLock { check.reset() }
            _stats.value = StreamStats()
            _result.value = null
            when (val prepared = _recorder.value.prepare(request)) {
                is RecorderResult.Success -> note("prepared: ${prepared.value}")
                is RecorderResult.Failure -> note("prepare failed: ${prepared.error}")
            }
        }
    }

    public fun start() {
        note("start: ${_recorder.value.start()}")
    }

    /** Row A7: leave the app before the seconds pass, so the start happens in the background. */
    public fun startLater(seconds: Int) {
        note("start in $seconds s")
        scope.launch {
            delay(seconds * 1000L)
            start()
        }
    }

    public fun pause() {
        note("pause: ${_recorder.value.pause()}")
    }

    public fun resume() {
        note("resume: ${_recorder.value.resume()}")
    }

    public fun stop() {
        scope.launch { note("stop: ${_recorder.value.stop()}") }
    }

    public fun cancel() {
        scope.launch { note("cancel: ${_recorder.value.cancel()}") }
    }

    /** Row I1: prepare, record for a second and cancel, twenty times. */
    public fun cancelCycles() {
        val request: RecordingRequest = request() ?: return
        scope.launch {
            var failures = 0
            repeat(CYCLES) { cycle: Int ->
                val prepared = _recorder.value.prepare(request)
                val startedResult = _recorder.value.start()
                if (prepared is RecorderResult.Failure || startedResult is RecorderResult.Failure) {
                    failures++
                    note("cycle $cycle failed: $prepared / $startedResult")
                }
                delay(1000.milliseconds)
                _recorder.value.cancel()
            }
            note("$CYCLES cycles done, $failures failed")
        }
    }

    public fun askSupport() {
        val request: RecordingRequest = request() ?: return
        scope.launch {
            val support: SupportReport = _inputs.value.support(request)
            _report.value = support.toString().replace(", ", "\n")
        }
    }

    public fun showMicrophoneModePicker() {
        note("microphone mode picker: ${_inputs.value.showSystemMicrophoneModePicker()}")
    }

    public fun pickDevice(info: AudioDeviceInfo) {
        change { it.copy(input = InputChoice.DEVICE, pickedDevice = info.id.value) }
    }

    public fun setSlowCollector(slow: Boolean) {
        _slowCollector.value = slow
        if (slow) startSlowCollector() else slowJob.value?.cancel()
    }

    /** A reader that takes half a second per chunk: its drops are its own, the file and the fast reader lose nothing. */
    private fun startSlowCollector() {
        val recorder: AudioRecorder = _recorder.value
        slowJob.value = scope.launch {
            recorder.audio.collect { chunk: AudioChunk ->
                _stats.update {
                    it.copy(slowChunks = it.slowChunks + 1, slowDroppedFrames = it.slowDroppedFrames + chunk.droppedFrames)
                }
                delay(500.milliseconds)
            }
        }
    }

    public fun setLiveUsage(usage: LivePlaybackUsage) {
        _liveUsage.value = usage
        releaseLivePlayer()
    }

    public fun setFeed(feed: LiveFeed) {
        if (feed == LiveFeed.OFF) {
            _feed.value = feed
            releaseLivePlayer()
        } else if (openLivePlayer() != null) {
            _feed.value = feed
        }
    }

    public fun playTone() {
        val player: LiveAudioPlayer = openLivePlayer() ?: return
        val settings: LabSettings = _settings.value
        val samples = FloatArray(settings.sampleRate * TONE_SECONDS * settings.channels) { index: Int ->
            val frame: Int = index / settings.channels
            (0.3 * sin(2.0 * PI * TONE_HERTZ * frame / settings.sampleRate)).toFloat()
        }
        scope.launch { note("tone: ${player.writeAll(samples)}") }
    }

    private fun openLivePlayer(): LiveAudioPlayer? {
        livePlayer.value?.let { return it }
        val settings: LabSettings = _settings.value
        val player: LiveAudioPlayer = platform.createLivePlayer(
            LivePlaybackConfig(
                format = LiveAudioFormat(settings.sampleRate, settings.channels),
                usage = _liveUsage.value,
            ),
            settings.managesAudioSession,
        )
        val startedResult: LiveResult<Unit> = player.start()
        if (startedResult is LiveResult.Failure) {
            note("live player: ${startedResult.error}")
            player.release()
            return null
        }
        livePlayer.value = player
        livePlayerJobs.value = listOf(
            scope.launch { player.events.collect { note("live: $it") } },
            scope.launch { player.state.collect { note("live state: $it") } },
        )
        note("live player started, usage=${_liveUsage.value}")
        return player
    }

    private fun releaseLivePlayer() {
        livePlayerJobs.value.forEach { it.cancel() }
        livePlayer.value?.release()
        livePlayer.value = null
        _feed.value = LiveFeed.OFF
    }

    public fun releasePlayers() {
        releaseLivePlayer()
        filePlayer.value?.release()
        filePlayer.value = null
        note("players released")
    }

    /** Rows I12-I14: plays the last WAV with the file player, or into the live player where there is none. */
    public fun playLastWav() {
        val path: String = lastWavPath() ?: return
        scope.launch {
            val player: AudioPlayer? = filePlayer.value
                ?: platform.createFilePlayer(_settings.value.managesAudioSession)?.also { filePlayer.value = it }
            if (player != null) {
                try {
                    player.prepare(AudioSource.File(path))
                    player.play()
                    note("playing $path: ${player.stateFlow.value}")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The player reports a refused load by throwing; the lab shows it instead of dying.
                    note("cannot play $path: $failure")
                }
            } else {
                playIntoLive(path)
            }
        }
    }

    private suspend fun playIntoLive(path: String) {
        val format: PcmFormat = wavFormat() ?: return
        val bytes: ByteArray = readWav(path) ?: return
        val header: Int = WavCodec.headerBytes(format)
        val samples = FloatArray((bytes.size - header) / bytesPerSample(format))
        decodeSamples(bytes, header, samples, 0, samples.size, format)
        val player: LiveAudioPlayer = openLivePlayer() ?: return
        note("playing into live player: ${player.writeAll(samples)}")
    }

    private fun bytesPerSample(format: PcmFormat): Int = when (format.sampleFormat) {
        SampleFormat.INT16 -> 2
        SampleFormat.INT24 -> 3
        SampleFormat.FLOAT32 -> 4
    }

    private fun lastWavPath(): String? {
        val path: String? = _result.value?.files?.firstOrNull { it.path.endsWith(".wav") }?.path
        if (path == null) note("no WAV yet: record with the WAV output and stop")
        return path
    }

    private fun wavFormat(): PcmFormat? {
        val format = _result.value?.format?.requested ?: return null
        return PcmFormat(format.sampleRate, format.channelCount, format.sampleFormat)
    }

    private suspend fun readWav(path: String): ByteArray? =
        when (val read: FileResult<ByteArray> = platform.files.withIo { _ -> readBytes(path, COMPARE_LIMIT_BYTES) }) {
            is FileResult.Success -> read.value
            is FileResult.Failure -> {
                note("cannot read $path: ${read.error}")
                null
            }
        }

    /** Rows A1/I1: the stream against the WAV parts of the last recording. */
    public fun compareStream() {
        val result: RecordingResult = _result.value ?: return note("stop a recording first")
        val format: PcmFormat = wavFormat() ?: return
        scope.launch {
            val parts: List<WavPart> = result.files.filter { it.path.endsWith(".wav") }.mapNotNull { file ->
                readWav(file.path)?.let { WavPart(file.track, file.startFrame, it) }
            }
            val verdict: StreamVerdict = checkLock.withLock { check.compare(parts, format) }
            note("$verdict; file lost frames ${result.lostFrames}")
        }
    }

    public fun open(path: String) {
        note(platform.openFile(path))
    }

    public fun exportLog() {
        note(platform.exportText(_log.value.joinToString("\n")))
    }

    /** Rows A4/I14a: a second recorder while the first one runs. */
    public fun secondRecorderStart() {
        val request: RecordingRequest = request() ?: return
        val second: AudioRecorder = secondRecorder.value
            ?: platform.createRecorder(_settings.value.managesAudioSession).also { secondRecorder.value = it }
        scope.launch {
            note("second recorder prepare: ${second.prepare(request)}")
            note("second recorder start: ${second.start()}")
        }
    }

    public fun secondRecorderRelease() {
        secondRecorder.value?.release()
        secondRecorder.value = null
        note("second recorder released")
    }

    public fun releaseRecorder() {
        recreate(_settings.value.managesAudioSession)
    }

    public fun setDevice(text: String) {
        _device.value = text
        saveChecklist()
    }

    public fun setEntry(id: String, transform: (ChecklistEntry) -> ChecklistEntry) {
        _checklist.update { it + (id to transform(it[id] ?: ChecklistEntry())) }
        saveChecklist()
    }

    public fun exportChecklist() {
        val text: String = Checklist.report(platform.description, _device.value, _checklist.value)
        note(platform.exportText(text))
    }

    private val checklistPath: String get() = Paths.join(platform.dataDirectory, "audio-lab-checklist.tsv")

    private suspend fun loadChecklist() {
        checklistLock.withLock {
            val bytes: ByteArray = platform.files.withIo { _ -> readBytes(checklistPath, 1L shl 20) }.let { read ->
                (read as? FileResult.Success)?.value ?: return
            }
            val (device, entries) = Checklist.decode(bytes.decodeToString())
            _device.value = device
            _checklist.value = entries
        }
    }

    private fun saveChecklist() {
        scope.launch {
            // The lock keeps the writes in order; each one writes the newest state.
            checklistLock.withLock {
                val text: String = Checklist.encode(_device.value, _checklist.value)
                val saved = platform.files.withIo { _ -> writeAtomically(checklistPath, text.encodeToByteArray()) }
                if (saved is FileResult.Failure) note("checklist not saved: ${saved.error}")
            }
        }
    }
}
