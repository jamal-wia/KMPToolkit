package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlin.time.Duration

/**
 * What a ringing alarm shows. Every string is supplied by the app, already localized.
 *
 * @param title the alarm's title.
 * @param stopLabel text of the stop button. iOS uses it on 26.0 only; later versions draw their own.
 * @param body a second line of text. Android only: AlarmKit has no body.
 * @param snooze the snooze button and its duration; null offers no snooze.
 * @param tintArgb accent colour as `0xAARRGGBB`; null keeps the platform's.
 * @param soundFileName iOS: a sound file bundled with the app; null is the system sound. Android
 *   sounds are chosen in the Android options.
 * @param platform options only one platform can act on, built in platform code.
 */
public data class RingPresentation(
    val title: String,
    val stopLabel: String,
    val body: String? = null,
    val snooze: RingSnooze? = null,
    val tintArgb: Int? = null,
    val soundFileName: String? = null,
    val platform: RingPlatformOptions? = null,
)

/**
 * The snooze offered by a ringing alarm.
 *
 * @param label text of the snooze button.
 * @param duration how long after the press the alarm rings again; positive and finite.
 */
public data class RingSnooze(
    val label: String,
    val duration: Duration,
) {
    init {
        require(duration.isPositive() && duration.isFinite()) {
            "RingSnooze.duration must be positive and finite, was $duration."
        }
    }
}

/**
 * Presentation options of one platform. The implementations are types of this module; a platform
 * ignores options that are not its own. An implementation of an app's own would be ignored, so
 * implementing it requires opting in to [ToolkitInheritanceApi].
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface RingPlatformOptions
