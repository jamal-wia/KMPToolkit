package io.github.jamal_wia.kmptoolkit.audio.player

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSRunLoop
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSTimeInterval
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile

// Shared helpers of the iOS engine tests. The test runner's thread is the main thread and does not pump the main
// queue by itself, while an AVPlayerItem only becomes ready and the engine only runs its main-thread steps when the
// main run loop turns. So a test that needs real loads runs its body on Dispatchers.Default and lets the main thread
// spin the run loop until the body ends (the AvPlayerEngineFailedLoadTest pattern).

/** Every wait in these tests is bounded, so a hang fails the test in seconds instead of stalling the run. */
internal const val IOS_TEST_BOUND_SECONDS: Double = 30.0
private const val PUMP_SLICE_SECONDS: Double = 0.02

internal fun newEngine(): AvPlayerEngine = AvPlayerEngine(
    assetBundle = NSBundle.mainBundle,
    assetSubdirectories = emptyList(),
    managesAudioSession = false,
)

/** The wall clock, read only to enforce a hang bound; no assertion depends on how long anything took. */
private fun nowSeconds(): NSTimeInterval =
    // timing-hygiene-ignore: TH2 bound the only use of real time in these helpers is the hang bound of a bounded wait
    NSDate().timeIntervalSince1970

/** Runs the main run loop for one short slice; call it on the main (test) thread only. */
internal fun pumpMainOnce() {
    NSRunLoop.currentRunLoop.runMode(
        NSDefaultRunLoopMode,
        beforeDate = NSDate.dateWithTimeIntervalSinceNow(PUMP_SLICE_SECONDS),
    )
}

/** Pumps the main run loop for [slices] slices, calling [check] after each; for sampling an invariant. */
internal fun pumpMainSlices(slices: Int, check: () -> Unit) {
    repeat(slices) {
        pumpMainOnce()
        check()
    }
}

/** Pumps the main run loop until [condition] holds; fails after the bound. Main (test) thread only. */
internal fun pumpMainUntil(message: String, condition: () -> Boolean) {
    val deadline: NSTimeInterval = nowSeconds() + IOS_TEST_BOUND_SECONDS
    while (!condition()) {
        check(nowSeconds() < deadline) { "Timed out: $message" }
        pumpMainOnce()
    }
}

/**
 * Runs [body] on [Dispatchers.Default] while the calling (main) thread pumps the main run loop, until [body]
 * completes; rethrows its failure. Fails after the bound.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> runPumped(body: suspend CoroutineScope.() -> T): T {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val running: Deferred<T> = scope.async(block = body)
        val deadline: NSTimeInterval = nowSeconds() + IOS_TEST_BOUND_SECONDS
        while (!running.isCompleted && nowSeconds() < deadline) pumpMainOnce()
        check(running.isCompleted) { "The test body did not finish within $IOS_TEST_BOUND_SECONDS s" }
        return running.getCompleted()
    } finally {
        scope.cancel()
    }
}

private var mediaProbe: Boolean? = null

/**
 * Whether this test environment can play any media at all. The Gradle-spawned iOS simulator of the first run (round 1,
 * tmp/grp-d/g1.log) failed EVERY item, even /System/Library/Sounds/Ping.aiff, with AVFoundation -11800 / OSStatus -12746,
 * so a test that needs a ready item cannot say anything there. Those tests call this first and, when media does not work,
 * return early after printing a MEDIA-UNAVAILABLE line: they are then vacuous and the report says so. Main (test) thread only.
 */
internal fun mediaAvailable(): Boolean {
    mediaProbe?.let { return it }
    val wav: WavFixture = WavFixture.create(durationMs = 200)
    val ok: Boolean = try {
        runPumped { runCatching { newEngine().also { it.load(AudioSource.File(wav.path)) }.release() }.isSuccess }
    } finally {
        wav.delete()
    }
    mediaProbe = ok
    if (!ok) println("MEDIA-UNAVAILABLE: this environment cannot load a local WAV; media-dependent iOS engine tests are vacuous")
    return ok
}

/** [runPumped] for a body that needs a ready item; returns at once (vacuously) when [mediaAvailable] is false. */
internal fun runPumpedWithMedia(body: suspend CoroutineScope.() -> Unit) {
    if (mediaAvailable()) runPumped(body)
}

/** Suspends (real time, on the caller's dispatcher) until [condition] holds; fails after the bound. */
internal suspend fun awaitCondition(message: String, condition: () -> Boolean) {
    try {
        withTimeout((IOS_TEST_BOUND_SECONDS * 1000).toLong()) {
            while (!condition()) delay(5)
        }
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Timed out: $message")
    }
}

/** A listener that records what the engine told it, in order. Thread-safe. */
internal class EventLog : PlaybackEngineListener {
    private val recorded: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())

    /** Everything reported, buffering changes included. */
    val all: List<String> get() = recorded.value

    /** Completions and failures only (buffering depends on the simulator's audio route and is not asserted). */
    val outcomes: List<String> get() = recorded.value.filterNot { entry: String -> entry.startsWith("buffering") }

    override fun onCompleted() {
        recorded.update { it + "completed" }
    }

    override fun onFailed(cause: Throwable) {
        recorded.update { it + "failed:${cause.message}" }
    }

    override fun onBufferingChanged(isBuffering: Boolean) {
        recorded.update { it + "buffering:$isBuffering" }
    }
}

internal fun postFailure(item: AVPlayerItem, domain: String, code: Long) {
    val error: NSError = NSError.errorWithDomain(domain, code = code, userInfo = null)
    NSNotificationCenter.defaultCenter.postNotificationName(
        AVPlayerItemFailedToPlayToEndTimeNotification,
        `object` = item,
        userInfo = mapOf<Any?, Any?>(AVPlayerItemFailedToPlayToEndTimeErrorKey to error),
    )
}

internal fun postFailureWithoutError(item: AVPlayerItem) {
    NSNotificationCenter.defaultCenter.postNotificationName(
        AVPlayerItemFailedToPlayToEndTimeNotification,
        `object` = item,
        userInfo = null,
    )
}

internal fun postPlayedToEnd(item: AVPlayerItem) {
    NSNotificationCenter.defaultCenter.postNotificationName(
        AVPlayerItemDidPlayToEndTimeNotification,
        `object` = item,
        userInfo = null,
    )
}

/**
 * A silent mono 16-bit PCM WAV file in a directory this object created, which [delete] removes. A real, local,
 * instantly loadable source for the engine tests, with no committed binary.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class WavFixture private constructor(private val directory: String, val path: String) {

    fun delete() {
        NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
    }

    companion object {
        private const val SAMPLE_RATE: Int = 8_000
        private const val HEADER_SIZE: Int = 44

        fun create(durationMs: Int = 2_000): WavFixture {
            // timing-hygiene-ignore: TH4 create makes the test's own uniquely named directory and deletes it in delete()
            val directory: String = NSTemporaryDirectory() + "kmptoolkit-audio-" + NSUUID().UUIDString
            check(
                NSFileManager.defaultManager.createDirectoryAtPath(
                    directory,
                    withIntermediateDirectories = true,
                    attributes = null,
                    error = null,
                )
            ) { "could not create $directory" }
            val path = "$directory/silence.wav"
            val dataSize: Int = SAMPLE_RATE * 2 * durationMs / 1000
            val bytes = ByteArray(HEADER_SIZE + dataSize)
            fun putAscii(offset: Int, text: String) = text.forEachIndexed { i: Int, c: Char -> bytes[offset + i] = c.code.toByte() }
            fun putInt(offset: Int, value: Int) = repeat(4) { i: Int -> bytes[offset + i] = (value shr (8 * i)).toByte() }
            fun putShort(offset: Int, value: Int) = repeat(2) { i: Int -> bytes[offset + i] = (value shr (8 * i)).toByte() }
            putAscii(0, "RIFF")
            putInt(4, 36 + dataSize)
            putAscii(8, "WAVE")
            putAscii(12, "fmt ")
            putInt(16, 16)
            putShort(20, 1) // PCM
            putShort(22, 1) // mono
            putInt(24, SAMPLE_RATE)
            putInt(28, SAMPLE_RATE * 2)
            putShort(32, 2)
            putShort(34, 16)
            putAscii(36, "data")
            putInt(40, dataSize)
            val data: NSData = bytes.usePinned { pinned ->
                NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
            }
            check(data.writeToFile(path, atomically = true)) { "could not write $path" }
            return WavFixture(directory, path)
        }
    }
}
