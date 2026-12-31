@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ReentrantLockHandle
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.newReentrantLock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionReasonAppWasSuspended
import platform.AVFAudio.AVAudioSessionInterruptionReasonBuiltInMicMuted
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonRouteDisconnected
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionInterruptionWasSuspendedKey
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangePreviousRouteKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteDescription
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSThread
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** The session modes the suite uses. */
@ToolkitInternalApi
public enum class AudioSessionMode { DEFAULT, MEASUREMENT, VOICE_CHAT, MOVIE_PLAYBACK }

/** The two session categories the suite sets. */
@ToolkitInternalApi
public enum class AudioSessionCategory { PLAY_AND_RECORD, PLAYBACK }

/** The category options a holder asks for; how they are merged is described on [AudioSessionCoordinator]. */
@ToolkitInternalApi
public data class AudioSessionOptions(
    public val bluetoothHfp: Boolean = false,
    public val bluetoothA2dp: Boolean = false,
    public val bluetoothHighQualityRecording: Boolean = false,
    public val defaultToSpeaker: Boolean = false,
    public val mixWithOthers: Boolean = false,
    public val duckOthers: Boolean = false,
)

/** What one module needs from the process-wide `AVAudioSession` while it holds it. */
@ToolkitInternalApi
public class AudioSessionNeed(
    /** True for a recorder: forces `PlayAndRecord` while the hold lives. */
    public val input: Boolean,
    public val mode: AudioSessionMode,
    public val options: AudioSessionOptions = AudioSessionOptions(),
    /** A short name of the holder, used only in diagnostic messages. */
    public val owner: String,
    /** A short IO cycle for a holder that plays what it records, or null to leave the system's. */
    public val preferredIoBufferSeconds: Double? = null,
    /**
     * True when other apps that this holder paused or lowered are to get their audio back: the session is then
     * deactivated once the last hold of the epoch is released, a playback hold included. It outweighs
     * [leavesOthersStopped] of another hold.
     */
    public val resumesOthers: Boolean = false,
    /**
     * True when other apps that this holder stopped are not to be told that they may go on: a deactivation of the
     * epoch then carries no notification, unless a hold asked with [resumesOthers] that they get their audio back.
     */
    public val leavesOthersStopped: Boolean = false,
    /**
     * True for a playback holder that needs `PlayAndRecord` to reach the earpiece. It opens no input: the microphone
     * is used only by an input hold.
     */
    public val playAndRecord: Boolean = false,
    /**
     * True for a playback holder that stops the audio of other apps without having been asked what becomes of it:
     * they may go on once the last hold of the epoch is released, unless a hold of the epoch asked with
     * [leavesOthersStopped] that they stay stopped. An input hold counts the same way without setting it.
     *
     * @since 8.0.0
     */
    public val interruptsOthers: Boolean = false,
)

/** A refusal of the system (or of the coordinator's single-input rule). Nothing is swallowed into a log. */
@ToolkitInternalApi
public class AudioSessionRefusedException(
    public val stage: Stage,
    public val errorDomain: String?,
    public val errorCode: Long?,
    message: String,
) : IllegalStateException(message) {
    public enum class Stage { SET_CATEGORY, ACTIVATE, PREFERRED_INPUT }
}

/** A system event of the shared session, in the order the system reported it. */
@ToolkitInternalApi
public sealed interface AudioSessionEvent {

    /**
     * An interruption began; [wasSuspended] tells that the app was suspended and learns of it late,
     * [builtInMicMuted] that the hardware muted the built-in microphone (a closed iPad cover),
     * [routeDisconnected] that the device of the route went away (iOS 17 and newer, as when a headset is
     * unplugged): the session is deactivated, and no end of the interruption has to follow.
     */
    public data class InterruptionBegan(
        public val wasSuspended: Boolean,
        public val builtInMicMuted: Boolean = false,
    ) : AudioSessionEvent {

        /**
         * Outside the primary constructor, which keeps the binary signatures of 8.0.0.
         *
         * @since 8.1.0
         */
        public var routeDisconnected: Boolean = false
            private set

        /** @since 8.1.0 */
        public constructor(wasSuspended: Boolean, builtInMicMuted: Boolean, routeDisconnected: Boolean) :
            this(wasSuspended, builtInMicMuted) {
            this.routeDisconnected = routeDisconnected
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is InterruptionBegan && wasSuspended == other.wasSuspended &&
                builtInMicMuted == other.builtInMicMuted && routeDisconnected == other.routeDisconnected

        override fun hashCode(): Int =
            31 * (31 * wasSuspended.hashCode() + builtInMicMuted.hashCode()) + routeDisconnected.hashCode()

        override fun toString(): String = "InterruptionBegan(wasSuspended=$wasSuspended, " +
            "builtInMicMuted=$builtInMicMuted, routeDisconnected=$routeDisconnected)"
    }

    /** An interruption ended; [shouldResume] is the system's advice. */
    public data class InterruptionEnded(public val shouldResume: Boolean) : AudioSessionEvent

    /**
     * The audio route changed. [reason] is the raw `AVAudioSessionRouteChangeReason`, null if the system
     * gave none; [previousInputs] are the port UIDs of the inputs of the route before the change, empty if
     * it had none or the system did not tell.
     */
    public data class RouteChanged(
        public val reason: ULong?,
        public val previousInputs: List<String> = emptyList(),
    ) : AudioSessionEvent

    /** The media services were reset: every audio object of the process is dead. */
    public data object MediaServicesReset : AudioSessionEvent
}

/** The category, mode and option bits the session had, as the system reports them. */
@ToolkitInternalApi
public data class SessionSnapshot(
    public val category: String?,
    public val mode: String?,
    public val options: ULong,
)

/** The platform operations on the session, behind a seam: a Kotlin/Native test cannot drive the real one. */
@ToolkitInternalApi
public interface AudioSessionControl {
    /** The current category, mode and options. Never throws. */
    public fun snapshot(): SessionSnapshot

    /** `setCategory`; throws [AudioSessionRefusedException] (`SET_CATEGORY`). */
    public fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions)

    /** `setActive(true)`; throws [AudioSessionRefusedException] (`ACTIVATE`). */
    public fun activate()

    /** `setActive(false, notifyOthersOnDeactivation)`. Never throws. */
    public fun deactivate()

    /** [deactivate] without telling other apps that they may go on. Never throws. */
    public fun deactivateQuietly() {
        deactivate()
    }

    /** Puts back what [snapshot] returned; throws [AudioSessionRefusedException] (`SET_CATEGORY`). */
    public fun restore(snapshot: SessionSnapshot)

    /** Sets the preferred input by port UID, or clears it with null; throws with `PREFERRED_INPUT`. */
    public fun setPreferredInput(port: String?)

    /**
     * Asks for IO cycles of [seconds], or with null puts back what was asked for before. A wish the system
     * may not grant; never throws.
     */
    public fun setPreferredIoBufferDuration(seconds: Double?) {
    }

    /**
     * `prefersNoInterruptionsFromSystemAlerts` as it is now; false where the system has no such preference.
     *
     * @since 8.0.0
     */
    public fun prefersNoSystemAlertInterruptions(): Boolean = false

    /**
     * `setPrefersNoInterruptionsFromSystemAlerts`. A wish the system may not grant; never throws.
     *
     * @since 8.0.0
     */
    public fun setPrefersNoSystemAlertInterruptions(prefers: Boolean) {
    }
}

/**
 * Reference-counted holds on the shared `AVAudioSession`. The configuration is a function of the live
 * holds, so one module never takes the session from under another.
 *
 * - Category: `PlayAndRecord` while any input hold, or a hold with [AudioSessionNeed.playAndRecord], lives;
 *   otherwise `Playback`.
 * - Mode: that of the most recent input hold; with no input hold, of the most recent playback hold.
 * - Options: Bluetooth HFP and high-quality recording come from the input hold; A2DP, default-to-speaker
 *   mix-with-others and duck-others are the OR over the live holds. In `Playback` only mix-with-others
 *   and duck-others apply (the others are not valid there).
 * - The preferred IO cycle is the shortest any live hold asks for.
 * - `setCategory` runs only when the merged configuration differs from the one last applied, or nothing
 *   is known to be applied (first use, after the last release, after a media-services reset). The session
 *   is activated on every [acquire], because the system may have deactivated it meanwhile.
 * - The session prefers not to be interrupted by system alerts while any live hold asks for it with
 *   [AudioSessionHold.setPrefersNoSystemAlertInterruptions]; then the value found before is put back.
 * - Only one input hold may live at a time.
 * - Before the first hold the current category, mode and options are saved; the last release puts them
 *   back, and then deactivates the session if any hold since the first one was an input one, or had
 *   [AudioSessionNeed.interruptsOthers] or [AudioSessionNeed.resumesOthers], whatever the order of the releases:
 *   what other apps lost to a recording is given back also when a playback hold outlives it. Other apps are told
 *   that they may go on, unless a hold asked for [AudioSessionNeed.leavesOthersStopped] and none asked with
 *   [AudioSessionNeed.resumesOthers]. An epoch with none of these (a mixing player, say) never deactivates it;
 *   one in which only [AudioSessionNeed.leavesOthersStopped] speaks for other apps does not either.
 * - While the app is in the background, a last release that is neither an input hold nor one with
 *   [AudioSessionNeed.resumesOthers] leaves the session as it is, active and configured, if it would have
 *   deactivated it: iOS lets an app activate a session in the background only if it is the Now Playing one, so the
 *   next track of a playlist could not start. The session is restored and deactivated when the app comes to the
 *   foreground with no hold live, or by a later last release. The background is read from the application when the
 *   coordinator is created and learnt from its notifications afterwards; an app extension counts as in the
 *   foreground.
 * - A refused [acquire] counts nothing and re-applies what the remaining holds need.
 */
@ToolkitInternalApi
public interface AudioSessionCoordinator {

    /**
     * Counts a hold, applies the merged configuration and activates the session. Throws
     * [AudioSessionRefusedException], counting nothing, when refused. Synchronous; safe from any thread.
     */
    public fun acquire(need: AudioSessionNeed): AudioSessionHold

    /**
     * Interruptions, route changes and resets. There is no replay: only events that happen while
     * collecting are delivered, so subscribe before [acquire] (`launch(start = CoroutineStart.UNDISPATCHED)`,
     * or acquire from `onSubscription`), or an interruption right after activation is missed.
     */
    public val events: Flow<AudioSessionEvent>
}

/** One hold on the session. */
@ToolkitInternalApi
public interface AudioSessionHold {
    /** Gives the hold back and reapplies what the remaining holds need. Idempotent, never throws. */
    public fun release()

    /**
     * Applies what the live holds need again and activates the session, keeping the hold: after an
     * interruption has ended, or after a media-services reset. A preferred input this hold set is set
     * again. Ignored after [release]; throws [AudioSessionRefusedException] and leaves the hold counted
     * when refused. A `PREFERRED_INPUT` refusal means that the session is active and the preference was
     * dropped.
     */
    public fun reactivate()

    /**
     * [reactivate] that sets the configuration even when nothing about the holds changed: for after the
     * system has changed it behind the coordinator's back, as switching voice processing does.
     */
    public fun reconfigure() {
        reactivate()
    }

    /**
     * Sets the preferred input (a port UID), or clears it with null. A preference set by this hold is
     * cleared when the hold is released. Ignored after [release]; throws [AudioSessionRefusedException]
     * with `PREFERRED_INPUT` when the system refuses.
     */
    public fun setPreferredInput(port: String?)

    /**
     * Whether this hold asks, for now, that ringtones and system alerts do not interrupt the session. Releasing the
     * hold withdraws the wish. Ignored after [release], and where the system has no such preference (before
     * iOS 14.5). Never throws.
     *
     * @since 8.0.0
     */
    public fun setPrefersNoSystemAlertInterruptions(prefers: Boolean) {
    }
}

/** The process-wide coordinator over the real `AVAudioSession`. */
@ToolkitInternalApi
public val SharedAudioSession: AudioSessionCoordinator =
    DefaultAudioSessionCoordinator(
        PlatformAudioSessionControl,
        NSNotificationCenter.defaultCenter,
        startsInBackground = ::isApplicationInBackground,
    )

/**
 * A coordinator over another [control], for the tests of the modules that share [SharedAudioSession]. The
 * system events are observed on [notificationCenter] for as long as the center lives.
 */
@ToolkitInternalApi
public fun newAudioSessionCoordinator(
    control: AudioSessionControl,
    notificationCenter: NSNotificationCenter = NSNotificationCenter.defaultCenter,
): AudioSessionCoordinator = DefaultAudioSessionCoordinator(control, notificationCenter)

/** The configuration the live holds ask for. */
private data class SessionConfiguration(
    val category: AudioSessionCategory,
    val mode: AudioSessionMode,
    val options: AudioSessionOptions,
)

/** Merges the needs of the live holds, oldest first. [needs] is not empty. */
private fun merge(needs: List<AudioSessionNeed>): SessionConfiguration {
    val input: AudioSessionNeed? = needs.lastOrNull { it.input }
    val category: AudioSessionCategory = if (input != null || needs.any { it.playAndRecord }) {
        AudioSessionCategory.PLAY_AND_RECORD
    } else {
        AudioSessionCategory.PLAYBACK
    }
    val playAndRecord: Boolean = category == AudioSessionCategory.PLAY_AND_RECORD
    return SessionConfiguration(
        category = category,
        mode = (input ?: needs.last()).mode,
        options = AudioSessionOptions(
            bluetoothHfp = input?.options?.bluetoothHfp == true,
            bluetoothA2dp = playAndRecord && needs.any { it.options.bluetoothA2dp },
            bluetoothHighQualityRecording = input?.options?.bluetoothHighQualityRecording == true,
            defaultToSpeaker = playAndRecord && needs.any { it.options.defaultToSpeaker },
            mixWithOthers = needs.any { it.options.mixWithOthers },
            duckOthers = needs.any { it.options.duckOthers },
        ),
    )
}

/**
 * The coordinator. [onContended] is called, for tests, when a caller finds the lock taken and is about
 * to block on it. [startsInBackground] tells whether the application is in the background now; it is asked once, on
 * the main thread, as no notification says so to whoever starts to listen later.
 */
internal class DefaultAudioSessionCoordinator(
    private val control: AudioSessionControl,
    notificationCenter: NSNotificationCenter,
    private val onContended: () -> Unit = {},
    startsInBackground: () -> Boolean = { false },
) : AudioSessionCoordinator {

    /**
     * Blocking: acquire and release are synchronous. It is held across the platform call, so a last release
     * cannot deactivate the session another caller was just given.
     */
    private val lock: StateMachineLock = StateMachineLock(
        object : ReentrantLockHandle {
            // low-level-sync: blocking-thread - the lock under StateMachineLock, wrapped so a test sees contention
            private val delegate: ReentrantLockHandle = newReentrantLock()

            override fun lock() {
                if (!delegate.tryLock()) {
                    onContended()
                    delegate.lock()
                }
            }

            override fun unlock() = delegate.unlock()

            override fun tryLock(): Boolean = delegate.tryLock()
        },
    )

    // Guarded by `lock`.
    private val holds: MutableList<Hold> = mutableListOf()
    private var applied: SessionConfiguration? = null
    private var saved: SessionSnapshot? = null
    private var preferredBy: Hold? = null
    private var preferredPort: String? = null
    private var restoreFailures: Int = 0
    private var appliedIoBuffer: Double? = null
    private val quietAlerts: MutableSet<Hold> = mutableSetOf()

    /** What the session preferred before the first hold asked for no alerts; null while none does. */
    private var alertsBefore: Boolean? = null
    private var othersToResume: Boolean = false
    private var othersStopped: Boolean = false
    private var othersInterrupted: Boolean = false

    /** The last hold went in the background: the epoch is still to be restored and deactivated. */
    private var endPending: Boolean = false

    /** Set by observers that do not take [lock]. */
    private val inBackground: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Set by the reset observer, which must not take [lock]; consumed under it. */
    private val resetPending: MutableStateFlow<Boolean> = MutableStateFlow(false)

    private val eventFlow: MutableSharedFlow<AudioSessionEvent> = MutableSharedFlow(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val events: Flow<AudioSessionEvent> = eventFlow.asSharedFlow()

    /** How many holds are live, for the module's own tests. */
    internal val holdCount: Int get() = lock.exclusive { holds.size }

    /** How many times putting the saved configuration back was refused, for the module's own tests. */
    internal val restoreFailureCount: Int get() = lock.exclusive { restoreFailures }

    init {
        observe(notificationCenter)
        // On main, where the notifications arrive too: whichever writes last saw the later state.
        if (NSThread.isMainThread) {
            inBackground.value = startsInBackground()
        } else {
            dispatch_async(dispatch_get_main_queue()) { inBackground.value = startsInBackground() }
        }
    }

    override fun acquire(need: AudioSessionNeed): AudioSessionHold = lock.exclusive {
        val other: Hold? = holds.firstOrNull { it.need.input }
        if (need.input && other != null) {
            throw AudioSessionRefusedException(
                stage = AudioSessionRefusedException.Stage.SET_CATEGORY,
                errorDomain = REFUSAL_DOMAIN,
                errorCode = INPUT_ALREADY_HELD,
                message = "The audio input is already held by '${other.need.owner}'; '${need.owner}' cannot take it.",
            )
        }
        consumeReset()
        // Not where an epoch the background left open still has what the app had before it.
        if (saved == null) saved = control.snapshot()
        try {
            apply(merge(holds.map { it.need } + need))
            control.activate()
        } catch (refusal: Throwable) {
            when {
                holds.isNotEmpty() -> { val _ = runCatching { apply(merge(holds.map { it.need })) } }
                !endPending -> restoreSaved()
            }
            throw refusal
        }
        Hold(need).also {
            endPending = false
            holds.add(it)
            applyIoBuffer()
        }
    }

    private fun release(hold: Hold) {
        lock.exclusive {
            if (!holds.remove(hold)) return@exclusive
            if (hold.need.resumesOthers) othersToResume = true
            if (hold.need.leavesOthersStopped) othersStopped = true
            if (hold.need.input || hold.need.interruptsOthers) othersInterrupted = true
            consumeReset()
            if (preferredBy === hold) {
                preferredBy = null
                preferredPort = null
                val _ = runCatching { control.setPreferredInput(null) }
            }
            applyIoBuffer()
            quietAlerts.remove(hold)
            applyAlertPreference()
            if (holds.isNotEmpty()) {
                val _ = runCatching { apply(merge(holds.map { it.need })) }
                return@exclusive
            }
            val deactivates: Boolean = othersInterrupted || othersToResume
            if (deactivates && inBackground.value && !hold.need.input && !hold.need.resumesOthers) {
                endPending = true
            } else {
                endEpoch()
            }
        }
    }

    /** Restores what the epoch started with and deactivates where other apps are owed that. Call under [lock]. */
    private fun endEpoch() {
        restoreSaved()
        if (othersInterrupted || othersToResume) {
            val _ = runCatching {
                if (othersStopped && !othersToResume) control.deactivateQuietly() else control.deactivate()
            }
        }
        endPending = false
        othersToResume = false
        othersStopped = false
        othersInterrupted = false
    }

    private fun setPreferredInput(hold: Hold, port: String?) {
        lock.exclusive {
            if (hold !in holds) return@exclusive
            control.setPreferredInput(port)
            preferredBy = if (port != null) hold else null
            preferredPort = port
        }
    }

    private fun setQuietAlerts(hold: Hold, prefers: Boolean) {
        lock.exclusive {
            if (hold !in holds) return@exclusive
            consumeReset()
            if (prefers) quietAlerts.add(hold) else quietAlerts.remove(hold)
            applyAlertPreference()
        }
    }

    /** Sets or puts back the alert preference as the live holds ask. Call under [lock]. */
    private fun applyAlertPreference() {
        val before: Boolean? = alertsBefore
        if (quietAlerts.isNotEmpty() && before == null) {
            val _ = runCatching {
                alertsBefore = control.prefersNoSystemAlertInterruptions()
                control.setPrefersNoSystemAlertInterruptions(true)
            }
        } else if (quietAlerts.isEmpty() && before != null) {
            alertsBefore = null
            val _ = runCatching { control.setPrefersNoSystemAlertInterruptions(before) }
        }
    }

    private fun reactivate(hold: Hold, again: Boolean) {
        lock.exclusive {
            if (hold !in holds) return@exclusive
            consumeReset()
            // What the system changed by itself is not in `applied`.
            if (again) applied = null
            apply(merge(holds.map { it.need }))
            control.activate()
            // A reset of the media services took the preference with it.
            applyAlertPreference()
            if (preferredBy !== hold) return@exclusive
            try {
                control.setPreferredInput(preferredPort)
            } catch (refusal: Throwable) {
                preferredBy = null
                preferredPort = null
                val _ = runCatching { control.setPreferredInput(null) }
                throw refusal
            }
        }
    }

    /** Applies [target] unless it is what was last applied. Call under [lock]. */
    private fun apply(target: SessionConfiguration) {
        if (target == applied) return
        applied = null
        control.configure(target.category, target.mode, target.options)
        applied = target
    }

    /** Call under [lock]. */
    private fun applyIoBuffer() {
        val wanted: Double? = holds.mapNotNull { it.need.preferredIoBufferSeconds }.minOrNull()
        if (wanted == appliedIoBuffer) return
        appliedIoBuffer = wanted
        val _ = runCatching { control.setPreferredIoBufferDuration(wanted) }
    }

    /** Puts back what the epoch started with. Call under [lock]. */
    private fun restoreSaved() {
        val snapshot: SessionSnapshot = saved ?: return
        saved = null
        applied = null
        runCatching { control.restore(snapshot) }.onFailure { restoreFailures++ }
    }

    private fun consumeReset() {
        if (!resetPending.compareAndSet(expect = true, update = false)) return
        applied = null
        // The new session has its own defaults: nothing of the old one is left to put back.
        alertsBefore = null
    }

    // The coordinator lives as long as its center, so the observers are never removed. Each block
    // catches everything: an exception must not cross back into the notification center.
    private fun enteredForeground() {
        // Before the lock: a release that read the old value has left the epoch open for this to close.
        inBackground.value = false
        lock.exclusive {
            consumeReset()
            if (endPending && holds.isEmpty()) endEpoch()
        }
    }

    private fun observe(center: NSNotificationCenter) {
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, null) { _: NSNotification? ->
            inBackground.value = true
        }
        // Becoming active too: an application launched with scenes can read as in the background before it is shown.
        for (name in listOf(UIApplicationWillEnterForegroundNotification, UIApplicationDidBecomeActiveNotification)) {
            center.addObserverForName(name, null, null) { _: NSNotification? -> val _ = runCatching { enteredForeground() } }
        }
        center.addObserverForName(AVAudioSessionInterruptionNotification, null, null) { notification: NSNotification? ->
            val _ = runCatching { interruptionOf(notification)?.let { eventFlow.tryEmit(it) } }
        }
        center.addObserverForName(AVAudioSessionRouteChangeNotification, null, null) { notification: NSNotification? ->
            val _ = runCatching {
                val reason: NSNumber? = notification?.userInfo?.get(AVAudioSessionRouteChangeReasonKey) as? NSNumber
                val previous = notification?.userInfo?.get(AVAudioSessionRouteChangePreviousRouteKey)
                    as? AVAudioSessionRouteDescription
                val inputs: List<String> = previous?.inputs.orEmpty()
                    .mapNotNull { (it as? AVAudioSessionPortDescription)?.UID }
                eventFlow.tryEmit(AudioSessionEvent.RouteChanged(reason?.unsignedLongValue, inputs))
            }
        }
        center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, null, null) { _: NSNotification? ->
            val _ = runCatching {
                resetPending.value = true
                eventFlow.tryEmit(AudioSessionEvent.MediaServicesReset)
            }
        }
    }

    private fun interruptionOf(notification: NSNotification?): AudioSessionEvent? {
        val userInfo: Map<Any?, *> = notification?.userInfo ?: return null
        val type: NSNumber = userInfo[AVAudioSessionInterruptionTypeKey] as? NSNumber ?: return null
        if (type.unsignedLongValue == AVAudioSessionInterruptionTypeBegan) {
            // The reason key exists from iOS 14.5; the older one is deprecated since then.
            val reason: ULong? = (userInfo[AVAudioSessionInterruptionReasonKey] as? NSNumber)?.unsignedLongValue
            val suspended: NSNumber? = userInfo[AVAudioSessionInterruptionWasSuspendedKey] as? NSNumber
            return AudioSessionEvent.InterruptionBegan(
                wasSuspended = reason == AVAudioSessionInterruptionReasonAppWasSuspended ||
                    suspended?.boolValue == true,
                builtInMicMuted = reason == AVAudioSessionInterruptionReasonBuiltInMicMuted,
                routeDisconnected = reason == AVAudioSessionInterruptionReasonRouteDisconnected,
            )
        }
        val options: NSNumber? = userInfo[AVAudioSessionInterruptionOptionKey] as? NSNumber
        val bits: ULong = options?.unsignedLongValue ?: 0uL
        return AudioSessionEvent.InterruptionEnded(
            shouldResume = bits and AVAudioSessionInterruptionOptionShouldResume != 0uL,
        )
    }

    private inner class Hold(val need: AudioSessionNeed) : AudioSessionHold {
        override fun release() {
            release(this)
        }

        override fun reactivate() {
            reactivate(this, again = false)
        }

        override fun reconfigure() {
            reactivate(this, again = true)
        }

        override fun setPreferredInput(port: String?) {
            setPreferredInput(this, port)
        }

        override fun setPrefersNoSystemAlertInterruptions(prefers: Boolean) {
            setQuietAlerts(this, prefers)
        }
    }

    private companion object {
        const val EVENT_BUFFER: Int = 64
        const val REFUSAL_DOMAIN: String = "kmptoolkit"
        const val INPUT_ALREADY_HELD: Long = 1L
    }
}
