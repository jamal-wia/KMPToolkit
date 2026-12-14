package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioSession
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import platform.AVFAudio.AVAudioQualityHigh
import platform.AVFAudio.AVAudioRecorder
import platform.AVFAudio.AVAudioRecorderDelegateProtocol
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVEncoderAudioQualityKey
import platform.AVFAudio.AVEncoderBitRateKey
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVLinearPCMBitDepthKey
import platform.AVFAudio.AVLinearPCMIsBigEndianKey
import platform.AVFAudio.AVLinearPCMIsFloatKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol

/**
 * [RecorderEngine] over `AVAudioRecorder`.
 *
 * `AVAudioRecorder` reports most failures by returning `false` rather than by throwing, and
 * Kotlin/Native cannot catch an Objective-C exception at all. Every `false` is therefore converted
 * into a Kotlin exception here so the state machine sees one uniform failure channel — it surfaces
 * to the consumer as [RecorderError.EngineFailure] with a `null` cause, which is exactly as much as
 * the platform actually told us. The one call that does hand back an `NSError` — the initializer —
 * has it captured and folded into the exception's message.
 *
 * This engine also holds the process-wide `AVAudioSession` through the coordinator the suite's audio
 * modules share: it takes an input hold in [prepare] and gives it back in [release], including on every
 * failure path in between, so a player loading meanwhile cannot take the input away. Only one input hold
 * may live in the process. Refusals are thrown, so a session that cannot be configured fails `prepare`
 * with its own cause instead of failing later as a misleading `start` failure.
 *
 * It also reports what the platform does on its own, as raw [EngineEvent]s, from three sources: the
 * recorder's delegate (an encode error, or a recording that finished unsuccessfully without being
 * asked to), `AVAudioSessionInterruptionNotification` (a call, Siri, an alarm, another app, or the
 * app having been suspended — an interruption that has ended is ignored, nothing resumes by
 * itself), and `AVAudioSessionMediaServicesWereResetNotification`. `AVAudioRecorder.delegate` is
 * weak, so the delegate is held here by a strong field; the notification observers are removed in
 * [release] and before a normal [stop], so a recording the app ended is never reported as one the
 * system ended.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ToolkitInternalApi::class)
internal class AvAudioRecorderEngine(
    /**
     * Whether a delegate callback about `candidate` is about the recorder the engine currently
     * holds (`current`, `null` before a successful `prepare`). Injectable only so the module's own
     * tests, which cannot prepare a real `AVAudioRecorder` in the simulator host, can drive the
     * delegate with a recorder of their own; the default is the identity check that matters.
     */
    private val delegateAccepts: (candidate: AVAudioRecorder, current: AVAudioRecorder?) -> Boolean =
        { candidate: AVAudioRecorder, current: AVAudioRecorder? -> candidate === current },
    /**
     * The coordinator the session hold is taken from, or null when the app owns the session: then the
     * engine never touches it and [prepare] only checks that its category can record. Another
     * coordinator is injected only by the module's own tests.
     */
    private val audioSession: AudioSessionCoordinator?,
    /** The category the session has now, read when the app owns it. Injectable for tests. */
    private val sessionCategory: () -> String? = { AVAudioSession.sharedInstance().category },
) : RecorderEngine {

    /** The engine over the process-wide audio session. */
    constructor(
        delegateAccepts: (candidate: AVAudioRecorder, current: AVAudioRecorder?) -> Boolean =
            { candidate: AVAudioRecorder, current: AVAudioRecorder? -> candidate === current },
    ) : this(delegateAccepts = delegateAccepts, audioSession = SharedAudioSession)

    // An atomic cell (a MutableStateFlow nothing collects) because delegate callbacks read it on their own thread
    // (accepts, below) and release() may null it from the worker finishing a session, not only from the caller.
    // release() takes it with getAndUpdate, so two racing releases stop the platform recorder once.
    private val recorder: MutableStateFlow<AVAudioRecorder?> = MutableStateFlow(null)

    // Plain, published through [recorder]: prepare() writes it BEFORE `recorder.value = created`, and peakDbfs()
    // reads it after reading the recorder. That write always changes the cell (a fresh recorder replaces null),
    // so it is a real store and the happens-before edge survives; never move this write after it.
    private var channelCount: Int = 1

    // The session hold of this engine, so it gives back exactly the one it took, however many failure
    // paths call deactivateAudioSession(). Plain, not atomic: prepare() (worker) and release() (caller)
    // never run at once — DefaultAudioRecorder leaves the engine to prepare's own tail while a prepare
    // is in flight, so this field has one thread at a time.
    private var sessionHold: AudioSessionHold? = null

    // Read by delegate and notification callbacks on whichever thread they arrive on, written by
    // setEventListener, stop and release. The cell holds a fresh [ListenerBinding] per setEventListener, never the
    // consumer's function: an equal function (callable references compare by value) would leave the old value in
    // the cell, so a late callback of an earlier attachment would pass the identity check of deliver().
    private val listener: MutableStateFlow<ListenerBinding?> = MutableStateFlow(null)

    /** One attachment of a listener. A plain class without `equals`, so every write to [listener] is a real store. */
    private class ListenerBinding(val sink: (EngineEvent) -> Unit)

    // A strong reference: AVAudioRecorder.delegate is a weak property, so a delegate held only by
    // the recorder would be deallocated and the callbacks would silently never arrive. Replaced by
    // every setEventListener(non-null), so each one is bound to the listener it was made for; until
    // the first one the delegate is inert.
    private var delegate: RecorderDelegate = RecorderDelegate(accepts = { false }, report = {})

    // Tokens of the NSNotificationCenter observers, kept so they can be removed.
    private var observers: List<NSObjectProtocol> = emptyList()

    @Suppress("DEPRECATION")
    override fun hasRecordAudioPermission(): Boolean =
        AVAudioSession.sharedInstance().recordPermission == AVAudioSessionRecordPermissionGranted

    override fun supportsFormat(format: AudioFormat): Boolean = true

    override suspend fun prepare(
        outputPath: String,
        config: AudioRecorderConfig,
        maxFileSizeBytes: Long?,
    ) {
        release()
        activateAudioSession()

        // -[AVAudioRecorder initWithURL:settings:error:] is a *failable* initializer: it returns nil
        // and fills in `error` when the settings dictionary is unusable — a sample rate or channel
        // count CoreAudio rejects, say. Kotlin/Native binds it as non-null, so that nil would be an
        // unchecked crash rather than a typed error. Capturing the NSError and throwing on it turns
        // the whole class of bad-settings failures into RecorderError.EngineFailure, and is the only
        // path on this platform where a cause is available at all.
        val created: AVAudioRecorder = memScoped {
            val errorRef = alloc<ObjCObjectVar<NSError?>>()
            val recorder = AVAudioRecorder(
                uRL = NSURL.fileURLWithPath(outputPath),
                settings = recordingSettings(config),
                error = errorRef.ptr,
            )
            errorRef.value?.let { failure ->
                deactivateAudioSession()
                error("AVAudioRecorder could not be created: ${failure.localizedDescription}")
            }
            recorder
        }

        // Always on, never toggled on a live recorder: enabling metering is a flag on a pipeline
        // that is running anyway and costs nothing measurable, whereas flipping it while recording
        // is exactly the kind of mid-flight state change this class avoids. Whether anything reads
        // the meters is decided by DefaultAudioRecorder, which only calls peakDbfs() on demand.
        created.meteringEnabled = true
        channelCount = config.channelCount
        // Only once the recorder exists; setEventListener re-attaches it for a recorder made later.
        if (listener.value != null) created.delegate = delegate

        if (!created.prepareToRecord()) {
            // No deletion here: DefaultAudioRecorder.undoPreparation deletes the file, and only when this
            // attempt created it and still owns the path (OutputPathOwners).
            deactivateAudioSession()
            error("AVAudioRecorder.prepareToRecord() failed")
        }
        recorder.value = created
    }

    override fun setEventListener(listener: ((EngineEvent) -> Unit)?) {
        // What an earlier listener installed goes first, so a replacement starts clean and each
        // observer exists once.
        removeObservers()
        val installed: ListenerBinding? = listener?.let(::ListenerBinding)
        this.listener.value = installed
        if (installed == null) {
            recorder.value?.delegate = null
            return
        }
        addObservers(installed)
        // Bound to this listener: a callback that outlives it — or that is about a recorder an
        // earlier prepare() replaced — is dropped instead of reaching whatever listener is set by
        // then, carrying a token it was never meant for.
        val bound = RecorderDelegate(
            accepts = { candidate: AVAudioRecorder -> delegateAccepts(candidate, recorder.value) },
            report = { event: EngineEvent -> deliver(installed, event) },
        )
        delegate = bound
        recorder.value?.delegate = bound
    }

    /** Delivers [event] only while [attached] is still the engine's listener. */
    private fun deliver(attached: ListenerBinding, event: EngineEvent) {
        if (listener.value === attached) attached.sink(event)
    }

    /** The recorder's current delegate, for the module's own tests to drive its callbacks directly. */
    internal val recorderDelegate: RecorderDelegate get() = delegate

    /** How many notification observers are registered, for the module's own tests. */
    internal val observerCount: Int get() = observers.size

    /** The platform recorder, for the module's own tests. */
    internal val activeRecorder: AVAudioRecorder? get() = recorder.value

    private fun addObservers(attached: ListenerBinding) {
        val center: NSNotificationCenter = NSNotificationCenter.defaultCenter
        // No object filter: there is one session per process, and a notification posted without one still arrives.
        // queue = null: the block runs on the posting thread, and the listener never blocks.
        observers = listOf(
            center.addObserverForName(
                name = AVAudioSessionInterruptionNotification,
                `object` = null,
                queue = null,
            ) { notification: NSNotification? ->
                val type: NSNumber? = notification?.userInfo?.get(AVAudioSessionInterruptionTypeKey) as? NSNumber
                mapAudioSessionInterruption(type?.unsignedLongValue)?.let { reason: InterruptionReason ->
                    deliver(attached, EngineEvent.Interrupted(reason))
                }
            },
            center.addObserverForName(
                name = AVAudioSessionMediaServicesWereResetNotification,
                `object` = null,
                queue = null,
            ) { _: NSNotification? ->
                deliver(attached, EngineEvent.Interrupted(InterruptionReason.EngineDied()))
            },
        )
    }

    private fun removeObservers() {
        val center: NSNotificationCenter = NSNotificationCenter.defaultCenter
        observers.forEach { token: NSObjectProtocol -> center.removeObserver(token) }
        observers = emptyList()
    }

    override fun start() {
        check(requireRecorder().record()) { "AVAudioRecorder.record() failed" }
    }

    override fun pause() {
        requireRecorder().pause()
    }

    override fun resume() {
        check(requireRecorder().record()) { "AVAudioRecorder.record() failed on resume" }
    }

    override fun peakDbfs(): Float? {
        val current: AVAudioRecorder = recorder.value ?: return null
        if (!current.recording) return null
        current.updateMeters()
        // peakPower, not averagePower: MediaRecorder reports a peak, and the two platforms must
        // draw the same bar for the same voice. The loudest channel wins, as on Android.
        var peak: Float = Float.NEGATIVE_INFINITY
        for (channel in 0 until channelCount) {
            peak = maxOf(peak, current.peakPowerForChannel(channel.toULong()))
        }
        return peak
    }

    override fun stop() {
        val current: AVAudioRecorder = requireRecorder()
        // Before stopping, so the delegate callback stop() itself causes (didFinishRecording) and
        // anything else the platform does in reaction is never taken for an event — and the
        // listener itself goes too, so a callback already in flight finds nobody to tell.
        listener.value = null
        removeObservers()
        current.delegate = null
        current.stop()
    }

    override fun release() {
        listener.value = null
        removeObservers()
        recorder.getAndUpdate { null }?.let { current ->
            current.delegate = null
            // Unconditionally: an interrupted recorder reports `recording == false` while still
            // holding its file open, and skipping stop() would leave that file unfinalized.
            current.stop()
        }
        // Given back independently of the recorder: prepare() takes the hold before it constructs
        // the recorder, so a construction failure leaves a hold with no recorder to hang it off.
        // Gating this on a non-null recorder would strand the whole process with PlayAndRecord
        // active — every other app's audio ducked, indefinitely.
        deactivateAudioSession()
    }

    private fun requireRecorder(): AVAudioRecorder =
        recorder.value ?: error("AVAudioRecorder is not prepared")

    private fun activateAudioSession() {
        val coordinator: AudioSessionCoordinator? = audioSession
        if (coordinator == null) {
            val category: String? = sessionCategory()
            check(category == AVAudioSessionCategoryPlayAndRecord || category == AVAudioSessionCategoryRecord) {
                "The app owns the audio session, and its category $category cannot record: " +
                    "set PlayAndRecord or Record before prepare()."
            }
            return
        }
        sessionHold = coordinator.acquire(SESSION_NEED)
    }

    private fun deactivateAudioSession() {
        sessionHold?.release()
        sessionHold = null
    }

    private fun recordingSettings(config: AudioRecorderConfig): Map<Any?, Any> =
        when (config.format) {
            AudioFormat.M4A, AudioFormat.AAC -> mapOf(
                AVFormatIDKey to kAudioFormatMPEG4AAC,
                AVSampleRateKey to config.sampleRate.toDouble(),
                AVNumberOfChannelsKey to config.channelCount,
                AVEncoderBitRateKey to config.bitRate,
                AVEncoderAudioQualityKey to AVAudioQualityHigh,
            )

            AudioFormat.WAV -> mapOf(
                AVFormatIDKey to kAudioFormatLinearPCM,
                AVSampleRateKey to config.sampleRate.toDouble(),
                AVNumberOfChannelsKey to config.channelCount,
                AVLinearPCMBitDepthKey to WAV_BIT_DEPTH,
                AVLinearPCMIsFloatKey to false,
                AVLinearPCMIsBigEndianKey to false,
            )
        }

    private companion object {
        val SESSION_NEED: AudioSessionNeed = AudioSessionNeed(
            input = true,
            mode = AudioSessionMode.DEFAULT,
            owner = "kmptoolkit-audio-recorder",
        )
        const val WAV_BIT_DEPTH = 16
    }
}

/**
 * Maps the `AVAudioSessionInterruptionTypeKey` of an `AVAudioSessionInterruptionNotification` to the
 * reason it ends a recording for. An interruption that began is [InterruptionReason.AudioSessionInterrupted]
 * — including the case where the app was suspended without the `audio` background mode, which iOS
 * reports with the same type (reason `AppWasSuspended`) only once the app returns. One that has
 * ended, or a notification without a type, ends nothing: the recording is already over, and nothing
 * resumes by itself.
 */
internal fun mapAudioSessionInterruption(type: ULong?): InterruptionReason? =
    if (type == AVAudioSessionInterruptionTypeBegan) InterruptionReason.AudioSessionInterrupted(wasSuspended = false) else null

/**
 * The `AVAudioRecorderDelegate` of [AvAudioRecorderEngine], reduced to forwarding. An encode error
 * is [InterruptionReason.EngineDied] carrying the `NSError` code. A recording that finished
 * unsuccessfully is the same without a code; one that finished successfully ends nothing — the
 * engine stops listening before it calls `stop()`, so a delegate callback can only be one the
 * platform started.
 *
 * A callback about a recorder [accepts] refuses is ignored: it is a late callback of a recorder the
 * engine has already replaced, and must not end the recording that replaced it.
 */
@OptIn(BetaInteropApi::class)
internal class RecorderDelegate(
    private val accepts: (AVAudioRecorder) -> Boolean,
    private val report: (EngineEvent) -> Unit,
) : NSObject(), AVAudioRecorderDelegateProtocol {

    override fun audioRecorderEncodeErrorDidOccur(recorder: AVAudioRecorder, error: NSError?) {
        if (!accepts(recorder)) return
        report(EngineEvent.Interrupted(InterruptionReason.EngineDied(error?.code?.toInt())))
    }

    override fun audioRecorderDidFinishRecording(recorder: AVAudioRecorder, successfully: Boolean) {
        if (!accepts(recorder)) return
        if (!successfully) report(EngineEvent.Interrupted(InterruptionReason.EngineDied()))
    }
}
