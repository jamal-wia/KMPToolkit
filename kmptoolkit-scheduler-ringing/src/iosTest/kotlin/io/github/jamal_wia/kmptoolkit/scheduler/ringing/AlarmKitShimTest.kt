@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim.KMPTAlarmKitBridge
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * The embedded Swift: it links into the test binary, and maps a request to the AlarmKit values, compared
 * as their JSON. The mapping exists from iOS 26; on an older simulator only the refusals are checked.
 */
class AlarmKitShimTest {

    private val request: AlarmKitRequest = AlarmKitRequest(
        schedule = AlarmKitSchedule.Daytime(7, 30, setOf(AlarmKitWeekday.Friday, AlarmKitWeekday.Monday)),
        title = "shim-title",
        localizedTitle = null,
        stopLabel = "shim-stop",
        secondary = SecondaryButton("shim-snooze", "zzz", null),
        preAlertSeconds = 120.0,
        postAlertSeconds = 540.0,
        countdownTitle = "shim-countdown",
        pause = AlarmKitPause("shim-pause", "shim-paused", "shim-resume"),
        tintArgb = 0xFF112233.toInt(),
        soundFileName = null,
        metadata = mapOf("k" to "v"),
        stopIntent = null,
    )

    @Test
    fun aValueThatIsNotAnIntentIsNotOne() {
        assertFalse(KMPTAlarmKitBridge.isLiveActivityIntent("text"))
    }

    @Test
    fun aRequestMapsToTheAlarmKitValues() {
        val json: String? = KMPTAlarmKitBridge.describe(specOf(request))
        if (!KMPTAlarmKitBridge.isSupported()) {
            assertFalse(json != null)
            return
        }
        checkNotNull(json)
        listOf(
            "shim-title", "shim-snooze", "shim-countdown", "shim-pause", "shim-paused", "shim-resume",
            "countdown", "[\"mon\",\"fri\"]", "\"hour\":7", "\"minute\":30", "\"preAlert\":120", "\"postAlert\":540",
        ).forEach { assertContains(json, it) }
    }

    @Test
    fun aFixedStopOnlyRequestHasNoCountdown() {
        if (!KMPTAlarmKitBridge.isSupported()) return
        val json: String = checkNotNull(
            KMPTAlarmKitBridge.describe(
                specOf(
                    request.copy(
                        schedule = AlarmKitSchedule.Fixed(1_700_000_000_000),
                        secondary = null,
                        preAlertSeconds = null,
                        postAlertSeconds = null,
                        countdownTitle = null,
                        pause = null,
                    ),
                ),
            ),
        )
        assertContains(json, "\"countdownDuration\":null")
        assertContains(json, "fixed")
        assertFalse("shim-countdown" in json)
    }
}
