package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.AtomicInt
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.value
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.AVAssetWriter
import platform.AVFoundation.AVAssetWriterInput
import platform.AVFoundation.AVAssetWriterInputPixelBufferAdaptor
import platform.AVFoundation.AVAssetWriterStatusCompleted
import platform.AVFoundation.AVFileTypeQuickTimeMovie
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVVideoCodecKey
import platform.AVFoundation.AVVideoCodecTypeH264
import platform.AVFoundation.AVVideoHeightKey
import platform.AVFoundation.AVVideoWidthKey
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMTimeZero
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHashTable
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSRunLoop
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSTimeInterval
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import platform.Foundation.timeIntervalSince1970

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
internal fun pumpMainUntil(
    message: String,
    boundSeconds: Double = IOS_TEST_BOUND_SECONDS,
    condition: () -> Boolean,
) {
    val deadline: NSTimeInterval = nowSeconds() + boundSeconds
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

/** The hang bound of [collectGarbageUntil]; below the bound of [runPumped], so its failure carries the counts. */
private const val COLLECT_BOUND_MS: Long = 20_000L

/**
 * Collects garbage, turning the main queue after every collection (Kotlin/Native releases Objective-C objects there),
 * until [condition] holds: the wait for "released", which no fixed number of collections can promise. Returns after the
 * hang bound too, so that the caller's assertion reports what is still alive.
 *
 * [condition] is deliberately not suspending: what a suspending function has read can stay in its saved state across its
 * next suspension. A loop that read `allObjects` (an array retaining every object in it) and suspended in one function
 * was observed to keep alive for good every object it had once counted alive, so the count made the leak it reported.
 */
@OptIn(NativeRuntimeApi::class)
internal suspend fun collectGarbageUntil(boundMs: Long = COLLECT_BOUND_MS, condition: () -> Boolean) {
    withTimeoutOrNull(boundMs) {
        do {
            GC.collect()
            repeat(5) { withContext(Dispatchers.Main) { } }
            val done: Boolean = condition()
            if (!done) delay(5)
        } while (!done)
    }
}

/** The number of live objects of a weak [table]; a plain function on purpose, see [collectGarbageUntil]. */
@OptIn(BetaInteropApi::class)
internal fun liveObjects(table: NSHashTable): Int = autoreleasepool { table.allObjects.size }

/**
 * Suspends until a second, live engine's monitor has ticked [intervals] times (it reads [AvPlayerEngine.stalledOf]
 * once per 50 ms tick): real monitor intervals, counted instead of slept, for "nothing happened since" checks.
 * The live engine plays [moviePath] and is released again.
 */
internal suspend fun awaitMonitorIntervals(moviePath: String, intervals: Int = 5) {
    val live: AvPlayerEngine = newEngine()
    live.load(AudioSource.File(moviePath))
    val ticks = AtomicInt(0)
    live.stalledOf = { _: AVPlayer ->
        ticks.addAndGet(1)
        false
    }
    try {
        awaitCondition("$intervals monitor intervals of a live engine") { ticks.value >= intervals }
    } finally {
        live.release()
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
 * A silent video-only H.264 QuickTime movie in a directory this object created, which [delete] removes: a real, local,
 * loadable source for the engine tests, with no committed binary. Ported from the video module's `writeTestMovie`.
 *
 * It is a VIDEO-only movie on purpose: the standalone iOS simulator Gradle starts cannot render an audio track (every
 * audio item fails with AVFoundation -11800 / underlying OSStatus -12746, even a system AIFF; advice-1), while it loads,
 * plays, seeks and completes a video item. What the engine tests prove (sessions, main-thread discipline, failure and
 * stall reports, seek hold, looping) is item and player level and does not depend on the track type.
 *
 * Create it on the main (test) thread, outside [runPumped]: writing pumps the run loop itself.
 */
@OptIn(ExperimentalForeignApi::class)
internal class SilentMovieFixture private constructor(
    private val directory: String,
    val path: String,
    val durationMs: Long,
) {

    fun delete() {
        NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
    }

    companion object {
        private const val WIDTH: Int = 64
        private const val HEIGHT: Int = 64
        private const val FPS: Int = 30
        private const val WRITER_BOUND_SECONDS: Double = 10.0

        /** One frame of the fixture, the tolerance a duration read may differ by. */
        const val FRAME_MS: Long = 1_000L / FPS

        fun create(durationMs: Int = 2_000): SilentMovieFixture {
            val frameCount: Int = FPS * durationMs / 1_000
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
            val path = "$directory/silence.mov"
            val writer = AVAssetWriter(
                uRL = NSURL.fileURLWithPath(path),
                fileType = checkNotNull(AVFileTypeQuickTimeMovie),
                error = null,
            )
            val input = AVAssetWriterInput(
                mediaType = checkNotNull(AVMediaTypeVideo),
                outputSettings = mapOf<Any?, Any?>(
                    AVVideoCodecKey to AVVideoCodecTypeH264,
                    AVVideoWidthKey to WIDTH,
                    AVVideoHeightKey to HEIGHT,
                ),
            )
            input.expectsMediaDataInRealTime = false
            val adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput = input, sourcePixelBufferAttributes = null)
            writer.addInput(input)
            check(writer.startWriting()) { "AVAssetWriter did not start: ${writer.error?.localizedDescription}" }
            writer.startSessionAtSourceTime(kCMTimeZero.readValue())

            repeat(frameCount) { frame: Int ->
                pumpMainUntil("the writer input never became ready", WRITER_BOUND_SECONDS) { input.readyForMoreMediaData }
                memScoped {
                    val buffer = alloc<CVPixelBufferRefVar>()
                    CVPixelBufferCreate(null, WIDTH.toULong(), HEIGHT.toULong(), kCVPixelFormatType_32BGRA, null, buffer.ptr)
                    val pixels: CVPixelBufferRef = checkNotNull(buffer.value) { "CVPixelBufferCreate failed" }
                    check(adaptor.appendPixelBuffer(pixels, withPresentationTime = CMTimeMake(frame.toLong(), FPS))) {
                        "append failed: ${writer.error?.localizedDescription}"
                    }
                    CVPixelBufferRelease(pixels)
                }
            }
            input.markAsFinished()
            val finished = AtomicInt(0)
            writer.finishWritingWithCompletionHandler { finished.value = 1 }
            pumpMainUntil("AVAssetWriter never finished", WRITER_BOUND_SECONDS) { finished.value == 1 }
            check(writer.status == AVAssetWriterStatusCompleted) {
                "AVAssetWriter failed: ${writer.error?.localizedDescription}"
            }
            return SilentMovieFixture(directory, path, frameCount * 1_000L / FPS)
        }
    }
}
