package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm

/** One ringing alarm; [alarm] carries the app's own id. */
internal data class Ring(
    val alarm: ScheduledAlarm,
    val presentation: RingPresentation,
) {
    val id: String get() = alarm.id
}

/** The alarms ringing now, oldest first, one per id. */
internal data class RingList(val rings: List<Ring> = emptyList()) {

    /** The only ring that makes sound and vibrates: the newest. */
    val soundOwner: Ring? get() = rings.lastOrNull()

    fun find(id: String): Ring? = rings.firstOrNull { it.id == id }

    /** Adds [ring] as the newest. An id that already rings stays one ring, in its place. */
    fun started(ring: Ring): RingList =
        if (find(ring.id) == null) RingList(rings + ring)
        else RingList(rings.map { if (it.id == ring.id) ring else it })

    fun ended(id: String): RingList = RingList(rings.filterNot { it.id == id })
}
