package io.github.jamal_wia.kmptoolkit.uploader

import java.lang.ref.WeakReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit Q round 3 breaker (resource-starvation + lifecycle-chaos). Contracts: `UploaderEngineRegistry` KDoc ("Registering a second
 * engine replaces the first", "close clears the slot", "an engine stopped that way ... is unregistered", a cancelled scope must not
 * "keep the engine, its store and its handlers reachable from a global" - comment of `EngineLifecycle`), `ClaimsInDoubt.onRelease`
 * ("until the handle is disposed", "Entries live for one claim write"), `await` ("giving up after the timeout").
 * Every claim carries a control that can fail.
 */
class RegistryLeakQBreakerR3Test {

    private val parent: Job = Job()

    @AfterTest
    fun cleanUp() {
        UploaderEngineRegistry.current?.let { UploaderEngineRegistry.unregister(it) }
        parent.cancel()
    }

    private class Decorator(val inner: UploaderEngine) : UploaderEngine by inner {
        val ballast: ByteArray = ByteArray(64 * 1024)
    }

    private fun newEngine(scope: CoroutineScope): UploaderEngine =
        testEngine(TestUploaderStore(), listOf(TestHandler()), scope)

    private fun subscribers(owner: Class<*>, field: String): Int {
        val f = owner.getDeclaredField(field).apply { isAccessible = true }
        val target: Any? = if (java.lang.reflect.Modifier.isStatic(f.modifiers)) f.get(null) else f.get(owner.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null))
        return (target as MutableStateFlow<*>).subscriptionCount.value
    }

    private fun registrySubscribers(): Int = subscribers(UploaderEngineRegistry::class.java, "slot")

    private fun gcUntil(condition: () -> Boolean): Boolean {
        val pressure: MutableList<ByteArray> = ArrayList()
        repeat(600) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    private suspend fun eventually(what: String, condition: () -> Boolean) {
        withTimeout(30.seconds) { while (!condition()) yield() }
        assertTrue(condition(), what)
    }

    @Test
    fun awaitsThatTimeOutOrAreCancelledLeaveNoSubscriberInTheEngineSlot() = runBlocking {
        val before: Int = registrySubscribers()
        assertNull(UploaderEngineRegistry.await(1.milliseconds), "nothing is registered")
        assertEquals(before, registrySubscribers(), "a timed-out await left its subscriber behind")
        // Control: a parked await IS a subscriber, so the count can fail.
        val parked: Job = launch(Dispatchers.Default, start = CoroutineStart.DEFAULT) { UploaderEngineRegistry.await(60.seconds) }
        eventually("control: a parked await subscribes") { registrySubscribers() == before + 1 }
        parked.cancelAndJoin()
        assertEquals(before, registrySubscribers(), "a cancelled await left its subscriber")
    }

    @Test
    fun enginesReplacedInTheSlotAreCollectedAndOnlyTheCurrentOneIsHeld() = runBlocking {
        val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + Job(parent))
        val shared: UploaderEngine = newEngine(scope)
        val refs: MutableList<WeakReference<Decorator>> = ArrayList()
        repeat(2) { refs += WeakReference(Decorator(shared).also { UploaderEngineRegistry.register(it) }) }
        val last: WeakReference<Decorator> = refs.last()
        assertTrue(gcUntil { refs.dropLast(1).all { it.get() == null } }, "replaced registrations were retained: ${refs.dropLast(1).count { it.get() != null }} of ${refs.size - 1}")
        assertNotNull(last.get(), "control: the registered decorator must stay reachable through the registry")
        assertTrue(UploaderEngineRegistry.current === last.get())
        UploaderEngineRegistry.unregister(last.get()!!)
        assertTrue(gcUntil { last.get() == null }, "an unregistered engine stays reachable from the registry")
    }

    @Test
    fun startedEnginesClosedOrCancelledLeaveNoReleaseWakeAndAreCollected() = runBlocking {
        val baseline: Int = ClaimsInDoubt.wakeCount
        val kept: MutableList<UploaderEngine> = ArrayList()
        val keptScope: CoroutineScope = CoroutineScope(Dispatchers.Default + Job(parent))
        repeat(5) { kept += newEngine(keptScope).also { it.start() } }
        assertEquals(baseline + 5, ClaimsInDoubt.wakeCount, "control: a started engine holds a release wake")
        val refs: MutableList<WeakReference<UploaderEngine>> = ArrayList()
        // Every combination of: closed or cancelled, started again after the end, registered after the end.
        repeat(8) { round: Int ->
            val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + Job(parent))
            val engine: UploaderEngine = newEngine(scope)
            refs += WeakReference(engine)
            engine.start()
            if (round and 1 == 0) engine.close() else scope.coroutineContext[Job]!!.cancel()
            if (round and 2 != 0) engine.start() // start after the end must register nothing
            if (round and 4 != 0) UploaderEngineRegistry.register(engine) // register after the end must be ignored
        }
        eventually("wakes of closed or cancelled engines were not released: ${ClaimsInDoubt.wakeCount - baseline - 5} extra") {
            ClaimsInDoubt.wakeCount == baseline + 5
        }
        assertNull(UploaderEngineRegistry.current, "an ended engine is registered")
        assertTrue(gcUntil { refs.all { it.get() == null } }, "ended engines still reachable from a global: ${refs.count { it.get() != null }} of ${refs.size}")
        assertEquals(5, kept.size)
        keptScope.coroutineContext[Job]!!.cancel()
        eventually("the kept engines release their wakes too") { ClaimsInDoubt.wakeCount == baseline }
    }

    @Test
    fun claimsInDoubtReservationsAndWakeHandlesLeaveNothingBehind() {
        val held = ClaimsInDoubt::class.java.getDeclaredField("held").apply { isAccessible = true }
        val map: () -> Map<*, *> = { (held.get(ClaimsInDoubt) as MutableStateFlow<*>).value as Map<*, *> }
        val start: Int = map().size
        val granted: MutableList<Pair<String, Long>> = ArrayList()
        repeat(2) { i: Int ->
            val id = "leak-$i"
            granted += id to ClaimsInDoubt.reserve(id, 5L)
            if (i == 0) granted += id to ClaimsInDoubt.reserve(id, 5L)
        }
        assertEquals(start + 2, map().size, "control: reservations are held")
        granted.forEach { (id, lease) -> ClaimsInDoubt.drop(id, lease) }
        assertEquals(start, map().size, "dropped reservations left map entries")
        // drop of something never reserved must not create an entry
        ClaimsInDoubt.drop("never", 9L)
        assertEquals(start, map().size)

        val baseline: Int = ClaimsInDoubt.wakeCount
        val handles: MutableList<DisposableHandle> = ArrayList()
        val refs: MutableList<WeakReference<() -> Unit>> = ArrayList()
        repeat(2) {
            val ballast = ByteArray(2048)
            val wake: () -> Unit = { ballast.size }
            refs += WeakReference(wake)
            handles += ClaimsInDoubt.onRelease(wake)
        }
        assertEquals(baseline + 2, ClaimsInDoubt.wakeCount, "control: wakes are registered")
        handles.forEach { it.dispose() }
        handles.forEach { it.dispose() } // idempotent
        assertEquals(baseline, ClaimsInDoubt.wakeCount, "disposed wakes remain registered")
        handles.clear() // the handles go too: a disposed registration must then be collectable (the kept-handle case is suspect r3-Q6)
        assertTrue(gcUntil { refs.all { it.get() == null } }, "a disposed wake callback is still reachable from ClaimsInDoubt: ${refs.count { it.get() != null }} of ${refs.size}")
    }

    private class Classify(val tag: Int) : (UploadResult) -> SettleResult {
        val ballast: ByteArray = ByteArray(16 * 1024)
        override fun invoke(result: UploadResult): SettleResult = SettleResult.Delivered
        override fun equals(other: Any?): Boolean = other is Classify
        override fun hashCode(): Int = 1
    }

    private fun registerClassifiers(count: Int, refs: MutableList<WeakReference<Classify>>) {
        repeat(count) { i: Int ->
            val classify = Classify(i)
            refs += WeakReference(classify)
            UploadClassifierRegistry.register(classify)
        }
    }

    @Test
    fun theClassifierSlotKeepsNoSubscriberAfterExpiredAndCancelledAwaitsAndCollectsReplacedClassifiers() = runBlocking {
        val before: Int = subscribers(UploadClassifierRegistry::class.java, "slot")
        val registeredNow: Boolean = UploadClassifierRegistry.await(0L) != null
        if (!registeredNow) {
            assertNull(UploadClassifierRegistry.await(1L))
            assertEquals(before, subscribers(UploadClassifierRegistry::class.java, "slot"), "an expired await left its subscriber")
            val parked: Job = launch(Dispatchers.Default) { UploadClassifierRegistry.await(60_000L) }
            eventually("control: a parked await subscribes") { subscribers(UploadClassifierRegistry::class.java, "slot") == before + 1 }
            parked.cancelAndJoin()
            assertEquals(before, subscribers(UploadClassifierRegistry::class.java, "slot"), "a cancelled await left its subscriber")
        } else {
            // The slot is process-wide and never cleared: another class of this JVM already registered. Only the replacement part runs.
            assertNotNull(UploadClassifierRegistry.await(0L))
        }
        val refs: MutableList<WeakReference<Classify>> = ArrayList()
        registerClassifiers(2, refs)
        assertTrue(gcUntil { refs.dropLast(1).all { it.get() == null } }, "replaced classifiers retained: ${refs.dropLast(1).count { it.get() != null }} of ${refs.size - 1}")
        assertNotNull(refs.last().get(), "control: the registered classifier stays reachable")
        assertTrue(UploadClassifierRegistry.await(0L) === refs.last().get())
        assertEquals(before, subscribers(UploadClassifierRegistry::class.java, "slot"))
    }

    private fun heldBySlot(): UploaderEngine? {
        val field = UploaderEngineRegistry::class.java.getDeclaredField("slot").apply { isAccessible = true }
        val holder: Any = (field.get(null) as MutableStateFlow<*>).value ?: return null
        return holder.javaClass.getDeclaredField("engine").apply { isAccessible = true }.get(holder) as UploaderEngine
    }

    private fun registerLiveThenEnd(round: Int, refs: MutableList<WeakReference<UploaderEngine>>): Job {
        val job: Job = Job(parent)
        val engine: UploaderEngine = newEngine(CoroutineScope(Dispatchers.Default + job))
        refs += WeakReference(engine)
        engine.start()
        UploaderEngineRegistry.register(engine)
        assertTrue(heldBySlot() === engine, "control: round $round, the live engine is held by the slot")
        return job
    }

    /** `EngineLifecycle`: an engine whose owning scope is cancelled without close() "is unregistered" and must not stay reachable from the global. */
    @Test
    fun anEngineWhoseScopeIsCancelledWhileRegisteredLeavesTheSlotAndIsCollected() = runBlocking {
        val refs: MutableList<WeakReference<UploaderEngine>> = ArrayList()
        val job: Job = registerLiveThenEnd(0, refs)
        job.cancel()
        eventually("the slot still holds an engine whose scope was cancelled") { heldBySlot() == null }
        assertNull(UploaderEngineRegistry.current)
        assertTrue(gcUntil { refs.all { it.get() == null } }, "cancelled registered engines still reachable: ${refs.count { it.get() != null }} of ${refs.size}")
    }
}
