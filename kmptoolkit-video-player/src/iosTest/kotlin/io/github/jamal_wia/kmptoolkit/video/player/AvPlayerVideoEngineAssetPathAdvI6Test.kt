package io.github.jamal_wia.kmptoolkit.video.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

/**
 * Asset path lookup of the iOS video engine. `VideoSource.Asset` documents its `path` as given "with extension", and
 * `docs/kmptoolkit-video-player/05-platform-notes.md` says video assets resolve "exactly as in
 * `kmptoolkit-audio-player`": a path whose file name lacks a name or an extension names no asset.
 */
@OptIn(ExperimentalForeignApi::class)
class AvPlayerVideoEngineAssetPathAdvI6Test {

    private lateinit var movie: String
    private lateinit var bundleRoot: String

    @BeforeTest
    fun setUp() {
        val id: String = NSUUID().UUIDString
        movie = writeTestMovie("kmptoolkit-video-player-ios-asset-path-$id")
        // timing-hygiene-ignore: TH4 create only to create the test's own uniquely named directory
        bundleRoot = "${NSTemporaryDirectory()}kmptoolkit-video-asset-path-$id"
        val files: NSFileManager = NSFileManager.defaultManager
        for (directory: String in listOf(bundleRoot, "$bundleRoot/sub", "$bundleRoot/dir.v2", "$bundleRoot/extra")) {
            check(files.createDirectoryAtPath(directory, true, null, null)) { "could not create $directory" }
        }
        for (name: String in EXISTING + "extra/only.mp4") {
            check(files.copyItemAtPath(movie, "$bundleRoot/$name", null)) { "could not copy the movie to $name" }
        }
    }

    @AfterTest
    fun tearDown() {
        val files: NSFileManager = NSFileManager.defaultManager
        files.removeItemAtPath(bundleRoot, null)
        files.removeItemAtPath(movie, null)
    }

    private fun loadAsset(path: String): Throwable? {
        val engine = AvPlayerVideoEngine(
            assetBundle = checkNotNull(NSBundle.bundleWithPath(bundleRoot)),
            assetSubdirectories = listOf("extra"),
            managesAudioSession = false,
        )
        var failure: Throwable? = null
        try {
            runOnMainLoop {
                failure = runCatching { withTimeout(LOAD_TIMEOUT_MS) { engine.load(VideoSource.Asset(path)) } }
                    .exceptionOrNull()
            }
        } finally {
            engine.release()
        }
        return failure
    }

    @Test
    fun everyPathThatNamesAFileOfTheBundleLoads() {
        val failed: List<String> = (EXISTING + "only.mp4").mapNotNull { path: String ->
            loadAsset(path)?.let { failure: Throwable -> "'$path' $failure" }
        }
        assertEquals(emptyList(), failed)
    }

    @Test
    fun noPathThatNamesNoFileOfTheBundleIsResolved() {
        val accepted: List<String> = listOf(
            "", " ", ".", "..", "/", ".mp4", "..mp4", "clip", "clip.", "clip.mp4.", "clip..mp4", "clip.mp4.mp4",
            "clip.mp4/", "sub", "sub/", "sub/.mp4", "sub/tone", "sub/tone.", "dir.v2/tone", "dir.v2/.mp4",
            "extra/.mp4", "only", ".MP4",
        ).mapNotNull { path: String ->
            val failure: Throwable? = loadAsset(path)
            if (failure is IllegalArgumentException) null else "'$path' ${failure ?: "loaded"}"
        }
        assertEquals(emptyList(), accepted)
    }

    private companion object {
        const val LOAD_TIMEOUT_MS: Long = 10_000L

        val EXISTING: List<String> = listOf(
            "clip.mp4", "two.part.name.mp4", ".hidden.mp4", "UPPER.MP4", "sub/tone.mp4", "dir.v2/tone.mp4",
        )
    }
}
