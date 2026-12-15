package io.github.jamal_wia.kmptoolkit.storage

import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.StoreReadGate
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The in-process read gate of a store on a host that cannot replace an open file (Windows), run here with the gate forced
 * on so every host checks it. Ordering is driven by latches and by waiting for a thread to reach the wait it is meant to be
 * in; no verdict depends on a duration (the hang bound only ends a test that would never finish).
 */
class StoreReadGateTest {

    private companion object {
        const val HANG_SECONDS: Long = 120
        /** Longer than any test: the reads here must be held by the gate, never let through by its fallback. */
        const val NEVER_FALLS_BACK_MILLIS: Long = 600_000
    }

    private fun await(latch: CountDownLatch, what: String) {
        assertTrue(latch.await(HANG_SECONDS, TimeUnit.SECONDS), "hang: $what")
    }

    private fun awaitState(thread: Thread, state: Thread.State, what: String) {
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        val until: Long = System.nanoTime() + HANG_SECONDS * 1_000_000_000L
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        while (thread.state != state && System.nanoTime() < until) Thread.onSpinWait()
        assertEquals(state, thread.state, "hang: $what")
    }

    @Test
    fun `a write waits for the reads that started and holds off the reads that come after it`() {
        val gate = StoreReadGate(enabled = true, readerWaitMillis = NEVER_FALLS_BACK_MILLIS)
        val events: MutableList<String> = CopyOnWriteArrayList()
        val firstReadIn = CountDownLatch(1)
        val releaseFirstRead = CountDownLatch(1)
        val first = thread(name = "gate-read-1") {
            gate.read("k") { events += "read-1-in"; firstReadIn.countDown(); await(releaseFirstRead, "release of read 1"); events += "read-1-out" }
        }
        await(firstReadIn, "read 1 in")
        val writer = thread(name = "gate-write") { gate.write("k") { events += "write-in"; events += "write-out" } }
        awaitState(writer, Thread.State.WAITING, "the write queued behind read 1")
        val second = thread(name = "gate-read-2") { gate.read("k") { events += "read-2-in" } }
        awaitState(second, Thread.State.TIMED_WAITING, "read 2 queued behind the write")

        assertEquals(listOf("read-1-in"), events.toList(), "neither the write nor the later read got in while read 1 is open")
        releaseFirstRead.countDown()
        listOf(first, writer, second).forEach { it.join(TimeUnit.SECONDS.toMillis(HANG_SECONDS)) }
        assertEquals(listOf("read-1-in", "read-1-out", "write-in", "write-out", "read-2-in"), events.toList())
    }

    @Test
    fun `a read held up by a long write reads without the gate instead of waiting for it`() {
        val gate = StoreReadGate(enabled = true, readerWaitMillis = 1L)
        val readEntered = CountDownLatch(1)
        val writer = thread(name = "gate-long-write") {
            gate.write("k") { await(readEntered, "the read entering during the write") }
        }
        awaitState(writer, Thread.State.TIMED_WAITING, "the write holding the gate")
        val reader = thread(name = "gate-fallback-read") { gate.read("k") { readEntered.countDown() } }
        listOf(writer, reader).forEach { it.join(TimeUnit.SECONDS.toMillis(HANG_SECONDS)) }
        assertEquals(0L, readEntered.count, "the read ran while the write still held the gate")
    }

    @Test
    fun `a disabled gate lets reads and writes overlap and keeps no state`() {
        val gate = StoreReadGate(enabled = false)
        val inside = CountDownLatch(1)
        val writer = thread(name = "gate-off-write") {
            gate.write("k") { await(inside, "a read inside the write") }
        }
        awaitState(writer, Thread.State.TIMED_WAITING, "the write running")
        gate.read("k") { inside.countDown() }
        writer.join(TimeUnit.SECONDS.toMillis(HANG_SECONDS))
        assertEquals(0L, inside.count)
    }

    @Test
    fun `gates of two files do not hold each other`() {
        val gate = StoreReadGate(enabled = true, readerWaitMillis = NEVER_FALLS_BACK_MILLIS)
        val ran = AtomicBoolean(false)
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = thread(name = "gate-a-write") { gate.write("a") { inside.countDown(); await(release, "release") } }
        await(inside, "write a in")
        gate.read("b") { ran.set(true) }
        release.countDown()
        writer.join(TimeUnit.SECONDS.toMillis(HANG_SECONDS))
        assertTrue(ran.get())
    }

    @Test
    fun `puts all succeed while four readers never stop, and no read fails or sees a torn file`() = runBlocking<Unit> {
        val directory: File = Files.createTempDirectory("kmptoolkit-gate").toFile()
        try {
            val storage: KeyValueStorage = JvmKeyValueStorage(
                File(directory, "g.kmptoolkit.storage.properties"),
                Dispatchers.IO,
                readGate = StoreReadGate(enabled = true, readerWaitMillis = NEVER_FALLS_BACK_MILLIS),
            )
            val first: String = "a".repeat(20_000)
            val second: String = "b".repeat(20_000)
            val stop = AtomicBoolean(false)
            val problems: MutableList<String> = CopyOnWriteArrayList()
            withTimeout(HANG_SECONDS * 1_000) {
                val readers = List(4) {
                    async(Dispatchers.Default) {
                        while (!stop.get()) {
                            when (val result: StorageResult<String?> = storage.get("k")) {
                                is StorageResult.Failure -> problems += "read failed: ${result.error}"
                                is StorageResult.Success -> {
                                    val value: String? = result.value
                                    if (value != null && value != first && value != second) problems += "torn value of ${value.length} chars"
                                }
                            }
                        }
                    }
                }
                launch(Dispatchers.Default) {
                    repeat(100) { step: Int ->
                        val result: StorageResult<Unit> = storage.put("k", if (step % 2 == 0) first else second)
                        if (result is StorageResult.Failure) problems += "put $step failed: ${result.error}"
                    }
                    stop.set(true)
                }.join()
                readers.awaitAll()
            }
            assertEquals(emptyList(), problems.take(5))
        } finally {
            directory.deleteRecursively()
        }
    }
}
