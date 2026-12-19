package io.github.jamal_wia.kmptoolkit.uploader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Unit Q round 2 breaker (contract-lawyer) against the round 1 holder fixes of [UploaderEngineRegistry]. Contracts:
 * "Registering a second engine replaces the first", "`unregister` ... does nothing otherwise. The identity check matters".
 */
class RegistryHolderRaceQBreakerR2Test {

    /** Every instance equals every other; the registry must never let that matter. */
    private class EqualDecorator(val inner: UploaderEngine, val index: Int) : UploaderEngine by inner {
        override fun equals(other: Any?): Boolean = other is EqualDecorator
        override fun hashCode(): Int = 1
    }

    private val parent: Job = Job()

    @AfterTest
    fun cleanUp() {
        UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
        heldBySlot()?.let { UploaderEngineRegistry.unregister(it) }
        parent.cancel()
    }

    private fun heldBySlot(): UploaderEngine? {
        val field = UploaderEngineRegistry::class.java.getDeclaredField("slot")
        field.isAccessible = true
        val holder: Any = (field.get(null) as MutableStateFlow<*>).value ?: return null
        val engine = holder.javaClass.getDeclaredField("engine").apply { isAccessible = true }
        return engine.get(holder) as UploaderEngine
    }

    private fun newEngine(): UploaderEngine =
        testEngine(TestUploaderStore(), listOf(TestHandler()), CoroutineScope(Dispatchers.Default + Job(parent)))

    @Test
    fun aLateUnregisterOfTheOldEngineNeverRemovesAnEqualReplacement() {
        val real: UploaderEngine = newEngine()
        val old: UploaderEngine = EqualDecorator(real, 0)
        val replacement: UploaderEngine = EqualDecorator(real, 1)
        UploaderEngineRegistry.register(old)
        UploaderEngineRegistry.register(replacement)
        UploaderEngineRegistry.unregister(old)
        assertSame(replacement, UploaderEngineRegistry.current, "the replacement survives a late unregister of the engine it replaced (identity check)")
    }
}
