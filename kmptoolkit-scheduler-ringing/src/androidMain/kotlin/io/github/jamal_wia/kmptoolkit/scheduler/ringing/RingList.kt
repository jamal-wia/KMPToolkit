package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlin.time.Duration

/** How long a ring may last and what happens then. */
internal data class RingDeadline(val after: Duration, val action: Action) {

    enum class Action { Stop, Snooze }

    init {
        require(after.isPositive()) { "A ring limit must be positive, was $after." }
    }
}

/** What the platform options of one alarm ask of its ring. */
internal data class RingBehaviour(
    val deadline: RingDeadline? = null,
    val sounds: Boolean = true,
    val vibrates: Boolean = true,
)

/** One ringing alarm; [alarm] carries the app's own id. */
internal data class Ring(
    val alarm: ScheduledAlarm,
    val presentation: RingPresentation,
    val behaviour: RingBehaviour = RingBehaviour(),
) {
    val id: String get() = alarm.id
}

/** The alarms ringing now, oldest first, one per id. */
internal data class RingList(val rings: List<Ring> = emptyList()) {

    /** The only ring that is heard: the newest of those that have a sound, so a silent one mutes nothing. */
    val soundOwner: Ring? get() = rings.lastOrNull { it.behaviour.sounds }

    /** The only ring that vibrates: the newest of those that vibrate. */
    val vibrationOwner: Ring? get() = rings.lastOrNull { it.behaviour.vibrates }

    fun find(id: String): Ring? = rings.firstOrNull { it.id == id }

    /** Adds [ring] as the newest. An id that already rings stays one ring, in its place. */
    fun started(ring: Ring): RingList =
        if (find(ring.id) == null) RingList(rings + ring)
        else RingList(rings.map { if (it.id == ring.id) ring else it })

    fun ended(id: String): RingList = RingList(rings.filterNot { it.id == id })
}
