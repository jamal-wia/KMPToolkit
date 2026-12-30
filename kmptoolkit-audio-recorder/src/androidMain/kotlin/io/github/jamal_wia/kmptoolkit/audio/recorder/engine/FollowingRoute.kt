@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioDeviceInfo as PlatformDeviceType
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.RouteBluetooth
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The device types of a headset reached over a Bluetooth link. */
private val LINKED: Set<Int> = setOf(PlatformDeviceType.TYPE_BLUETOOTH_SCO, PlatformDeviceType.TYPE_BLE_HEADSET)

/** How long a dropped link waits for the word that a call or a silencing took it, which may arrive after it. */
internal val LOSS_GRACE: Duration = 500.milliseconds

/**
 * The route of `InputSelection.ConnectedHeadset`: the first connected kind of [priority], else the built-in
 * microphone, decided again after every device change. It never fails: what cannot be brought up is left alone and the
 * recording goes on from the current microphone. A lost headset is reported only where the loss rule asks for it.
 *
 * A Bluetooth link is requested without waiting; until it is up the next connected kind, or the built-in microphone,
 * stays pinned. The link (with its communication mode) is held only while its headset is the chosen source, and is
 * watched while it is up: one that goes down is given up like one that never came up. [wish], the recording's wish for
 * a built-in output, is told whether a headset is held, so that nothing else takes Bluetooth. A link that goes down
 * is waited for once more, with the fallback microphone pinned, before its headset is given up. A headset whose link
 * never came up is asked for again after [LINK_RETRY_DELAYS]; one that was up and went down is not, so that the route
 * is not taken back from whoever took it. Every
 * decision is made under [lock]; platform callbacks hand over to a coroutine that waits for it, and events leave it in
 * order, outside of it.
 */
internal class FollowingRoute(
    private val priority: List<HeadsetKind>,
    /** Whether the headset that records stays when a better one arrives. */
    private val stays: Boolean,
    /** Whether a Bluetooth headset is taken with the communication mode. */
    private val holdMode: Boolean,
    private val sdk: Int,
    private val devices: DeviceCatalog,
    private val bluetooth: BluetoothPort,
    private val builtIn: () -> PlatformDevice?,
    private val wish: RouteWish?,
    linkContext: CoroutineContext,
    /** Where not [InterruptionAction.CONTINUE], the loss of the headset that records is reported. */
    private val onLoss: InterruptionAction = InterruptionAction.CONTINUE,
    /** How long the recorder waits for the first link, which the first attempt has to give it. */
    private val firstWait: Duration = Duration.ZERO,
    private val isInCall: () -> Boolean = { false },
) : MicrophoneRoute {

    private val lock: StateMachineLock = StateMachineLock()
    private val reports: StateMachineLock = StateMachineLock()
    private val outbox: MutableStateFlow<List<() -> Unit>> = MutableStateFlow(emptyList())
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + linkContext)

    /** What the platform last named as the routed device, for an [actualInput] that waits for one. */
    private val routed: MutableStateFlow<Int?> = MutableStateFlow(null)

    // All guarded by [lock].
    private var binding: Binding? = null
    private var pinned: PlatformDevice? = null
    private var link: Link? = null
    private var reported: ActualInput? = null
    private var closed: Boolean = false

    /** Headsets whose link could not be brought up; forgotten when they leave or the input is taken again. */
    private val failed: MutableSet<Int> = mutableSetOf()

    /** The waits after which a failed headset is asked for again, and how many each headset has had. */
    private val retries: MutableMap<Int, Job> = mutableMapOf()
    private val attempts: MutableMap<Int, Int> = mutableMapOf()

    /** Headsets whose wait is over: asked for once no link is held and the recording neither pauses nor is silenced. */
    private val due: MutableSet<Int> = mutableSetOf()

    /** The headset a cable records in place of, while its link is brought up or retried. */
    private var standsFor: Int? = null

    // Set on the engine's own threads without waiting for [lock]; read under it.
    private val paused: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val silenced: MutableStateFlow<Boolean> = MutableStateFlow(false)

    private var observing: AutoCloseable? = null

    /** Whether no link is being brought up, for [awaitHeadset]. */
    private val settled: MutableStateFlow<Boolean> = MutableStateFlow(false)

    // Guarded by [lock].
    private var waiting: Boolean = firstWait > Duration.ZERO

    /** A loss that ends the recording and that no binding has been told about yet, as during a released pause. */
    private var untold: PlatformDevice? = null

    /** The headset that records now has been told as lost; guarded by [lock]. */
    private var told: Boolean = false

    /**
     * A listed headset whose link went down and that is not told as lost: a call or a silencing may have taken the
     * link. It is lost when it leaves the list, or when the link stays away with neither. Guarded by [lock].
     */
    private var doubted: PlatformDevice? = null
    private var doubt: Job? = null

    /** A call or a silencing had the doubted link, whose time to come back counts from when it let go. */
    private var excused: Boolean = false

    init {
        lock.exclusive {
            observing = devices.observe { post { follow() } }
            follow()
        }
    }

    override fun bind(record: AudioRecordPort, emit: (EngineEvent) -> Unit) {
        val bound = Binding(record, emit)
        lock.exclusive {
            binding = bound
            pin(record, pinned)
            val lost: PlatformDevice? = untold
            if (lost != null) {
                untold = null
                // Back again, the headset has lost nothing: the recording was paused meanwhile.
                if (connectedAgain(lost)) told = false else outbox.update { it + { bound.emit(EngineEvent.DeviceLost) } }
            }
        }
        // What was submitted while the lock was held ran inside it: its events leave here.
        flush()
        record.setRoutingListener { post { onRouting(bound) } }
    }

    /** Until the headset the priority list selects records, its link is given up, or [timeout] is over. */
    suspend fun awaitHeadset(timeout: Duration) {
        withTimeoutOrNull(timeout) { settled.first { it } }
        lock.exclusive { waiting = false }
    }

    /** Whether a listed headset records, over its cable or its link. */
    fun recordsHeadset(): Boolean = lock.exclusive {
        link?.up == true || pinned?.let { it.type != PlatformDeviceType.TYPE_BUILTIN_MIC && it.type !in LINKED } == true
    }

    // Lock held. Once for each headset that records.
    private fun lose(headset: PlatformDevice) {
        endDoubt()
        if (onLoss == InterruptionAction.CONTINUE || told) return
        told = true
        val bound: Binding? = binding
        if (bound != null) {
            outbox.update { it + { bound.emit(EngineEvent.DeviceLost) } }
        } else if (onLoss == InterruptionAction.STOP) {
            untold = headset
        }
    }

    // Lock held.
    private fun connectedAgain(lost: PlatformDevice): Boolean = (bluetoothHeadsets() + devices.inputs()).any {
        it.type == lost.type && it.address == lost.address
    }

    // Lock held.
    private fun doubt(headset: PlatformDevice) {
        if (onLoss == InterruptionAction.CONTINUE || told) return
        endDoubt()
        doubted = headset
        doubt = scope.launch {
            delay(LOSS_GRACE)
            val own: Job? = coroutineContext[Job]
            lock.exclusive {
                if (doubt !== own) return@exclusive
                doubt = null
                judge()
            }
            flush()
        }
    }

    // Lock held. Nothing is lost while paused, and what a call or a silencing took is theirs to rule on.
    private fun judge() {
        val headset: PlatformDevice = doubted ?: return
        if (binding == null || paused.value) return
        if (silenced.value || isInCall()) excused = true
        if (excused) return
        lose(headset)
    }

    // Lock held.
    private fun endDoubt() {
        excused = false
        doubted = null
        doubt?.cancel()
        doubt = null
    }

    /**
     * Runs [action] under [lock] on a coroutine of the route, which waits for it. Never submitted: a caller that holds
     * the lock, the main thread among them, would take it over with every system call it leads to; and the thread that
     * reports platform events is shared, so it does not wait for one route.
     */
    private fun post(action: () -> Unit) {
        scope.launch {
            lock.exclusive(action)
            flush()
        }
    }

    override fun refresh(record: AudioRecordPort) {
        lock.exclusive {
            if (reported != null) report(describe(current(record), record))
        }
        flush()
    }

    override suspend fun actualInput(record: AudioRecordPort): ActualInput {
        val known: PlatformDevice? = lock.exclusive { current(record) }
        val device: PlatformDevice? = known
            ?: withTimeoutOrNull(ROUTE_WAIT) { find(routed.filterNotNull().first()) }
        return lock.exclusive { describe(device, record).also { reported = it } }.also { flush() }
    }

    /** A pause released the input: a headset given up on is tried again, and the call mode asked for once more. */
    override fun resumed() {
        paused.value = false
        silenced.value = false
        lock.exclusive {
            link?.hold?.reassert()
            forgetFailures()
            follow()
        }
        flush()
    }

    override fun paused() {
        paused.value = true
    }

    override fun unpaused() {
        paused.value = false
        post { follow() }
    }

    override fun silenced() {
        silenced.value = true
    }

    /** A call may have taken the headset's link: it is tried again. */
    override fun unsilenced() {
        silenced.value = false
        // Handed off: the caller may be the thread that reads the audio, and a request is a call into the system.
        post {
            if (doubted != null) excused = true
            forgetFailures()
            follow()
        }
    }

    override fun stopped() {
        close()
    }

    override fun unbind() {
        val bound: Binding? = lock.exclusive { binding.also { binding = null } }
        bound?.record?.setRoutingListener(null)
        routed.value = null
    }

    override fun close() {
        unbind()
        lock.exclusive {
            closed = true
            observing?.close()
            observing = null
            dropLink()
        }
        scope.cancel()
        outbox.value = emptyList()
    }

    // Lock held.
    private fun follow() {
        if (closed) return
        val headsets: List<PlatformDevice> = bluetoothHeadsets()
        val present: Set<Int> = headsets.map { it.id }.toSet()
        // The headset that records left: its cable is gone, or its linked device is.
        val recorded: PlatformDevice? = pinned?.takeIf { it.type != PlatformDeviceType.TYPE_BUILTIN_MIC }
        val linked: PlatformDevice? = link?.takeIf { it.up }?.headset
        val gone: PlatformDevice? = recorded?.takeIf { devices.inputs().none { input -> input.id == it.id } }
            ?: linked?.takeIf { it.id !in present }
        // A doubted headset that left the list was lost after all.
        val left: PlatformDevice? = gone ?: doubted?.takeIf { it.id !in present }
        if (left != null) lose(left)
        failed.retainAll(present)
        attempts.keys.retainAll(present)
        retries.keys.filter { it !in present }.forEach { retries.remove(it)?.cancel() }
        due.retainAll(present)
        // A retry takes nothing from a link that is held, and nothing while the recording does not listen.
        val held: Link? = link
        if ((held == null || held.headset.id !in present) && !paused.value && !silenced.value) {
            failed.removeAll(due)
            due.clear()
        }
        var wanted: PlatformDevice? = null
        var cable: PlatformDevice? = null
        // The headset that records stays: a Bluetooth one once its link was up, a cable unless it only stands in for
        // a link that is still coming up or retried.
        val bluetoothInUse: PlatformDevice? = held?.takeIf { stays && it.used }?.headset
            ?.takeIf { headset -> headsets.any { it.id == headset.id } }
        val cableInUse: PlatformDevice? = if (stays && held == null) pinnedCable() else null
        if (bluetoothInUse != null) {
            wanted = bluetoothInUse
            cable = priority.filter { it != HeadsetKind.BLUETOOTH }.firstNotNullOfOrNull { cable(it) }
        } else if (cableInUse != null) {
            cable = cableInUse
            wanted = headsets.firstOrNull { it.id == standsFor && it.id !in failed }
        } else {
            // The first connected kind wins. A Bluetooth headset ahead of a cable is brought up while it records.
            for (kind: HeadsetKind in priority) {
                if (kind == HeadsetKind.BLUETOOTH) {
                    wanted = headsets.firstOrNull { it.id !in failed }
                } else {
                    cable = cable(kind)
                    if (cable != null) break
                }
            }
        }
        // The next headset is asked for before the last one is let go, so that the mode and route do not flap.
        val replaced: Link? = link?.takeIf { it.headset.id != wanted?.id }
        if (replaced != null) {
            link = null
            replaced.waiting?.cancel()
        }
        if (wanted != null && link == null) connect(wanted)
        replaced?.hold?.close()
        wish?.bluetooth(if (link != null) RouteBluetooth.HELD else RouteBluetooth.AVOID)
        val current: Link? = link
        if (current != null) standsFor = current.headset.id.takeIf { !current.used && cable != null }
        val target: PlatformDevice? = if (current != null && current.up) {
            devices.inputs().firstOrNull { it.type == current.headset.type }
        } else {
            cable ?: builtIn()
        }
        move(target)
        settled.value = link?.up ?: true
    }

    // Lock held. The cable that records, while it is still connected.
    private fun pinnedCable(): PlatformDevice? {
        val id: Int = pinned?.id ?: return null
        return priority.filter { it != HeadsetKind.BLUETOOTH }
            .firstNotNullOfOrNull { kind -> cables(kind).firstOrNull { it.id == id } }
    }

    private fun cable(kind: HeadsetKind): PlatformDevice? = cables(kind).firstOrNull()

    private fun cables(kind: HeadsetKind): List<PlatformDevice> {
        val types: List<Int> = if (kind == HeadsetKind.WIRED) {
            listOf(PlatformDeviceType.TYPE_WIRED_HEADSET)
        } else {
            listOf(PlatformDeviceType.TYPE_USB_HEADSET, PlatformDeviceType.TYPE_USB_DEVICE)
        }
        val inputs: List<PlatformDevice> = devices.inputs()
        return types.flatMap { type -> inputs.filter { it.type == type } }
    }

    /** LE before classic. Below API 31 there is no list of them: the platform lists the classic headset itself. */
    private fun bluetoothHeadsets(): List<PlatformDevice> = if (sdk >= 31) {
        val offered: List<PlatformDevice> = bluetooth.communicationDevices()
        offered.filter { it.type == PlatformDeviceType.TYPE_BLE_HEADSET } +
            offered.filter { it.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO }
    } else {
        // There is one call link, listed as an output and, maybe, an input: it is one headset. The output side stays
        // listed while the link is down.
        listOfNotNull(
            (devices.outputs() + devices.inputs()).firstOrNull { it.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO },
        )
    }

    // Lock held. A platform that refuses, also by throwing, costs only the headset.
    private fun connect(headset: PlatformDevice) {
        // Before the request takes the call mode, on which the wished output would be requested over the headset.
        wish?.bluetooth(RouteBluetooth.HELD)
        val hold: BluetoothHold = try {
            if (sdk >= 31) bluetooth.request(headset.id, holdMode) else bluetooth.startSco(holdMode)
        } catch (@Suppress("SwallowedException", "TooGenericExceptionCaught") refused: RuntimeException) {
            failed.add(headset.id)
            // The next one, when there is one.
            follow()
            return
        }
        val pending = Link(headset, hold)
        link = pending
        // A new request has its full time from now.
        if (doubted?.id == headset.id) excused = false
        val first: Duration = if (waiting) maxOf(SCO_WAIT, firstWait) else SCO_WAIT
        pending.waiting = scope.launch {
            var up: Boolean = awaitUp(pending, needsRouted = false, limit = first)
            lock.exclusive { connected(pending, up) }
            flush()
            while (up) {
                val wasRouted: Boolean = awaitDown(pending)
                lock.exclusive { down(pending) }
                flush()
                // Down is not gone: a link renegotiates. It gets the same time to come back as to come up.
                up = awaitUp(pending, needsRouted = wasRouted)
                if (!up && lock.exclusive { freed(pending) }) up = awaitUp(pending, needsRouted = wasRouted)
                lock.exclusive { connected(pending, up) }
                flush()
            }
        }
    }

    /**
     * Both signals are waited for. After the wait an LE headset needs to be routed and a classic one needs its call
     * link: routed without it, it would record silence while the current microphone records. With [needsRouted] a
     * classic one needs both, as when it lost the routing.
     */
    private suspend fun awaitUp(
        pending: Link,
        needsRouted: Boolean,
        limit: Duration = SCO_WAIT,
    ): Boolean = when (val hold: BluetoothHold = pending.hold) {
        is CommunicationLink -> {
            val classic: Boolean = pending.headset.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO
            withTimeoutOrNull(limit) { hold.state.first { it.routed && (!classic || it.scoConnected) } }
            hold.state.value.let { if (classic) it.scoConnected && (it.routed || !needsRouted) else it.routed }
        }
        is ScoLink -> withTimeoutOrNull(limit) { hold.connected.first { it } } != null
        else -> false
    }

    /**
     * Until a link that was up goes down, or something else takes the communication device from it. Returns whether
     * it had been routed.
     */
    private suspend fun awaitDown(pending: Link): Boolean {
        var routed = false
        when (val hold: BluetoothHold = pending.hold) {
            is CommunicationLink -> {
                val classic: Boolean = pending.headset.type == PlatformDeviceType.TYPE_BLUETOOTH_SCO
                hold.state.first { state: LinkState ->
                    routed = routed || state.routed
                    routed && !state.routed || classic && !state.scoConnected
                }
            }
            is ScoLink -> hold.connected.first { !it }
            else -> Unit
        }
        return routed
    }

    // Lock held. The request stays; the fallback microphone records until the link is back or given up.
    private fun down(pending: Link) {
        if (closed || link !== pending) return
        if (pending.up) {
            // A headset that is gone counts at once; a listed one is given the grace to be told apart from a call.
            if (bluetoothHeadsets().any { it.id == pending.headset.id }) doubt(pending.headset) else lose(pending.headset)
        }
        pending.up = false
        follow()
    }

    // Lock held. Whether what took the doubted link let go during its wait, which then starts over.
    private fun freed(pending: Link): Boolean {
        if (closed || link !== pending || doubted?.id != pending.headset.id) return false
        if (!excused || silenced.value || isInCall()) return false
        excused = false
        return true
    }

    // Lock held. A report of a link that was given up meanwhile changes nothing.
    private fun connected(pending: Link, up: Boolean) {
        if (closed || link !== pending) return
        if (up) {
            if (doubted?.id == pending.headset.id) {
                // Back within the grace, it was still away: a pausing rule hears of it unless a call took it. After the
                // grace the doubt was already decided in favour of whoever took the link.
                if (doubt != null) judge()
                endDoubt()
            }
            told = false
            pending.up = true
            pending.used = true
        } else {
            // It did not come back: lost, unless a call or a silencing still has it.
            if (doubted?.id == pending.headset.id && doubt == null) judge()
            failed.add(pending.headset.id)
            val again: Boolean = !pending.used && retryLater(pending.headset.id)
            if (!again && standsFor == pending.headset.id) standsFor = null
            dropLink()
        }
        follow()
    }

    // Lock held.
    private fun retryLater(headset: Int): Boolean {
        val had: Int = attempts[headset] ?: 0
        val wait: Duration = LINK_RETRY_DELAYS.getOrNull(had) ?: return false
        attempts[headset] = had + 1
        retries[headset] = scope.launch {
            delay(wait)
            val own: Job? = coroutineContext[Job]
            lock.exclusive {
                // Forgotten or replaced meanwhile: the headset left, or everything is tried anew.
                if (closed || retries[headset] !== own) return@exclusive
                retries.remove(headset)
                due.add(headset)
                follow()
            }
            flush()
        }
        return true
    }

    // Lock held.
    private fun forgetFailures() {
        failed.clear()
        due.clear()
        attempts.clear()
        retries.values.forEach { it.cancel() }
        retries.clear()
    }

    // Lock held.
    private fun dropLink() {
        val dropped: Link = link ?: return
        link = null
        dropped.waiting?.cancel()
        dropped.hold.close()
    }

    // Lock held.
    private fun move(target: PlatformDevice?) {
        if (target?.id == pinned?.id) return
        pinned = target
        // Another headset records: its loss is news again.
        if (target != null && target.type != PlatformDeviceType.TYPE_BUILTIN_MIC) told = false
        val bound: Binding = binding ?: return
        pin(bound.record, target)
        // Nothing was reported yet: [actualInput] does it.
        if (reported != null) report(describe(target ?: find(bound.record.routedDeviceId), bound.record))
    }

    private fun pin(record: AudioRecordPort, device: PlatformDevice?) {
        // A device that vanished meanwhile is refused: the system's choice records until the change is seen.
        if (!record.setPreferredDevice(device?.id)) record.setPreferredDevice(null)
    }

    // Lock held.
    private fun onRouting(bound: Binding) {
        if (binding !== bound) return
        // A route change is also a moment to look again: a device list may have lagged behind its callback.
        follow()
        val id: Int = bound.record.routedDeviceId ?: return
        routed.value = id
        if (reported != null) find(id)?.let { report(describe(it, bound.record)) }
    }

    // Lock held.
    private fun report(input: ActualInput) {
        if (reported == input) return
        reported = input
        val bound: Binding = binding ?: return
        outbox.update { it + { bound.emit(EngineEvent.InputChanged(input)) } }
    }

    private fun flush() {
        reports.submit { outbox.getAndUpdate { emptyList() }.forEach { it() } }
    }

    private fun current(record: AudioRecordPort): PlatformDevice? = find(record.routedDeviceId) ?: pinned

    private fun find(id: Int?): PlatformDevice? =
        if (id == null) null else devices.inputs().firstOrNull { it.id == id }

    private fun describe(device: PlatformDevice?, record: AudioRecordPort): ActualInput =
        ActualInput(device?.toPublic(), device?.kind ?: InputKind.OTHER, record.deviceSampleRate)

    private class Binding(val record: AudioRecordPort, val emit: (EngineEvent) -> Unit)

    private class Link(val headset: PlatformDevice, val hold: BluetoothHold) {
        var up: Boolean = false

        /** Whether the headset has recorded: its link was up at least once. */
        var used: Boolean = false
        var waiting: Job? = null
    }
}
