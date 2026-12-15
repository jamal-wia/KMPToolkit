package io.github.jamal_wia.kmptoolkit.buildlogic

import java.util.Locale

/** One collection of a test worker, as its log has it: when, how much stayed in use, the heap then, how long it took. */
internal class GcPause(
    val atMs: Long,
    val beforeMb: Int,
    val afterMb: Int,
    val heapMb: Int,
    val pauseMs: Double,
    /** `true` when code asked for the collection (`System.gc()`, a heap histogram): it says nothing about memory. */
    val requested: Boolean = false,
)

/**
 * A test class a worker ran. [endedAt] is `0` while it runs. Written by the Gradle test-event thread and read by the
 * watchdog thread, hence the volatile field.
 */
internal class ClassRun(
    val executor: String,
    val className: String,
    val startedAt: Long,
    // low-level-sync: blocking-thread - written by Gradle's test-event thread, read by the watchdog's own thread
    @Volatile var endedAt: Long = 0L,
)

// A worker's log is written with `-Xlog:gc:file=...:tm`: every line starts with the wall-clock milliseconds.
private val gcPauseLine: Regex = Regex("""^\[(\d+)ms] GC\(\d+\) Pause (.*?) (\d+)M->(\d+)M\((\d+)M\) ([\d.,]+)ms$""")

/** The causes HotSpot logs for a collection that code asked for, as the log writes them. */
private val REQUESTED_CAUSES: List<String> =
    listOf("(System.gc())", "(Heap Inspection Initiated GC)", "(Heap Dump Initiated GC)", "(Diagnostic Command)")

/** The collection a log line reports, or `null` for any other line (a concurrent phase, a header, a half line). */
internal fun gcPauseOf(line: String): GcPause? = gcPauseLine.matchEntire(line.trim())?.let { match: MatchResult ->
    val (at: String, what: String, before: String, after: String, heap: String, pause: String) = match.destructured
    val requested: Boolean = REQUESTED_CAUSES.any { cause: String -> what.contains(cause) }
    GcPause(at.toLong(), before.toInt(), after.toInt(), heap.toInt(), pause.replace(',', '.').toDouble(), requested)
}

/**
 * The classes after which memory stayed in use, most first: "megabytes, class". A collection after which the heap
 * never again got as low is a step up; the step is shared by the classes that ran between it and the next collection.
 * A step is only as sharp as the collections are frequent, so a class named here ran when the memory was taken, it
 * is not proven to have taken it.
 */
internal fun memoryGrowthByClass(pauses: List<GcPause>, classes: List<ClassRun>): List<Pair<Double, String>> {
    val floors = IntArray(pauses.size)
    var floor: Int = Int.MAX_VALUE
    for (index: Int in pauses.indices.reversed()) {
        floor = minOf(floor, pauses[index].afterMb)
        floors[index] = floor
    }
    val growth: MutableMap<String, Double> = HashMap()
    for (index: Int in 0 until pauses.size - 1) {
        val step: Int = floors[index + 1] - floors[index]
        if (step <= 0) continue
        val from: Long = pauses[index].atMs
        val to: Long = pauses[index + 1].atMs
        val during: List<ClassRun> = classes
            .filter { it.startedAt <= to && (it.endedAt == 0L || it.endedAt >= from) }
            .ifEmpty { listOfNotNull(classes.filter { it.startedAt <= to }.maxByOrNull { it.startedAt }) }
        during.forEach { growth.merge(it.className, step.toDouble() / during.size, Double::plus) }
    }
    return growth.entries.sortedByDescending { it.value }.map { it.value to it.key }
}

/** What stays in use between collections: the highest level that 20 collections in a row did not get under. */
internal fun retainedMb(pauses: List<GcPause>): Int {
    if (pauses.isEmpty()) return 0
    val window: Int = minOf(20, pauses.size)
    return (0..pauses.size - window).maxOf { start: Int -> (start until start + window).minOf { pauses[it].afterMb } }
}

/** A heap size as `-Xmx` writes it (`512m`, `2g`, `65536k`, plain bytes), in megabytes; `null` when unset or unreadable. */
internal fun megabytesOf(heapSize: String?): Int? {
    val match: MatchResult = Regex("""(\d+)([kKmMgG]?)""").matchEntire(heapSize?.trim() ?: return null) ?: return null
    val number: Long = match.groupValues[1].toLong()
    return when (match.groupValues[2].lowercase(Locale.ROOT)) {
        "g" -> number * 1024
        "m" -> number
        "k" -> number / 1024
        else -> number / (1024 * 1024)
    }.toInt()
}

/** Why a worker is out of memory: the evidence the message quotes. */
internal class OutOfMemoryVerdict(
    /** The share of the window the worker spent collecting, `0.0..1.0`. */
    val collecting: Double,
    /** The average percent of its heap a collection gave back. */
    val freedPercent: Double,
    /** The lowest level that stayed in use in the window. */
    val heldMb: Int,
    val heapMb: Int,
)

/**
 * Whether a worker whose collections are [pauses] is out of memory at [nowMs]. It is when over the last [windowMs] it
 * spent at least half of the time collecting AND each collection got back less than 5% of the heap. How full the heap
 * looks is no measure (a 64 MB heap refuses allocations at 45 MB), and much time collecting alone is not enough: a
 * test that makes a lot of garbage collects often and gets most of the heap back each time. A collection that code asked
 * for (`System.gc()` in a test that waits for a weak reference, a heap histogram) is not counted at all: it gets nothing
 * back because there is no garbage, which is the test's own doing and not a full heap (a worker holding 68 of 354 MB
 * was ended as out of memory by 450 such calls). A log that is not yet a whole window long says nothing.
 */
internal fun outOfMemoryVerdictOf(pauses: List<GcPause>, nowMs: Long, windowMs: Long): OutOfMemoryVerdict? {
    val recent: List<GcPause> = pauses.filter { it.atMs >= nowMs - windowMs && !it.requested }
    if (recent.isEmpty() || pauses.first().atMs > nowMs - windowMs) return null
    val collecting: Double = recent.sumOf { it.pauseMs } / windowMs
    val freedPercent: Double = recent.sumOf { maxOf(0, it.beforeMb - it.afterMb) * 100.0 / it.heapMb } / recent.size
    if (collecting < 0.5 || freedPercent >= 5.0) return null
    return OutOfMemoryVerdict(collecting, freedPercent, recent.minOf { it.afterMb }, recent.last().heapMb)
}
