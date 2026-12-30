@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetooth
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetoothA2DP
import platform.AVFAudio.AVAudioSessionCategoryOptionDefaultToSpeaker
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonBuiltInMicMuted
import platform.AVFAudio.AVAudioSessionInterruptionReasonRouteDisconnected
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionWasSuspendedKey
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRouteChangePreviousRouteKey
import platform.AVFAudio.AVAudioSessionRouteDescription
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSEC_PER_SEC
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_t
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time

private const val HANG_BOUND_SECONDS: Long = 30L

/** A semaphore wait whose bound only turns a hang into a failure. */
private fun dispatch_semaphore_t.await(what: String) {
    val bound = dispatch_time(DISPATCH_TIME_NOW, HANG_BOUND_SECONDS * NSEC_PER_SEC.toLong())
    assertEquals(0L, dispatch_semaphore_wait(this, bound), "hang: $what")
}

private class FakeControl : AudioSessionControl {
    val log: MutableList<String> = mutableListOf()
    val configurations: MutableList<Triple<AudioSessionCategory, AudioSessionMode, AudioSessionOptions>> = mutableListOf()
    val restored: MutableList<SessionSnapshot> = mutableListOf()
    var current: SessionSnapshot = SessionSnapshot(category = "SoloAmbient", mode = "Default", options = 3uL)

    var refuseConfigure: Boolean = false
    var refuseActivate: Boolean = false
    var refuseRestore: Boolean = false
    var refusePreferredInput: Boolean = false

    // Gate of the interleaving tests: the first call named [parkAt] waits in it.
    var parkAt: String? = null
    val parked: dispatch_semaphore_t = dispatch_semaphore_create(0)
    val gate: dispatch_semaphore_t = dispatch_semaphore_create(0)

    /** Signalled when another caller got somewhere while the first one is parked. */
    val progressed: dispatch_semaphore_t = dispatch_semaphore_create(0)
    private var isParked: Boolean = false
    var overlapped: Boolean = false

    private fun record(call: String, detail: String = "") {
        if (isParked) {
            overlapped = true
            dispatch_semaphore_signal(progressed)
        }
        log.add(call + detail)
        if (parkAt == call) {
            parkAt = null
            isParked = true
            dispatch_semaphore_signal(parked)
            gate.await("the gate was not opened")
            isParked = false
        }
    }

    private fun refusal(stage: AudioSessionRefusedException.Stage): Nothing =
        throw AudioSessionRefusedException(stage, "fake", 7L, "refused by the fake")

    override fun snapshot(): SessionSnapshot {
        record("snapshot")
        return current
    }

    override fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions) {
        record("configure", " $category $mode")
        if (refuseConfigure) refusal(AudioSessionRefusedException.Stage.SET_CATEGORY)
        configurations.add(Triple(category, mode, options))
    }

    override fun activate() {
        record("activate")
        if (refuseActivate) refusal(AudioSessionRefusedException.Stage.ACTIVATE)
    }

    override fun deactivate() {
        record("deactivate")
    }

    var quietAlerts: Boolean = false

    override fun prefersNoSystemAlertInterruptions(): Boolean = quietAlerts

    override fun setPrefersNoSystemAlertInterruptions(prefers: Boolean) {
        quietAlerts = prefers
        record("alerts", " $prefers")
    }

    override fun deactivateQuietly() {
        record("deactivateQuietly")
    }

    override fun restore(snapshot: SessionSnapshot) {
        record("restore")
        if (refuseRestore) refusal(AudioSessionRefusedException.Stage.SET_CATEGORY)
        restored.add(snapshot)
    }

    override fun setPreferredInput(port: String?) {
        record("preferredInput", " $port")
        if (refusePreferredInput) refusal(AudioSessionRefusedException.Stage.PREFERRED_INPUT)
    }

    fun count(call: String): Int = log.count { it.substringBefore(' ') == call }
}

private class FakeInput(private val id: String) : AVAudioSessionPortDescription() {
    override fun UID(): String = id
}

private class FakeRoute(private val ids: List<String>) : AVAudioSessionRouteDescription() {
    override fun inputs(): List<*> = ids.map { FakeInput(it) }
}

class AudioSessionCoordinatorTest {

    @Test
    fun theIoCyclePutBack_isTheOneThatRanWhereTheAppSetNone() {
        assertEquals(0.02, ioBufferToRestore(preferred = 0.02, actual = 0.005))
        assertEquals(0.023, ioBufferToRestore(preferred = 0.0, actual = 0.023))
        assertNull(ioBufferToRestore(preferred = 0.0, actual = 0.0))
    }


    private val control = FakeControl()
    private val center = NSNotificationCenter()
    private var contended: Boolean = false
    private val coordinator = DefaultAudioSessionCoordinator(
        control,
        center,
        onContended = {
            contended = true
            dispatch_semaphore_signal(control.progressed)
        },
    )

    private fun recorder(
        mode: AudioSessionMode = AudioSessionMode.DEFAULT,
        options: AudioSessionOptions = AudioSessionOptions(),
    ) = AudioSessionNeed(input = true, mode = mode, options = options, owner = "recorder")

    private fun player(
        mode: AudioSessionMode = AudioSessionMode.DEFAULT,
        options: AudioSessionOptions = AudioSessionOptions(),
    ) = AudioSessionNeed(input = false, mode = mode, options = options, owner = "player")

    private fun interrupting() = AudioSessionNeed(
        input = false,
        mode = AudioSessionMode.DEFAULT,
        owner = "file",
        interruptsOthers = true,
    )

    private fun lastCategory(): AudioSessionCategory = control.configurations.last().first
    private fun lastMode(): AudioSessionMode = control.configurations.last().second
    private fun lastOptions(): AudioSessionOptions = control.configurations.last().third

    // --- counting ---

    @Test
    fun `a hold is counted and every acquire activates`() {
        coordinator.acquire(player())
        coordinator.acquire(player())

        assertEquals(2, coordinator.holdCount)
        assertEquals(2, control.count("activate"))
        assertEquals(1, control.count("configure"), "an unchanged configuration was set again")
    }

    @Test
    fun `releasing a hold twice gives it back once`() {
        val first = coordinator.acquire(recorder())
        coordinator.acquire(player())

        first.release()
        first.release()

        assertEquals(1, coordinator.holdCount)
    }

    @Test
    fun `a refused activation or category counts nothing`() {
        control.refuseActivate = true
        val activation = assertFailsWith<AudioSessionRefusedException> { coordinator.acquire(player()) }
        assertEquals(AudioSessionRefusedException.Stage.ACTIVATE, activation.stage)
        control.refuseActivate = false
        control.refuseConfigure = true
        val category = assertFailsWith<AudioSessionRefusedException> { coordinator.acquire(player()) }
        assertEquals(AudioSessionRefusedException.Stage.SET_CATEGORY, category.stage)

        assertEquals(0, coordinator.holdCount)
    }

    // --- category and mode ---

    @Test
    fun `a playback hold never downgrades the category while an input hold lives`() {
        coordinator.acquire(recorder())
        coordinator.acquire(player())

        assertEquals(AudioSessionCategory.PLAY_AND_RECORD, lastCategory())
        assertFalse(control.log.any { it.startsWith("configure PLAYBACK") })
    }

    @Test
    fun `an input hold raises the category of a playback hold`() {
        coordinator.acquire(player())
        coordinator.acquire(recorder())

        assertEquals(AudioSessionCategory.PLAY_AND_RECORD, lastCategory())
    }

    @Test
    fun `the mode is the most recent input hold's mode`() {
        coordinator.acquire(recorder(AudioSessionMode.MEASUREMENT))
        coordinator.acquire(player(AudioSessionMode.MOVIE_PLAYBACK))

        assertEquals(AudioSessionMode.MEASUREMENT, lastMode())
    }

    @Test
    fun `with no input hold the mode is the most recent playback hold's`() {
        coordinator.acquire(player(AudioSessionMode.DEFAULT))
        val video = coordinator.acquire(player(AudioSessionMode.MOVIE_PLAYBACK))
        assertEquals(AudioSessionMode.MOVIE_PLAYBACK, lastMode())

        video.release()
        assertEquals(AudioSessionMode.DEFAULT, lastMode())
    }

    // --- options ---

    @Test
    fun `options merge over one input and two playback holds for every flag and every combination`() {
        val flags: List<Pair<String, AudioSessionOptions>> = listOf(
            "bluetoothHfp" to AudioSessionOptions(bluetoothHfp = true),
            "bluetoothHighQualityRecording" to AudioSessionOptions(bluetoothHighQualityRecording = true),
            "bluetoothA2dp" to AudioSessionOptions(bluetoothA2dp = true),
            "defaultToSpeaker" to AudioSessionOptions(defaultToSpeaker = true),
            "mixWithOthers" to AudioSessionOptions(mixWithOthers = true),
        )
        val inputOnly: Set<String> = setOf("bluetoothHfp", "bluetoothHighQualityRecording")
        for ((name, set) in flags) {
            for (mask in 0..7) {
                fun optionsOf(bit: Int) = if (mask and bit != 0) set else AudioSessionOptions()
                val fake = FakeControl()
                val subject = newAudioSessionCoordinator(fake, NSNotificationCenter())
                subject.acquire(player(options = optionsOf(2)))
                subject.acquire(recorder(options = optionsOf(1)))
                subject.acquire(player(options = optionsOf(4)))

                val wanted: Boolean = if (name in inputOnly) mask and 1 != 0 else mask != 0
                val expected: AudioSessionOptions = if (wanted) set else AudioSessionOptions()
                assertEquals(expected, fake.configurations.last().third, "$name, holds mask $mask")
            }
        }
    }

    @Test
    fun `in playback only mix with others applies`() {
        coordinator.acquire(
            player(
                options = AudioSessionOptions(
                    bluetoothHfp = true,
                    bluetoothA2dp = true,
                    bluetoothHighQualityRecording = true,
                    defaultToSpeaker = true,
                    mixWithOthers = true,
                ),
            ),
        )

        assertEquals(AudioSessionOptions(mixWithOthers = true), lastOptions())
    }

    @Test
    fun `options map to the category option bits`() {
        val all = AudioSessionOptions(true, true, true, true, true)
        val known: ULong = AVAudioSessionCategoryOptionAllowBluetooth or AVAudioSessionCategoryOptionAllowBluetoothA2DP or
            AVAudioSessionCategoryOptionDefaultToSpeaker or AVAudioSessionCategoryOptionMixWithOthers

        assertEquals(known, all.toCategoryOptionBits(highQualityAvailable = false))
        assertEquals(known or 0x80000uL, all.toCategoryOptionBits(highQualityAvailable = true))
        assertEquals(0uL, AudioSessionOptions().toCategoryOptionBits(highQualityAvailable = true))
    }

    // --- release ---

    @Test
    fun `releasing the input hold under a playback hold switches to playback without deactivating`() {
        val input = coordinator.acquire(recorder())
        coordinator.acquire(player())

        input.release()

        assertEquals(AudioSessionCategory.PLAYBACK, lastCategory())
        assertEquals(0, control.count("deactivate"))
    }

    @Test
    fun `a refused reconfiguration on release does not throw and is retried by the next acquire`() {
        val input = coordinator.acquire(recorder())
        coordinator.acquire(player())
        control.refuseConfigure = true

        input.release()

        assertEquals(1, coordinator.holdCount)
        control.refuseConfigure = false
        coordinator.acquire(player())
        assertEquals(AudioSessionCategory.PLAYBACK, lastCategory())
    }

    @Test
    fun `an epoch of players only never deactivates`() {
        val first = coordinator.acquire(player())
        val second = coordinator.acquire(player())

        first.release()
        second.release()

        assertEquals(0, control.count("deactivate"))
    }

    @Test
    fun `an input hold released last deactivates once after restoring`() {
        coordinator.acquire(recorder()).release()

        assertEquals(1, control.count("deactivate"))
        assertEquals(listOf("restore", "deactivate"), control.log.takeLast(2))
    }

    @Test
    fun `what a recording interrupted is given back when the playback hold that outlives it goes`() {
        val input = coordinator.acquire(recorder())
        val playback = coordinator.acquire(player())

        input.release()
        assertEquals(0, control.count("deactivate"))
        playback.release()

        assertEquals(1, control.count("deactivate"))
        assertEquals(listOf("restore", "deactivate"), control.log.takeLast(2))
        coordinator.acquire(player()).release()
        assertEquals(1, control.count("deactivate"), "the next epoch inherited the recording")
    }

    @Test
    fun `a player that interrupted others gives them back and a mixing one does not deactivate`() {
        coordinator.acquire(interrupting()).release()
        assertEquals(1, control.count("deactivate"))

        coordinator.acquire(player(options = AudioSessionOptions(mixWithOthers = true))).release()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `a wish to leave others stopped outweighs an interrupting player in either order`() {
        val stopping = AudioSessionNeed(
            input = false,
            mode = AudioSessionMode.DEFAULT,
            owner = "live",
            leavesOthersStopped = true,
        )
        val first = coordinator.acquire(stopping)
        val second = coordinator.acquire(interrupting())
        first.release()
        second.release()
        val third = coordinator.acquire(interrupting())
        val fourth = coordinator.acquire(stopping)
        third.release()
        fourth.release()

        assertEquals(2, control.count("deactivateQuietly"))
        assertEquals(0, control.count("deactivate"))
    }

    @Test
    fun `a recording that leaves others stopped is not overruled by a player that follows it`() {
        val input = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "rec", leavesOthersStopped = true),
        )
        val playback = coordinator.acquire(interrupting())
        input.release()
        playback.release()

        assertEquals(1, control.count("deactivateQuietly"))
        assertEquals(0, control.count("deactivate"))
    }

    @Test
    fun `an input hold released last after a playback hold deactivates once`() {
        val playback = coordinator.acquire(player())
        val input = coordinator.acquire(recorder())

        playback.release()
        input.release()

        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `a hold that leaves others stopped makes the deactivation silent unless someone resumes them`() {
        coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "rec", leavesOthersStopped = true),
        ).release()
        assertEquals(1, control.count("deactivateQuietly"))
        assertEquals(0, control.count("deactivate"))

        val stopping = coordinator.acquire(
            AudioSessionNeed(input = true, mode = AudioSessionMode.DEFAULT, owner = "rec", leavesOthersStopped = true),
        )
        val resuming = coordinator.acquire(
            AudioSessionNeed(input = false, mode = AudioSessionMode.DEFAULT, owner = "player", resumesOthers = true),
        )
        stopping.release()
        resuming.release()
        assertEquals(1, control.count("deactivateQuietly"))
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `a playback hold that resumes others deactivates once the last hold of its epoch is released`() {
        val asking = coordinator.acquire(
            AudioSessionNeed(input = false, mode = AudioSessionMode.DEFAULT, owner = "player", resumesOthers = true),
        )
        val playback = coordinator.acquire(player())

        asking.release()
        assertEquals(0, control.count("deactivate"))
        playback.release()
        assertEquals(1, control.count("deactivate"))

        coordinator.acquire(player()).release()
        assertEquals(1, control.count("deactivate"))
    }

    // --- the background ---

    private fun toBackground() = center.postNotificationName(UIApplicationDidEnterBackgroundNotification, null)
    private fun toForeground() = center.postNotificationName(UIApplicationWillEnterForegroundNotification, null)

    @Test
    fun `a player let go in the background keeps the session until the app comes back`() {
        val playback = coordinator.acquire(interrupting())
        toBackground()

        playback.release()
        assertEquals(0, control.count("restore"))
        assertEquals(0, control.count("deactivate"))
        toForeground()

        assertEquals(listOf("restore", "deactivate"), control.log.takeLast(2))
        toForeground()
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `the next track in the background takes over the open session`() {
        val first = coordinator.acquire(interrupting())
        toBackground()
        first.release()

        val second = coordinator.acquire(interrupting())
        assertEquals(1, control.count("snapshot"), "what the app had before was overwritten")
        second.release()
        toForeground()

        assertEquals(1, control.count("restore"))
        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `a session left open is closed by a later release in the foreground and not while a hold lives`() {
        val first = coordinator.acquire(interrupting())
        toBackground()
        first.release()
        val second = coordinator.acquire(interrupting())
        toForeground()
        assertEquals(0, control.count("deactivate"), "a hold is live")

        second.release()

        assertEquals(1, control.count("deactivate"))
    }

    @Test
    fun `a recording and a holder that lowered others let go at once in the background`() {
        toBackground()

        coordinator.acquire(recorder()).release()
        assertEquals(1, control.count("deactivate"))
        coordinator.acquire(
            AudioSessionNeed(input = false, mode = AudioSessionMode.DEFAULT, owner = "duck", resumesOthers = true),
        ).release()

        assertEquals(2, control.count("deactivate"))
    }

    @Test
    fun `a refused acquire leaves the session that the background left open`() {
        val first = coordinator.acquire(interrupting())
        toBackground()
        first.release()
        control.refuseActivate = true

        assertFailsWith<AudioSessionRefusedException> { coordinator.acquire(interrupting()) }
        assertEquals(0, control.count("restore"))
        toForeground()

        assertEquals(1, control.count("restore"))
    }

    @Test
    fun `a coordinator made while the app is in the background keeps the session until it is shown`() {
        for (shown in listOf(UIApplicationWillEnterForegroundNotification, UIApplicationDidBecomeActiveNotification)) {
            val control = FakeControl()
            val late = DefaultAudioSessionCoordinator(control, center, startsInBackground = { true })

            late.acquire(interrupting()).release()
            assertEquals(0, control.count("deactivate"), "$shown")
            center.postNotificationName(shown, null)

            assertEquals(1, control.count("deactivate"), "$shown")
        }
    }

    @Test
    fun `a process with no application to ask counts as in the foreground`() {
        assertFalse(isApplicationInBackground())
    }

    // --- the preference for no system alerts ---

    @Test
    fun `the alert preference is set while a hold asks and then put back`() {
        val input = coordinator.acquire(recorder())
        val playback = coordinator.acquire(player())

        input.setPrefersNoSystemAlertInterruptions(true)
        playback.setPrefersNoSystemAlertInterruptions(true)
        input.setPrefersNoSystemAlertInterruptions(false)
        assertTrue(control.quietAlerts, "the other hold still asks")
        playback.release()

        assertFalse(control.quietAlerts)
        assertEquals(listOf("alerts true", "alerts false"), control.log.filter { it.startsWith("alerts") })
    }

    @Test
    fun `the value the app had is put back and a released hold asks for nothing`() {
        control.quietAlerts = true
        val input = coordinator.acquire(recorder())

        input.setPrefersNoSystemAlertInterruptions(true)
        input.release()
        input.setPrefersNoSystemAlertInterruptions(false)

        assertTrue(control.quietAlerts)
        assertEquals(listOf("alerts true", "alerts true"), control.log.filter { it.startsWith("alerts") })
    }

    @Test
    fun `after a media services reset the preference is set again and nothing stale is put back`() {
        control.quietAlerts = true
        val input = coordinator.acquire(recorder())
        input.setPrefersNoSystemAlertInterruptions(true)

        center.postNotificationName(AVAudioSessionMediaServicesWereResetNotification, null, null)
        control.quietAlerts = false
        input.reactivate()
        assertTrue(control.quietAlerts)
        input.release()

        assertFalse(control.quietAlerts)
    }

    // --- restore ---

    @Test
    fun `the configuration before the epoch is saved once and restored once at the last release`() {
        val before = control.current
        val input = coordinator.acquire(recorder())
        control.current = SessionSnapshot("PlayAndRecord", "Default", 0uL)
        val playback = coordinator.acquire(player())
        input.release()
        assertEquals(0, control.count("restore"), "restored while a hold lives")

        playback.release()

        assertEquals(1, control.count("snapshot"))
        assertEquals(listOf(before), control.restored)
    }

    @Test
    fun `a new epoch saves again and sets its configuration again`() {
        coordinator.acquire(player()).release()
        coordinator.acquire(player())

        assertEquals(2, control.count("snapshot"))
        assertEquals(2, control.count("configure"))
    }

    @Test
    fun `a refused restore is swallowed and counted and the input hold still deactivates`() {
        control.refuseRestore = true

        coordinator.acquire(recorder()).release()

        assertEquals(1, coordinator.restoreFailureCount)
        assertEquals(1, control.count("deactivate"))
        assertEquals(0, coordinator.holdCount)
    }

    @Test
    fun `a refused first acquire restores what it may have changed`() {
        control.refuseActivate = true

        assertFailsWith<AudioSessionRefusedException> { coordinator.acquire(recorder()) }

        assertEquals(listOf(control.current), control.restored)
        assertEquals(0, control.count("deactivate"))
    }

    @Test
    fun `a refused acquire reapplies what the live holds need`() {
        coordinator.acquire(player(AudioSessionMode.MOVIE_PLAYBACK))
        control.refuseActivate = true

        assertFailsWith<AudioSessionRefusedException> { coordinator.acquire(recorder()) }

        assertEquals(1, coordinator.holdCount)
        assertEquals(AudioSessionCategory.PLAYBACK, lastCategory())
        assertEquals(AudioSessionMode.MOVIE_PLAYBACK, lastMode())
        assertEquals(0, control.count("restore"))
    }

    // --- single input ---

    @Test
    fun `a second input hold is refused without touching the session`() {
        coordinator.acquire(recorder())
        val calls: Int = control.log.size

        val refusal = assertFailsWith<AudioSessionRefusedException> { coordinator.acquire(recorder()) }

        assertEquals(AudioSessionRefusedException.Stage.SET_CATEGORY, refusal.stage)
        assertEquals("kmptoolkit", refusal.errorDomain)
        assertEquals(1L, refusal.errorCode)
        assertEquals(calls, control.log.size)
        assertEquals(1, coordinator.holdCount)
    }

    // --- reactivation ---

    @Test
    fun `reactivating activates again without a new epoch and sets the hold's preferred input again`() {
        val input = coordinator.acquire(recorder())
        input.setPreferredInput("mic-1")
        control.log.clear()

        input.reactivate()

        assertEquals(listOf("activate", "preferredInput mic-1"), control.log)
        assertEquals(1, coordinator.holdCount)
    }

    @Test
    fun `reactivating after a media services reset sets the configuration again`() {
        val playback = coordinator.acquire(player())
        center.postNotificationName(AVAudioSessionMediaServicesWereResetNotification, null)
        control.log.clear()

        playback.reactivate()

        assertEquals(listOf("configure PLAYBACK DEFAULT", "activate"), control.log)
    }

    @Test
    fun `a refused reactivation keeps the hold and a released hold reactivates nothing`() {
        val input = coordinator.acquire(recorder())
        control.refuseActivate = true

        assertFailsWith<AudioSessionRefusedException> { input.reactivate() }
        assertEquals(1, coordinator.holdCount)

        control.refuseActivate = false
        input.release()
        control.log.clear()
        input.reactivate()

        assertEquals(emptyList<String>(), control.log)
    }

    @Test
    fun `a preferred input refused on reactivation is dropped and the session stays active`() {
        val input = coordinator.acquire(recorder())
        input.setPreferredInput("mic-1")
        control.refusePreferredInput = true
        control.log.clear()

        val refusal = assertFailsWith<AudioSessionRefusedException> { input.reactivate() }

        assertEquals(AudioSessionRefusedException.Stage.PREFERRED_INPUT, refusal.stage)
        assertEquals(listOf("activate", "preferredInput mic-1", "preferredInput null"), control.log)
        control.log.clear()
        input.reactivate()
        input.release()
        assertEquals(0, control.count("preferredInput"), "the dropped preference was set or cleared again")
    }

    // --- media services reset ---

    @Test
    fun `after a media services reset the next acquire sets an unchanged configuration again`() {
        coordinator.acquire(player())

        center.postNotificationName(AVAudioSessionMediaServicesWereResetNotification, null)
        coordinator.acquire(player())

        assertEquals(2, control.count("configure"))
    }

    // --- preferred input ---

    @Test
    fun `a preferred input is cleared when the hold that set it is released`() {
        val input = coordinator.acquire(recorder())
        coordinator.acquire(player())

        input.setPreferredInput("mic-1")
        input.release()

        assertEquals(
            listOf("preferredInput mic-1", "preferredInput null"),
            control.log.filter { it.startsWith("preferredInput") },
        )
    }

    @Test
    fun `a hold that set no preferred input clears none and a released hold sets none`() {
        val playback = coordinator.acquire(player())
        playback.release()

        playback.setPreferredInput("mic-1")

        assertEquals(0, control.count("preferredInput"))
    }

    @Test
    fun `a refused preferred input is thrown and nothing is cleared for it later`() {
        val input = coordinator.acquire(recorder())
        control.refusePreferredInput = true

        val refusal = assertFailsWith<AudioSessionRefusedException> { input.setPreferredInput("mic-1") }
        input.release()

        assertEquals(AudioSessionRefusedException.Stage.PREFERRED_INPUT, refusal.stage)
        assertEquals(1, control.count("preferredInput"))
    }

    // --- events ---

    @Test
    fun `system events are published in order whether posted with no object or with the session`() = runTest {
        val received: MutableList<AudioSessionEvent> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { coordinator.events.collect { received.add(it) } }

        for (sender in listOf<Any?>(null, AVAudioSession.sharedInstance())) {
            received.clear()
            center.postNotificationName(
                AVAudioSessionInterruptionNotification,
                sender,
                mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeBegan),
            )
            center.postNotificationName(
                AVAudioSessionInterruptionNotification,
                sender,
                mapOf<Any?, Any>(
                    AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeEnded,
                    AVAudioSessionInterruptionOptionKey to AVAudioSessionInterruptionOptionShouldResume,
                ),
            )
            center.postNotificationName(
                AVAudioSessionRouteChangeNotification,
                sender,
                mapOf<Any?, Any>(AVAudioSessionRouteChangeReasonKey to 2uL),
            )
            center.postNotificationName(AVAudioSessionMediaServicesWereResetNotification, sender)

            assertEquals(
                listOf(
                    AudioSessionEvent.InterruptionBegan(wasSuspended = false),
                    AudioSessionEvent.InterruptionEnded(shouldResume = true),
                    AudioSessionEvent.RouteChanged(2uL),
                    AudioSessionEvent.MediaServicesReset,
                ),
                received,
                "sender $sender",
            )
        }
    }

    @Test
    fun `an event carries what the system said and nothing it did not say`() = runTest {
        val received: MutableList<AudioSessionEvent> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { coordinator.events.collect { received.add(it) } }

        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(
                AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeBegan,
                AVAudioSessionInterruptionWasSuspendedKey to true,
            ),
        )
        center.postNotificationName(
            AVAudioSessionInterruptionNotification,
            null,
            mapOf<Any?, Any>(AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeEnded),
        )
        center.postNotificationName(AVAudioSessionRouteChangeNotification, null)

        assertEquals(
            listOf(
                AudioSessionEvent.InterruptionBegan(wasSuspended = true),
                AudioSessionEvent.InterruptionEnded(shouldResume = false),
                AudioSessionEvent.RouteChanged(reason = null),
            ),
            received,
        )
    }

    @Test
    fun `an interruption says why where the system does`() = runTest {
        val received: MutableList<AudioSessionEvent> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { coordinator.events.collect { received.add(it) } }

        for (reason in listOf(
            AVAudioSessionInterruptionReasonRouteDisconnected,
            AVAudioSessionInterruptionReasonBuiltInMicMuted,
        )) {
            center.postNotificationName(
                AVAudioSessionInterruptionNotification,
                null,
                mapOf<Any?, Any>(
                    AVAudioSessionInterruptionTypeKey to AVAudioSessionInterruptionTypeBegan,
                    AVAudioSessionInterruptionReasonKey to reason,
                ),
            )
        }

        assertEquals(
            listOf<AudioSessionEvent>(
                AudioSessionEvent.InterruptionBegan(false, false, routeDisconnected = true),
                AudioSessionEvent.InterruptionBegan(false, builtInMicMuted = true),
            ),
            received,
        )
    }

    @Test
    fun `a route change carries the port ids of the previous inputs`() = runTest {
        val received: MutableList<AudioSessionEvent> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { coordinator.events.collect { received.add(it) } }

        center.postNotificationName(
            AVAudioSessionRouteChangeNotification,
            null,
            mapOf<Any?, Any>(AVAudioSessionRouteChangePreviousRouteKey to FakeRoute(listOf("mic-1", "mic-2"))),
        )

        assertEquals(listOf<AudioSessionEvent>(AudioSessionEvent.RouteChanged(null, listOf("mic-1", "mic-2"))), received)
    }

    // --- interleavings ---

    @Test
    fun `an acquire waits while another acquire is applying its configuration`() {
        interleave(
            parkAt = "configure",
            first = { coordinator.acquire(player()) },
            second = { coordinator.acquire(recorder()) },
        )

        assertEquals(2, coordinator.holdCount)
        assertEquals(AudioSessionCategory.PLAY_AND_RECORD, lastCategory())
    }

    @Test
    fun `an acquire waits while the last release is deactivating`() {
        val input = coordinator.acquire(recorder())
        control.log.clear()

        interleave(
            parkAt = "deactivate",
            first = { input.release() },
            second = { coordinator.acquire(player()) },
        )

        assertEquals(
            listOf("restore", "deactivate", "snapshot", "configure PLAYBACK DEFAULT", "activate"),
            control.log,
        )
        assertEquals(1, coordinator.holdCount)
    }

    @Test
    fun `a release waits while an acquire is activating`() {
        val input = coordinator.acquire(recorder())
        control.log.clear()

        interleave(
            parkAt = "activate",
            first = { coordinator.acquire(player()) },
            second = { input.release() },
        )

        assertEquals(listOf("activate", "configure PLAYBACK DEFAULT"), control.log)
        assertEquals(1, coordinator.holdCount)
    }

    /**
     * Runs [first] until its platform call [parkAt], then starts [second] and waits until it either finds
     * the lock taken or reaches the platform; the latter fails the test.
     */
    private fun interleave(parkAt: String, first: () -> Unit, second: () -> Unit) {
        val firstDone: dispatch_semaphore_t = dispatch_semaphore_create(0)
        val secondDone: dispatch_semaphore_t = dispatch_semaphore_create(0)
        var firstResult: Result<Unit>? = null
        var secondResult: Result<Unit>? = null
        control.parkAt = parkAt

        dispatch_async(dispatch_get_global_queue(0, 0u)) {
            firstResult = runCatching { first() }
            dispatch_semaphore_signal(firstDone)
        }
        control.parked.await("the first caller did not reach $parkAt")
        dispatch_async(dispatch_get_global_queue(0, 0u)) {
            secondResult = runCatching { second() }
            dispatch_semaphore_signal(secondDone)
        }
        control.progressed.await("the second caller neither blocked nor reached the platform")
        val blocked: Boolean = contended && !control.overlapped
        dispatch_semaphore_signal(control.gate)
        firstDone.await("the first caller did not return")
        secondDone.await("the second caller did not return")

        firstResult?.getOrThrow()
        secondResult?.getOrThrow()
        assertTrue(blocked, "the second caller entered the platform while the first one was in it")
    }
}
