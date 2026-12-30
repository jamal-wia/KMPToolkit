package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.logging.LogLevel
import io.github.jamal_wia.kmptoolkit.logging.Logger
import io.github.jamal_wia.kmptoolkit.storage.KeyValueStorage
import io.github.jamal_wia.kmptoolkit.storage.StorageError
import io.github.jamal_wia.kmptoolkit.storage.StorageResult
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * A warning the controller promises to give once ("a storage that stays down warns once per flag") stays single
 * when the same status is read again.
 */
@RunWith(AndroidJUnit4::class)
class WarnedOnceThreadsTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private class SafeLogger : Logger {
        val warnings = ConcurrentLinkedQueue<String>()
        override val tag: String = "safe"
        override fun isLoggable(level: LogLevel): Boolean = true
        override fun log(level: LogLevel, throwable: Throwable?, message: () -> String) {
            if (level == LogLevel.WARN) warnings += message()
        }
    }

    private class BrokenStorage : KeyValueStorage {
        override suspend fun get(key: String): StorageResult<String?> = StorageResult.Failure(StorageError.Unavailable())
        override suspend fun put(key: String, value: String): StorageResult<Unit> = StorageResult.Failure(StorageError.Unavailable())
        override suspend fun remove(key: String): StorageResult<Unit> = StorageResult.Failure(StorageError.Unavailable())
        override suspend fun clear(): StorageResult<Unit> = StorageResult.Failure(StorageError.Unavailable())
    }

    private fun twice(block: suspend () -> Unit) {
        runBlocking { repeat(2) { block() } }
    }

    @Test
    fun `a storage that stays down is reported once per flag, however often it is read`() {
        shadowOf(application).denyPermissions(Manifest.permission.CAMERA)
        val logger = SafeLogger()
        val controller: AndroidPermissionController = testController(
            context = application,
            storage = BrokenStorage(),
            logger = logger,
        )

        twice { controller.check(CommonPermission.Camera) }

        assertEquals(1, logger.warnings.count { it.contains("permission flag") }, "warnings: ${logger.warnings}")
    }
}
