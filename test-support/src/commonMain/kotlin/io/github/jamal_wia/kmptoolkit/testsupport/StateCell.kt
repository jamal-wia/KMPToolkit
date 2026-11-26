package io.github.jamal_wia.kmptoolkit.testsupport

import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * A property delegate for a test knob that one thread writes and another reads, backed by a private
 * [MutableStateFlow] used as an atomic cell: `var fine: Boolean by stateCell(true)` keeps every call
 * site of a `@Volatile var` unchanged.
 *
 * It is a VISIBILITY cell only. Never use it for a counter, a budget or an accumulated collection:
 * `x++` or `x = x + 1` through a delegate is a non-atomic get-then-set that loses updates. Use an
 * explicit `MutableStateFlow` with `update` / `getAndUpdate` for those (the `checkSyncHygiene` scan
 * flags a read-modify-write on a `by stateCell(` name in any file of the module).
 *
 * Writing a value equal to the current one publishes nothing, as for any [MutableStateFlow].
 */
public fun <T> stateCell(initial: T): ReadWriteProperty<Any?, T> = StateCell(initial)

private class StateCell<T>(initial: T) : ReadWriteProperty<Any?, T> {
    private val cell: MutableStateFlow<T> = MutableStateFlow(initial)

    override fun getValue(thisRef: Any?, property: KProperty<*>): T = cell.value

    override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
        cell.value = value
    }
}
