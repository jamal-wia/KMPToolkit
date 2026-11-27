package io.github.jamal_wia.kmptoolkit.uploader

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit Q round 2 breaker (contract-lawyer + concurrency-storm) against the round 1 holder fixes of
 * [UploaderEngineRegistry], `UploadClassifierRegistry` and `ClaimsInDoubt.onRelease`. Contracts: "Registering a second
 * engine replaces the first", "`unregister` ... does nothing otherwise. The identity check matters", "registration
 * racing a teardown never leaves a closed engine in the slot" (KDoc of [UploaderEngineRegistry]); "the last-registered
 * classify function" (KDoc of `UploadClassifierRegistry`); "Registers [wake] ... until the handle is disposed"
 * (KDoc of `ClaimsInDoubt.onRelease`).
 */
class RegistryHolderRaceQBreakerR2Test {

    /** Every instance equals every other; the registry must never let that matter. */
    private class EqualDecorator(val inner: UploaderEngine, val index: Int) : UploaderEngine by inner {
        override fun equals(other: Any?): Boolean = other is EqualDecorator
        override fun hashCode(): Int = 1
    }

    private class EqualClassifier(val index: Int) : (UploadResult) -> SettleResult {
        override fun invoke(result: UploadResult): SettleResult = SettleResult.Delivered
        override fun equals(other: Any?): Boolean = other is EqualClassifier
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
    fun aRegisterRacingTheEnginesCloseNeverLeavesTheClosedEngineInTheSlot() = runBlocking {
        withTimeout(120.seconds) {
            repeat(60) { round: Int ->
                val engine: UploaderEngine = newEngine()
                val gate: CountDownLatch = CountDownLatch(1)
                val registrar: Deferred<Unit> = async(Dispatchers.Default) {
                    gate.await(10, TimeUnit.SECONDS)
                    UploaderEngineRegistry.register(engine)
                }
                val closer: Deferred<Unit> = async(Dispatchers.Default) {
                    gate.await(10, TimeUnit.SECONDS)
                    engine.close()
                }
                gate.countDown()
                registrar.await()
                closer.await()
                assertNull(heldBySlot(), "round $round: the engine is closed, so the slot must not keep it (registration racing a teardown)")
                assertNull(UploaderEngineRegistry.current, "round $round: control: the public peek agrees")
            }
            // Control: the slot does hold a live engine, so the assertion above can fail.
            val live: UploaderEngine = newEngine()
            UploaderEngineRegistry.register(live)
            assertSame(live, heldBySlot(), "control: a live engine is held")
        }
    }

    @Test
    fun aLateUnregisterOfTheOldEngineNeverRemovesAnEqualReplacementRegisteredRacingIt() = runBlocking {
        val real: UploaderEngine = newEngine()
        withTimeout(120.seconds) {
            repeat(300) { round: Int ->
                val old: UploaderEngine = EqualDecorator(real, 0)
                val replacement: UploaderEngine = EqualDecorator(real, 1)
                UploaderEngineRegistry.register(old)
                val gate: CountDownLatch = CountDownLatch(1)
                val a: Deferred<Unit> = async(Dispatchers.Default) {
                    gate.await(10, TimeUnit.SECONDS)
                    UploaderEngineRegistry.register(replacement)
                }
                val b: Deferred<Unit> = async(Dispatchers.Default) {
                    gate.await(10, TimeUnit.SECONDS)
                    UploaderEngineRegistry.unregister(old)
                }
                gate.countDown()
                a.await()
                b.await()
                assertSame(replacement, UploaderEngineRegistry.current, "round $round: the replacement survives a late unregister of the engine it replaced (identity check)")
            }
        }
    }

    @Test
    fun aReaderNeverSeesTheRegisteredEngineGoBackToAnOlderEqualOneWhileOneWriterRegistersInOrder() {
        val real: UploaderEngine = newEngine()
        val total: Int = 5_000
        val decorators: List<EqualDecorator> = List(total) { EqualDecorator(real, it) }
        val done: AtomicBoolean = AtomicBoolean(false)
        val violation: MutableStateFlow<String?> = MutableStateFlow(null)
        val reader: Thread = Thread {
            var last: Int = -1
            while (!done.get()) {
                val seen: EqualDecorator = UploaderEngineRegistry.current as? EqualDecorator ?: continue
                if (seen.index < last) {
                    violation.compareAndSet(null, "the slot went back from registration $last to $seen.index")
                    return@Thread
                }
                last = seen.index
            }
        }
        reader.start()
        try {
            decorators.forEach { UploaderEngineRegistry.register(it) }
        } finally {
            done.set(true)
            reader.join(30_000)
        }
        assertTrue(!reader.isAlive, "the reader ended")
        assertNull(violation.value, "publication order of equal registrations")
        assertSame(decorators.last(), UploaderEngineRegistry.current, "the most recent registration wins")
    }

    @Test
    fun theClassifierSlotNeverGoesBackToAnOlderEqualClassifierAndEndsOnTheLastRegistered() {
        val total: Int = 5_000
        val classifiers: List<EqualClassifier> = List(total) { EqualClassifier(it) }
        val done: AtomicBoolean = AtomicBoolean(false)
        val violation: MutableStateFlow<String?> = MutableStateFlow(null)
        UploadClassifierRegistry.register(classifiers[0])
        val reader: Thread = Thread {
            var last: Int = -1
            while (!done.get()) {
                val seen: EqualClassifier = runBlocking { UploadClassifierRegistry.await(0L) } as? EqualClassifier ?: continue
                if (seen.index < last) {
                    violation.compareAndSet(null, "the classifier slot went back from $last to ${seen.index}")
                    return@Thread
                }
                last = seen.index
            }
        }
        reader.start()
        try {
            classifiers.forEach { UploadClassifierRegistry.register(it) }
        } finally {
            done.set(true)
            reader.join(30_000)
        }
        assertTrue(!reader.isAlive, "the reader ended")
        assertNull(violation.value, "publication order of equal classifiers")
        assertSame(classifiers.last(), runBlocking { UploadClassifierRegistry.await(0L) }, "the last-registered classify function is served")
    }

    @Test
    fun aWakeWhoseHandleWasDisposedBeforeAnAnnounceStartedIsNeverCalledByIt() {
        val rounds: Int = 4_000
        val wakeCalls: AtomicReferenceArray<Boolean> = AtomicReferenceArray(rounds)
        val disposedAt: AtomicLongArrayBox = AtomicLongArrayBox(rounds)
        val ticket: AtomicLong = AtomicLong(0)
        val announceStart: ThreadLocal<Long> = ThreadLocal.withInitial { 0L }
        val violation: MutableStateFlow<String?> = MutableStateFlow(null)
        val done: AtomicBoolean = AtomicBoolean(false)
        val called: AtomicInteger = AtomicInteger(0)
        val claims: ClaimsInDoubt = ClaimsInDoubt
        val before: Int = claims.wakeCount
        // Control: a registered wake is called by an announce, and a disposed one is not (the check below can fail).
        val control: AtomicInteger = AtomicInteger(0)
        val controlHandle = claims.onRelease { control.incrementAndGet() }
        claims.announceRelease()
        assertEquals(1, control.get(), "control: a registered wake is called")
        controlHandle.dispose()
        claims.announceRelease()
        assertEquals(1, control.get(), "control: a disposed wake is not called")
        val announcer: Thread = Thread {
            while (!done.get()) {
                announceStart.set(ticket.get())
                claims.announceRelease()
            }
        }
        announcer.start()
        try {
            repeat(rounds) { index: Int ->
                val handle = claims.onRelease {
                    called.incrementAndGet()
                    wakeCalls.set(index, true)
                    val at: Long = disposedAt.get(index)
                    if (at != 0L && at <= announceStart.get()) violation.compareAndSet(null, "wake $index called by an announce that started (ticket ${announceStart.get()}) after its dispose returned (ticket $at)")
                }
                handle.dispose()
                disposedAt.set(index, ticket.incrementAndGet())
            }
        } finally {
            done.set(true)
            announcer.join(30_000)
        }
        assertTrue(!announcer.isAlive, "the announcer ended")
        assertNull(violation.value, "a disposed wake is out of every later announce")
        assertEquals(before, claims.wakeCount, "no registration leaks")
    }

    /** A tiny array of longs with volatile semantics, so the writer's ticket reaches the announcer. */
    private class AtomicLongArrayBox(size: Int) {
        private val cells: java.util.concurrent.atomic.AtomicLongArray = java.util.concurrent.atomic.AtomicLongArray(size)
        fun get(index: Int): Long = cells.get(index)
        fun set(index: Int, value: Long) = cells.set(index, value)
    }
}
