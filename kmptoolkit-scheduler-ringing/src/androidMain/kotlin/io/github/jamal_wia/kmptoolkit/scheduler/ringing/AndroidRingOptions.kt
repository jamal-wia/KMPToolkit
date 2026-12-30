package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.PendingIntent
import android.net.Uri
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlin.time.Duration

/**
 * How one alarm rings on Android. Pass it as [RingPresentation.platform]; an alarm without it rings
 * with these defaults.
 *
 * @param sound what plays, looping, as alarm audio at the user's alarm volume.
 * @param fadeIn how long the sound takes to reach full volume; zero starts at full volume. It changes
 *   only the volume of this sound, never the user's alarm volume.
 * @param vibration how the device vibrates.
 * @param screen what takes over the screen. Android shows it over the lock screen or an idle device;
 *   while the device is in use it shows a heads-up notification instead.
 * @param limit what happens when nobody answers; null rings until stopped.
 */
@OptIn(ToolkitInheritanceApi::class)
public data class AndroidRingOptions(
    val sound: RingSound = RingSound.SystemAlarm,
    val fadeIn: Duration = Duration.ZERO,
    val vibration: RingVibration = RingVibration.Default,
    val screen: RingScreen = RingScreen.BuiltIn,
    val limit: RingLimit? = null,
) : RingPlatformOptions {
    init {
        require(!fadeIn.isNegative() && fadeIn.isFinite()) {
            "AndroidRingOptions.fadeIn must be finite and not negative, was $fadeIn."
        }
    }
}

/**
 * The sound of a ringing alarm. A sound that cannot be played is replaced by the system alarm, then
 * the ringtone, then a generated tone.
 */
public sealed interface RingSound {

    /** The user's default alarm sound. */
    public data object SystemAlarm : RingSound

    /** A sound of the app's choice: a resource, a file or a content [Uri] the app can read. */
    public data class FromUri(val uri: Uri) : RingSound

    /** No sound. An older alarm that has one is still heard. */
    public data object Silent : RingSound
}

/** The vibration of a ringing alarm. */
public sealed interface RingVibration {

    /** A plain repeating pulse. */
    public data object Default : RingVibration

    /**
     * A pattern of the app's own, repeated from its start.
     *
     * @param timingsMillis alternating durations in milliseconds, the first one a pause: off, on, off,
     *   on. None negative, and at least one "on" longer than zero.
     */
    public data class Pattern(val timingsMillis: List<Long>) : RingVibration {
        init {
            require(timingsMillis.all { it >= 0L }) { "RingVibration.Pattern timings must not be negative." }
            require(timingsMillis.filterIndexed { index, _ -> index % 2 == 1 }.any { it > 0L }) {
                "RingVibration.Pattern needs a vibrating part, was $timingsMillis."
            }
        }
    }

    /** No vibration. An older alarm that vibrates still does. */
    public data object None : RingVibration
}

/** What takes over the screen when an alarm rings. */
public sealed interface RingScreen {

    /**
     * The library's own ringing screen: the time, the title, the body and the stop and snooze buttons
     * of the [RingPresentation], over the lock screen, the display turned on. The buttons take
     * [RingPresentation.tintArgb]; an app changes the rest by defining the style
     * `KMPToolkitRingingScreen` in its resources. With a blank [RingPresentation.stopLabel] a touch of
     * the screen stops. Leaving the screen does not stop the alarm.
     */
    public data object BuiltIn : RingScreen

    /**
     * A screen of the app.
     *
     * @param intent opened as the notification's full-screen and content intent; an activity. It
     *   draws from [AndroidAlarmRinging.ringing] and answers with `stop` and `snooze`.
     */
    public data class Custom(val intent: PendingIntent) : RingScreen

    /** No screen: the notification only. */
    public data object None : RingScreen
}

/**
 * What happens to an alarm nobody answers.
 *
 * @param after how long it rings; positive and finite. A ring resumed after its process was killed
 *   starts it again.
 * @param action what then happens. [RingLimitAction.Snooze] on an alarm without a snooze stops it.
 */
public data class RingLimit(
    val after: Duration,
    val action: RingLimitAction = RingLimitAction.Stop,
) {
    init {
        require(after.isPositive() && after.isFinite()) { "RingLimit.after must be positive and finite, was $after." }
    }
}

/** What a passed [RingLimit] does. */
public enum class RingLimitAction {
    /** The ringing ends. */
    Stop,

    /** The alarm is snoozed. A snooze that cannot be armed keeps it ringing for another period. */
    Snooze,
}
