@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * Where the audio of the communication mode goes, for the whole suite. In that mode the system sends playback to the
 * earpiece, so while a wish is live **and** any hold of the [AudioModeOwner] keeps `MODE_IN_COMMUNICATION` (a
 * recording's or a player's), the output of the newest wish is requested; a fallback wish (a player's) counts only
 * while no other wish (a recording's) is live:
 *
 * - with a wired, USB or LE Audio headset or a hearing aid connected, nothing is requested: the system uses it;
 * - with a classic Bluetooth headset, its call link is requested (call quality), which the system does not do itself,
 *   and where the system refuses that, the wished built-in output;
 * - otherwise the wished built-in output.
 *
 * From API 31 this is a request of the [CommunicationDeviceOwner]; below it, the speakerphone and SCO switches, which
 * are global there: they are put back once, at the last withdrawal, and only while they still have the value written
 * here. A process that dies meanwhile leaves them as they are.
 *
 * A wish can also keep the owner off Bluetooth ([RouteBluetooth]), for a recording that decides about Bluetooth itself.
 *
 * Obtained from [sharedCommunicationRouteOwner]. Safe to call from any thread.
 */
@ToolkitInternalApi
public interface CommunicationRouteOwner {
    /**
     * Keeps [output] wished until the returned value is released. A [fallback] wish yields to every wish that is not
     * one, whichever came first.
     */
    public fun wish(output: BuiltInOutput, fallback: Boolean = false): CommunicationRouteWish

    /** A wish that says about Bluetooth from its first moment, so that nothing is requested in between. */
    public fun wish(output: BuiltInOutput, bluetooth: RouteBluetooth): CommunicationRouteWish =
        wish(output).also { it.bluetooth(bluetooth) }
}

/** What a live wish says about Bluetooth devices; it holds for the whole owner while the wish is live. */
@ToolkitInternalApi
public enum class RouteBluetooth {
    /** The owner routes as described at [CommunicationRouteOwner]. */
    FOLLOW,

    /**
     * No classic Bluetooth link is requested: the wished built-in output is. An LE headset is avoided too, unless a
     * player's wish (a fallback one) is live: then nothing is requested and its call audio stays where the system
     * routes it.
     */
    AVOID,

    /** The caller has its own communication device request for a headset: the owner requests nothing. */
    HELD,
}

/** One wish for a built-in output. */
@ToolkitInternalApi
public interface CommunicationRouteWish {
    /** Whether the system refused the route the last time one was requested. */
    public val refused: Boolean

    /** Gives the wish back; idempotent. */
    public fun release()

    /** Changes what this wish says about Bluetooth; nothing once released. */
    public fun bluetooth(use: RouteBluetooth) {}
}

/** The process-wide [CommunicationRouteOwner]; only the application context of [context] is kept. */
@ToolkitInternalApi
public fun sharedCommunicationRouteOwner(context: Context): CommunicationRouteOwner = SharedOwners.route(context)

/** What is connected that carries call audio. */
internal enum class CallHeadset { NONE, SYSTEM_ROUTED, CLASSIC_BLUETOOTH }

internal enum class RouteTarget { SPEAKER, EARPIECE, CLASSIC_BLUETOOTH }

/** The platform side of the route, behind a seam so a test needs no device. */
internal interface RoutePlatform {
    /** What is connected, leaving classic Bluetooth and LE headsets out where [classic] or [le] is false. */
    fun headset(classic: Boolean, le: Boolean): CallHeadset

    /** Routes call audio to [target] until closed; `null` when the system refuses. */
    fun route(target: RouteTarget): AutoCloseable?

    fun observeDevices(onChange: () -> Unit): AutoCloseable
}

internal class DefaultCommunicationRouteOwner(
    private val platform: RoutePlatform,
    private val mode: DefaultAudioModeOwner,
) : CommunicationRouteOwner {

    private val lock: StateMachineLock = StateMachineLock()

    // All guarded by [lock].
    private val wishes: MutableList<Wish> = mutableListOf()
    private var target: RouteTarget? = null
    private var routed: AutoCloseable? = null
    private var watching: AutoCloseable? = null
    private var failed: Boolean = false

    init {
        mode.observe { apply() }
    }

    override fun wish(output: BuiltInOutput, fallback: Boolean): CommunicationRouteWish =
        add(Wish(output, fallback, RouteBluetooth.FOLLOW))

    override fun wish(output: BuiltInOutput, bluetooth: RouteBluetooth): CommunicationRouteWish =
        add(Wish(output, fallback = false, bluetooth))

    private fun add(wish: Wish): Wish = lock.exclusive {
        wishes.add(wish)
        if (watching == null) watching = platform.observeDevices { apply() }
        applyLocked()
        wish
    }

    private fun apply(): Unit = lock.exclusive { applyLocked() }

    private fun applyLocked() {
        val wanted: RouteTarget? = wanted()
        if (wanted == null) failed = false
        if (wanted == target) return
        // The new route is requested before the old one is given up, so that the earpiece is not heard in between.
        var reached: RouteTarget? = wanted
        var next: AutoCloseable? = wanted?.let { platform.route(it) }
        // The headset's link is this owner's choice, not the app's wish: refused, the wish itself is served.
        if (next == null && wanted == RouteTarget.CLASSIC_BLUETOOTH) {
            val builtIn: RouteTarget = builtIn(checkNotNull(leading()))
            reached = builtIn
            if (builtIn == target) {
                failed = false
                return
            }
            next = platform.route(builtIn)
        }
        routed?.close()
        routed = next
        target = reached.takeIf { next != null }
        failed = wanted != null && next == null
    }

    private fun builtIn(wish: Wish): RouteTarget =
        if (wish.output == BuiltInOutput.LOUDSPEAKER) RouteTarget.SPEAKER else RouteTarget.EARPIECE

    private fun wanted(): RouteTarget? {
        val wish: Wish = leading() ?: return null
        if (!mode.communicating) return null
        if (wishes.any { it.use == RouteBluetooth.HELD }) return null
        val avoid: Boolean = wishes.any { it.use == RouteBluetooth.AVOID }
        // A player's LE earbuds are not taken from it for the sake of a recording that pins its own microphone.
        return when (platform.headset(classic = !avoid, le = !avoid || wishes.any { it.fallback })) {
            CallHeadset.SYSTEM_ROUTED -> null
            CallHeadset.CLASSIC_BLUETOOTH -> RouteTarget.CLASSIC_BLUETOOTH
            CallHeadset.NONE -> builtIn(wish)
        }
    }

    private fun leading(): Wish? = wishes.lastOrNull { !it.fallback } ?: wishes.lastOrNull()

    private fun release(wish: Wish): Unit = lock.exclusive {
        if (!wishes.remove(wish)) return@exclusive
        applyLocked()
        if (wishes.isEmpty()) {
            watching?.close()
            watching = null
            failed = false
        }
    }

    private inner class Wish(
        val output: BuiltInOutput,
        val fallback: Boolean,
        /** Guarded by [lock]. */
        var use: RouteBluetooth,
    ) : CommunicationRouteWish {
        override fun bluetooth(use: RouteBluetooth): Unit = lock.exclusive {
            if (this !in wishes || this.use == use) return@exclusive
            this.use = use
            applyLocked()
        }

        override val refused: Boolean get() = lock.exclusive { this in wishes && failed }

        override fun release() {
            release(this)
        }
    }
}

private val SYSTEM_ROUTED_HEADSETS: Set<Int> = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

internal class AndroidRoutePlatform(
    private val audioManager: AudioManager,
    private val devices: CommunicationDeviceOwner,
) : RoutePlatform {

    // Below API 31, guarded by the lock of the owner that calls [route]: how many speakerphone routes are live, what
    // the switch said before the first and what was written last.
    private var speakerRoutes: Int = 0
    private var speakerBefore: Boolean = false
    private var speakerWritten: Boolean = false

    // The same for the switch that sends call audio to the SCO link.
    private var scoRoutes: Int = 0
    private var scoBefore: Boolean = false

    override fun headset(classic: Boolean, le: Boolean): CallHeadset {
        val types: List<Int> = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
            .filter { classic || it != AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            .filter { le || it != AudioDeviceInfo.TYPE_BLE_HEADSET }
        return when {
            types.any { it in SYSTEM_ROUTED_HEADSETS } -> CallHeadset.SYSTEM_ROUTED
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO in types -> CallHeadset.CLASSIC_BLUETOOTH
            else -> CallHeadset.NONE
        }
    }

    override fun route(target: RouteTarget): AutoCloseable? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val type: Int = when (target) {
                RouteTarget.SPEAKER -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                RouteTarget.EARPIECE -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                RouteTarget.CLASSIC_BLUETOOTH -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
            val device: AudioDeviceInfo = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == type } ?: return null
            val hold: CommunicationDeviceHold = try {
                devices.request(device)
            } catch (@Suppress("SwallowedException") refused: CommunicationDeviceRefusedException) {
                return null
            }
            return AutoCloseable { hold.release() }
        }
        return if (target == RouteTarget.CLASSIC_BLUETOOTH) routeSco() else routeSpeaker(target == RouteTarget.SPEAKER)
    }

    @Suppress("DEPRECATION") // The speakerphone switch is the only way below API 31.
    private fun routeSpeaker(on: Boolean): AutoCloseable {
        if (speakerRoutes == 0) speakerBefore = audioManager.isSpeakerphoneOn
        speakerRoutes++
        audioManager.isSpeakerphoneOn = on
        speakerWritten = on
        return AutoCloseable {
            speakerRoutes--
            // Somebody else's choice made meanwhile stays.
            if (speakerRoutes == 0 && audioManager.isSpeakerphoneOn == speakerWritten) {
                audioManager.isSpeakerphoneOn = speakerBefore
            }
        }
    }

    // The system counts the SCO requests of its clients, so stopping does not take the link from another one. The link
    // alone does not move call audio to it: that is what the SCO switch says, which is global.
    @Suppress("DEPRECATION") // The SCO calls are the only way to the call link below API 31.
    private fun routeSco(): AutoCloseable {
        if (scoRoutes == 0) scoBefore = audioManager.isBluetoothScoOn
        scoRoutes++
        audioManager.startBluetoothSco()
        audioManager.isBluetoothScoOn = true
        return AutoCloseable {
            scoRoutes--
            // Somebody else who switched it off meanwhile keeps that.
            if (scoRoutes == 0 && audioManager.isBluetoothScoOn) audioManager.isBluetoothScoOn = scoBefore
            audioManager.stopBluetoothSco()
        }
    }

    override fun observeDevices(onChange: () -> Unit): AutoCloseable {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onChange()

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onChange()
        }
        // Applying a route waits for the owner's lock: on a thread of its own, so that no other observer waits too.
        audioManager.registerAudioDeviceCallback(callback, AudioRouteThread.handler)
        return AutoCloseable { audioManager.unregisterAudioDeviceCallback(callback) }
    }
}

/** The thread that re-applies the route after a device change; it starts with the first observation and stays. */
internal object AudioRouteThread {
    val handler: Handler by lazy {
        val thread = HandlerThread("kmptoolkit-audio-route")
        thread.start()
        Handler(thread.looper)
    }
}
