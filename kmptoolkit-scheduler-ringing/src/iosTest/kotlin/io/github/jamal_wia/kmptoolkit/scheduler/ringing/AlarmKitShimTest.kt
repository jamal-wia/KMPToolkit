@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim.KMPTAlarmKitBridge
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSJSONSerialization
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding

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
        darkButtonText = false,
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
        val json: Map<*, *> = described(request.copy(soundFileName = "shim-sound.caf")) ?: return

        val alert: Map<*, *> = json.at("presentation", "alert")
        assertEquals("shim-title", alert.at("title").text())
        assertEquals("shim-snooze", alert.at("secondaryButton", "text").text())
        assertEquals("zzz", alert.at("secondaryButton")["systemImageName"])
        assertEquals(setOf<Any?>("countdown"), alert.at("secondaryButtonBehavior").keys)
        assertEquals("shim-countdown", json.at("presentation", "countdown", "title").text())
        assertEquals("shim-pause", json.at("presentation", "countdown", "pauseButton", "text").text())
        assertEquals("shim-paused", json.at("presentation", "paused", "title").text())
        assertEquals("shim-resume", json.at("presentation", "paused", "resumeButton", "text").text())
        val duration: Map<*, *> = json.at("countdownDuration")
        assertEquals(120, duration.int("preAlert"))
        assertEquals(540, duration.int("postAlert"))
        val relative: Map<*, *> = json.at("schedule", "relative", "_0")
        assertEquals(listOf("mon", "fri"), relative.at("repeats", "weekly")["_0"])
        assertEquals(7, relative.at("time").int("hour"))
        assertEquals(30, relative.at("time").int("minute"))
        assertEquals(listOf(0x11, 0x22, 0x33, 0xFF), (json["tint"] as List<*>).map { (it as NSNumber).intValue })
        assertContains(json["sound"] as String, "shim-sound.caf")
        assertEquals("v", json.at("metadata", "values")["k"])
    }

    @Test
    fun aFixedStopOnlyRequestHasItsDateAndNoCountdown() {
        val json: Map<*, *> = described(
            request.copy(
                schedule = AlarmKitSchedule.Fixed(1_700_000_000_000),
                secondary = null,
                preAlertSeconds = null,
                postAlertSeconds = null,
                countdownTitle = null,
                pause = null,
            ),
        ) ?: return

        assertEquals(1_700_000_000, json.at("schedule", "fixed").int("_0"))
        assertFalse(json["countdownDuration"] is Map<*, *>)
        val presentation: Map<*, *> = json.at("presentation")
        assertNull(presentation["countdown"])
        assertNull(presentation["paused"])
        assertNull(presentation.at("alert")["secondaryButton"])
    }

    @Test
    fun aCustomButtonAStringCatalogTitleAndATimeOfDayMap() {
        val json: Map<*, *> = described(
            request.copy(
                schedule = AlarmKitSchedule.Daytime(23, 5),
                localizedTitle = AlarmKitLocalizedText("shim.key", "ShimTable"),
                secondary = SecondaryButton("shim-open", "arrow.up", "not cast by describe"),
            ),
        ) ?: return

        val alert: Map<*, *> = json.at("presentation", "alert")
        assertEquals("shim.key", alert.at("title")["key"])
        assertContains(alert.at("title")["table"].toString(), "ShimTable")
        assertEquals(setOf<Any?>("custom"), alert.at("secondaryButtonBehavior").keys)
        assertEquals("arrow.up", alert.at("secondaryButton")["systemImageName"])
        assertEquals(setOf<Any?>("never"), json.at("schedule", "relative", "_0", "repeats").keys)
    }

    @Test
    fun theButtonTextColourFollowsTheRequest() {
        fun colour(dark: Boolean): Any? = described(request.copy(darkButtonText = dark))
            ?.at("presentation", "alert", "secondaryButton")
            ?.get("textColor")
        if (!KMPTAlarmKitBridge.isSupported()) return

        assertNotEquals(checkNotNull(colour(dark = false)), colour(dark = true))
    }

    /** The shim's JSON of a request, or null on an iOS without AlarmKit. */
    private fun described(request: AlarmKitRequest): Map<*, *>? {
        val json: String? = KMPTAlarmKitBridge.describe(specOf(request))
        if (!KMPTAlarmKitBridge.isSupported()) {
            assertNull(json)
            return null
        }
        val data = checkNotNull(NSString.create(string = checkNotNull(json)).dataUsingEncoding(NSUTF8StringEncoding))
        return NSJSONSerialization.JSONObjectWithData(data, 0u, null) as Map<*, *>
    }

    private fun Map<*, *>.at(vararg path: String): Map<*, *> =
        path.fold(this) { map, key -> checkNotNull(map[key] as? Map<*, *>) { "no object at $key in $map" } }

    private fun Map<*, *>.int(key: String): Int = (this[key] as NSNumber).intValue

    /** The literal inside a `LocalizedStringResource` made by interpolation. */
    private fun Map<*, *>.text(): Any? {
        val argument = (at("defaultValue")["arguments"] as List<*>).single() as Map<*, *>
        return argument.at("string")["_0"]
    }
}
