// SUSPECT file, not committed. Copy to kmptoolkit-uploader/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/uploader/RegistrySlotEqualityQBreakerR1Test.kt
// then, from the worktree: ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-uploader:testAndroidHostTest --tests '*RegistrySlotEqualityQBreakerR1Test' --rerun
package io.github.jamal_wia.kmptoolkit.uploader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * Unit Q round 1 breaker, D-9 sweep of the process-wide registries (`UploaderEngineRegistry.slot`,
 * `UploadClassifierRegistry.slot`). Contracts: "Registering a second engine replaces the first" and "`unregister` empties
 * the slot if [engine] is what it holds, and does nothing otherwise. The identity check matters" (KDoc of
 * [UploaderEngineRegistry]); "the process-wide slot holding the last-registered `classify` function" (KDoc of
 * `UploadClassifierRegistry`). A decorator is a documented way to register ("a decorator around [UploaderEngine]").
 */
class RegistrySlotEqualityQBreakerR1Test {

    /** A decorator whose equality is the tag family's: every instance equals every other. */
    private class EqualDecorator(val inner: UploaderEngine, val name: String) : UploaderEngine by inner {
        override fun equals(other: Any?): Boolean = other is EqualDecorator
        override fun hashCode(): Int = 1
        override fun toString(): String = "EqualDecorator($name)"
    }

    /** Armed by a test, disarmed by [cleanUp]: the shared registry still holds the object when the test ends. */
    private object Armed {
        val cell: kotlinx.coroutines.flow.MutableStateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)
    }

    private class ThrowingDecorator(val inner: UploaderEngine) : UploaderEngine by inner {
        override fun equals(other: Any?): Boolean = if (Armed.cell.value) throw IllegalStateException("equals of a consumer decorator") else this === other
        override fun hashCode(): Int = 5
    }

    private class EqualClassifier(val verdict: SettleResult) : (UploadResult) -> SettleResult {
        override fun invoke(result: UploadResult): SettleResult = verdict
        override fun equals(other: Any?): Boolean = other is EqualClassifier
        override fun hashCode(): Int = 1
    }

    private class ThrowingClassifier : (UploadResult) -> SettleResult {
        override fun invoke(result: UploadResult): SettleResult = SettleResult.Delivered
        override fun equals(other: Any?): Boolean = if (Armed.cell.value) throw IllegalStateException("equals of a consumer classifier") else this === other
        override fun hashCode(): Int = 9
    }

    private val parent: Job = Job()

    @AfterTest
    fun cleanUp() {
        Armed.cell.value = false
        UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
        parent.cancel()
    }

    private fun kotlinx.coroutines.test.TestScope.engine(): UploaderEngine =
        testEngine(TestUploaderStore(), listOf(TestHandler()), kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + parent))

    @Test
    fun registeringAnEqualButDistinctEngineReplacesTheFirst() = runTest(timeout = 30.seconds) {
        val real: UploaderEngine = engine()
        val first: UploaderEngine = EqualDecorator(real, "first")
        val second: UploaderEngine = EqualDecorator(real, "second")
        UploaderEngineRegistry.register(first)
        assertSame(first, UploaderEngineRegistry.current, "control: the first registration is found")
        UploaderEngineRegistry.register(second)
        assertSame(second, UploaderEngineRegistry.current, "Registering a second engine replaces the first")
    }

    @Test
    fun unregisterOfAnEqualButDistinctEngineDoesNothing() = runTest(timeout = 30.seconds) {
        val real: UploaderEngine = engine()
        val registered: UploaderEngine = EqualDecorator(real, "registered")
        val stranger: UploaderEngine = EqualDecorator(real, "stranger")
        UploaderEngineRegistry.register(registered)
        UploaderEngineRegistry.unregister(stranger)
        assertSame(registered, UploaderEngineRegistry.current, "the identity check: a late unregister of another object keeps the slot")
        UploaderEngineRegistry.unregister(registered)
        assertNull(UploaderEngineRegistry.current, "control: unregister of the registered object empties the slot")
    }

    @Test
    fun anEngineWhoseEqualsThrowsCanBeReplacedAndUnregistered() = runTest(timeout = 30.seconds) {
        val real: UploaderEngine = engine()
        val throwing: UploaderEngine = ThrowingDecorator(real)
        val plain: UploaderEngine = EqualDecorator(real, "plain")
        UploaderEngineRegistry.register(throwing)
        Armed.cell.value = true
        assertSame(throwing, UploaderEngineRegistry.current, "control: the throwing-equals engine is registered")
        UploaderEngineRegistry.register(plain) // must not call the old engine's equals
        assertSame(plain, UploaderEngineRegistry.current, "the replacement is registered")
        Armed.cell.value = false
        UploaderEngineRegistry.register(throwing)
        Armed.cell.value = true
        UploaderEngineRegistry.unregister(throwing) // must not call equals either
        assertNull(UploaderEngineRegistry.current, "unregister empties the slot of the engine it holds")
    }

    @Test
    fun classifierRegisteredLastWinsEvenWhenEqualToThePrevious() = runTest(timeout = 30.seconds) {
        val first: EqualClassifier = EqualClassifier(SettleResult.Delivered)
        val second: EqualClassifier = EqualClassifier(SettleResult.Delivered)
        UploadClassifierRegistry.register(first)
        assertSame(first, UploadClassifierRegistry.await(1_000), "control: the first classifier is served")
        UploadClassifierRegistry.register(second)
        assertSame(second, UploadClassifierRegistry.await(1_000), "the last-registered classify function is served")
    }

    @Test
    fun aClassifierWhoseEqualsThrowsCanBeReplaced() = runTest(timeout = 30.seconds) {
        val throwing: ThrowingClassifier = ThrowingClassifier()
        val plain: EqualClassifier = EqualClassifier(SettleResult.Delivered)
        UploadClassifierRegistry.register(throwing)
        Armed.cell.value = true
        assertNotNull(UploadClassifierRegistry.await(1_000), "control: registered")
        UploadClassifierRegistry.register(plain) // must not call the old classifier's equals
        assertSame(plain, UploadClassifierRegistry.await(1_000), "the replacement is served")
    }
}
