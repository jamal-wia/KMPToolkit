package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager

/**
 * Unit I, round 6: the iOS factory's `assetSubdirectories`, "searched, in order, after the bundle root", when the root
 * and a subdirectory both hold an asset of the same name.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineAssetOrderAdvI6Test {

    private lateinit var short: SilentMovieFixture
    private lateinit var long: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        short = SilentMovieFixture.create(durationMs = 1_000)
        long = SilentMovieFixture.create(durationMs = 2_000)
    }

    @AfterTest
    fun tearDown() {
        short.delete()
        long.delete()
    }

    @Test
    fun theBundleRootWinsOverASubdirectoryWithTheSameName() {
        val root: String = short.path.substringBeforeLast("/") + "/bundle"
        val files: NSFileManager = NSFileManager.defaultManager
        check(files.createDirectoryAtPath("$root/sub", true, null, null))
        check(files.copyItemAtPath(short.path, "$root/tone.mov", null))
        check(files.copyItemAtPath(long.path, "$root/sub/tone.mov", null))
        check(files.copyItemAtPath(long.path, "$root/sub/only.mov", null))
        val engine = AvPlayerEngine(checkNotNull(NSBundle.bundleWithPath(root)), listOf("sub"), false)
        try {
            runPumped { engine.load(AudioSource.Asset("only.mov")) }
            assertEquals(2_000L, engine.durationMs(), "control: the subdirectory is searched")
            runPumped { engine.load(AudioSource.Asset("tone.mov")) }
            assertEquals(1_000L, engine.durationMs(), "the asset at the bundle root is the one to load")
        } finally {
            engine.release()
        }
    }
}
