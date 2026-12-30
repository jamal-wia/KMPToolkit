@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeRoutes : RoutePlatform {
    var connected: CallHeadset = CallHeadset.NONE
    var refuse: Boolean = false
    var refusedTargets: Set<RouteTarget> = emptySet()
    var requests: Int = 0
    val routed: MutableList<RouteTarget> = mutableListOf()
    var change: (() -> Unit)? = null

    /** What is connected once Bluetooth is left aside. */
    var besidesBluetooth: CallHeadset = CallHeadset.NONE

    /** An LE headset is connected: the system routes a call to it. */
    var leHeadset: Boolean = false

    override fun headset(classic: Boolean, le: Boolean): CallHeadset = when {
        leHeadset && le -> CallHeadset.SYSTEM_ROUTED
        classic -> connected
        else -> besidesBluetooth
    }

    override fun route(target: RouteTarget): AutoCloseable? {
        if (refuse || target in refusedTargets) return null
        requests++
        routed.add(target)
        return AutoCloseable { routed.remove(target) }
    }

    override fun observeDevices(onChange: () -> Unit): AutoCloseable {
        change = onChange
        return AutoCloseable { change = null }
    }
}

private class FakeMode : ModeControl {
    override var mode: Int = AudioManager.MODE_NORMAL
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommunicationRouteOwnerTest {

    private val platform = FakeRoutes()
    private val mode = DefaultAudioModeOwner(FakeMode())
    private val owner: CommunicationRouteOwner = DefaultCommunicationRouteOwner(platform, mode)

    private fun call(): AudioModeHold = mode.acquire(AudioManager.MODE_IN_COMMUNICATION)

    @Test
    fun theWishIsRoutedWhileAnybodyHoldsTheCallMode() {
        val recording: AudioModeHold = call()
        val wish: CommunicationRouteWish = owner.wish(BuiltInOutput.LOUDSPEAKER)
        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)

        // The recording pauses and gives its hold back; then a player of the suite takes the mode for a reply.
        recording.release()
        assertEquals(emptyList(), platform.routed)
        val player: AudioModeHold = call()
        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)

        wish.release()
        wish.release()
        assertEquals(emptyList(), platform.routed)
        assertEquals(null, platform.change)
        player.release()
    }

    @Test
    fun aConnectedHeadsetIsNotTakenOver() {
        owner.wish(BuiltInOutput.LOUDSPEAKER)
        call()

        platform.connected = CallHeadset.SYSTEM_ROUTED
        platform.change?.invoke()
        assertEquals(emptyList(), platform.routed)

        platform.connected = CallHeadset.CLASSIC_BLUETOOTH
        platform.change?.invoke()
        assertEquals(listOf(RouteTarget.CLASSIC_BLUETOOTH), platform.routed)

        platform.connected = CallHeadset.NONE
        platform.change?.invoke()
        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)
    }

    @Test
    fun aFallbackWishYieldsToAnyOtherWhicheverCameFirst() {
        call()
        val recorder: CommunicationRouteWish = owner.wish(BuiltInOutput.EARPIECE)
        owner.wish(BuiltInOutput.LOUDSPEAKER, fallback = true)
        assertEquals(listOf(RouteTarget.EARPIECE), platform.routed)

        recorder.release()

        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)

        owner.wish(BuiltInOutput.EARPIECE)
        assertEquals(listOf(RouteTarget.EARPIECE), platform.routed)
    }

    @Test
    fun theNewestWishWinsAndARefusalShows() {
        call()
        owner.wish(BuiltInOutput.LOUDSPEAKER)
        val newer: CommunicationRouteWish = owner.wish(BuiltInOutput.EARPIECE)
        assertEquals(listOf(RouteTarget.EARPIECE), platform.routed)

        platform.refuse = true
        newer.release()

        assertEquals(emptyList(), platform.routed)
        assertEquals(true, owner.wish(BuiltInOutput.LOUDSPEAKER).refused)
    }

    @Test
    fun aRefusedHeadsetLinkFallsBackToTheWishedOutput() {
        platform.connected = CallHeadset.CLASSIC_BLUETOOTH
        platform.refusedTargets = setOf(RouteTarget.CLASSIC_BLUETOOTH)
        call()

        val wish: CommunicationRouteWish = owner.wish(BuiltInOutput.LOUDSPEAKER)

        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)
        assertEquals(false, wish.refused)
        platform.change?.invoke()
        assertEquals(1, platform.requests)

        platform.refusedTargets = emptySet()
        platform.change?.invoke()
        assertEquals(listOf(RouteTarget.CLASSIC_BLUETOOTH), platform.routed)
    }

    @Test
    fun aHeadsetLinkAndAWishedOutputBothRefusedShow() {
        platform.connected = CallHeadset.CLASSIC_BLUETOOTH
        platform.refuse = true
        call()

        assertEquals(true, owner.wish(BuiltInOutput.LOUDSPEAKER).refused)
    }

    @Test
    @Config(sdk = [30])
    fun theScoSwitchIsSetWithTheLinkAndPutBackOnce() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val real = AndroidRoutePlatform(audioManager, DefaultCommunicationDeviceOwner(audioManager))

        val first: AutoCloseable? = real.route(RouteTarget.CLASSIC_BLUETOOTH)
        val second: AutoCloseable? = real.route(RouteTarget.CLASSIC_BLUETOOTH)
        assertEquals(true, audioManager.isBluetoothScoOn)
        first?.close()
        assertEquals(true, audioManager.isBluetoothScoOn)
        second?.close()

        assertEquals(false, audioManager.isBluetoothScoOn)
    }

    @Test
    @Config(sdk = [30])
    fun theSpeakerphoneIsPutBackOnceAndOnlyWhileNobodyElseChangedIt() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val real = AndroidRoutePlatform(audioManager, DefaultCommunicationDeviceOwner(audioManager))

        val first: AutoCloseable? = real.route(RouteTarget.SPEAKER)
        val second: AutoCloseable? = real.route(RouteTarget.SPEAKER)
        first?.close()
        assertEquals(true, audioManager.isSpeakerphoneOn)
        second?.close()
        assertEquals(false, audioManager.isSpeakerphoneOn)

        val earpiece: AutoCloseable? = real.route(RouteTarget.EARPIECE)
        audioManager.isSpeakerphoneOn = true
        earpiece?.close()
        assertEquals(true, audioManager.isSpeakerphoneOn)
    }

    @Test
    fun aWishThatAvoidsBluetoothGetsTheBuiltInOutputBesideAHeadset() {
        platform.connected = CallHeadset.CLASSIC_BLUETOOTH
        call()

        owner.wish(BuiltInOutput.LOUDSPEAKER, RouteBluetooth.AVOID)

        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)
        // Never the headset, also not for a moment.
        assertEquals(1, platform.requests)
    }

    @Test
    fun aWishThatHoldsItsOwnHeadsetMakesTheOwnerRequestNothing() {
        platform.connected = CallHeadset.CLASSIC_BLUETOOTH
        call()
        val wish: CommunicationRouteWish = owner.wish(BuiltInOutput.LOUDSPEAKER, RouteBluetooth.AVOID)

        wish.bluetooth(RouteBluetooth.HELD)
        assertEquals(emptyList(), platform.routed)
        wish.bluetooth(RouteBluetooth.AVOID)
        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)

        wish.release()
        wish.bluetooth(RouteBluetooth.FOLLOW)
        assertEquals(emptyList(), platform.routed)
    }

    @Test
    fun anAvoidingWishHoldsForAPlayersWishToo() {
        platform.connected = CallHeadset.CLASSIC_BLUETOOTH
        call()
        owner.wish(BuiltInOutput.LOUDSPEAKER, fallback = true)
        assertEquals(listOf(RouteTarget.CLASSIC_BLUETOOTH), platform.routed)

        val wish: CommunicationRouteWish = owner.wish(BuiltInOutput.LOUDSPEAKER, RouteBluetooth.AVOID)

        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)
        wish.release()
        assertEquals(listOf(RouteTarget.CLASSIC_BLUETOOTH), platform.routed)
    }

    @Test
    fun anAvoidingWishKeepsAnLeHeadsetForAPlayerAndNotForItself() {
        platform.leHeadset = true
        call()
        owner.wish(BuiltInOutput.LOUDSPEAKER, RouteBluetooth.AVOID)
        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)

        val player: CommunicationRouteWish = owner.wish(BuiltInOutput.LOUDSPEAKER, fallback = true)
        assertEquals(emptyList(), platform.routed)
        player.release()

        assertEquals(listOf(RouteTarget.SPEAKER), platform.routed)
    }
}
