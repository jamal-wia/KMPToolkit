package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * How the service and the receiver, which the system creates, reach what the app configured. The
 * latest instance wins, as the scheduler's registration does.
 */
internal object RingingDispatch {

    private val controller: MutableStateFlow<RingController?> = MutableStateFlow(null)

    fun install(value: RingController) {
        controller.value = value
    }

    fun current(): RingController? = controller.value

    /** Test seam. */
    fun reset() {
        controller.value = null
    }
}
