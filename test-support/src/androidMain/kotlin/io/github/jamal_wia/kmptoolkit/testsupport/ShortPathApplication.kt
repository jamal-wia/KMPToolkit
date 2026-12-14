package io.github.jamal_wia.kmptoolkit.testsupport

import android.app.Application
import android.content.Context
import java.io.File
import java.nio.file.Files
import org.robolectric.util.ReflectionHelpers

/**
 * The [Application] of Robolectric tests that open SQLite databases. On a host that limits native paths (Windows,
 * 259 characters) it moves the application data directory to a short folder before anything reads it: Robolectric
 * puts it below a folder named after the test class and method, and Android\x27s SQLite, which is native code, cannot
 * open a path that long. Elsewhere it changes nothing.
 *
 * A module selects it with `application=` in its `robolectric.properties`.
 *
 * @since 8.0.0
 */
public class ShortPathApplication : Application() {

    override fun attachBaseContext(base: Context) {
        if (TestHost.maxNativePathLength != null) moveDataDirectory(base)
        super.attachBaseContext(base)
    }

    /** `base` is the framework\x27s own context: every directory it hands out hangs below its package\x27s data directory. */
    private fun moveDataDirectory(base: Context) {
        val directory: File = Files.createTempDirectory(root.toPath(), "d").toFile()
        base.applicationInfo.dataDir = directory.path
        val loadedApk: Any = ReflectionHelpers.getField(base, "mPackageInfo")
        ReflectionHelpers.setField(loadedApk, "mDataDir", directory.path)
        for (field: String in listOf("mDataDirFile", "mDeviceProtectedDataDirFile", "mCredentialProtectedDataDirFile")) {
            ReflectionHelpers.setField(loadedApk, field, directory)
        }
    }

    private companion object {
        /** One per test JVM (per Robolectric class loader), removed with its content when the JVM ends. */
        val root: File by lazy {
            val directory: File = Files.createTempDirectory("kt").toFile()
            Runtime.getRuntime().addShutdownHook(Thread { directory.deleteRecursively() })
            directory
        }
    }
}
