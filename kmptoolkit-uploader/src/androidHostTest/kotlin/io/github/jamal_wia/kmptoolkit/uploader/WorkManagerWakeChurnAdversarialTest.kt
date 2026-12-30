package io.github.jamal_wia.kmptoolkit.uploader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith

/**
 * The wake scheduler and the classifier slot: arming and cancelling a wake, and a zero wait for a registered
 * classifier.
 */
@RunWith(AndroidJUnit4::class)
class WorkManagerWakeChurnAdversarialTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val job = Job()
    private val workName = "wake.churn.${System.nanoTime()}"
    private val config = WorkManagerWakeConfig(
        uniqueWorkName = workName,
        requiresNetwork = true,
        engineWait = 200.milliseconds,
        drainBudget = 1.seconds,
    )
    private lateinit var engine: UploaderEngine

    @BeforeTest
    fun setUp() {
        UploaderEngineRegistry.current?.let(UploaderEngineRegistry::unregister)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        engine = testEngine(TestUploaderStore(), listOf(TestHandler()), CoroutineScope(Dispatchers.Default + job))
        UploaderEngineRegistry.register(engine)
    }

    @AfterTest
    fun tearDown() {
        engine.close()
        job.cancel()
        UploaderEngineRegistry.current?.let(UploaderEngineRegistry::unregister)
    }

    private fun infos(): List<WorkInfo> = WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName).get()

    @Test
    fun `arming twice and cancelling leave at most one live wake`() {
        val scheduler = WorkManagerWakeScheduler(context, config, io.github.jamal_wia.kmptoolkit.logging.NoopLogger)

        scheduler.scheduleWake()
        scheduler.scheduleWake()
        assertEquals(1, infos().count { !it.state.isFinished }, "live wakes: ${infos().map { it.state }}")
        scheduler.cancelWake()
        assertEquals(0, infos().count { !it.state.isFinished }, "live wakes: ${infos().map { it.state }}")
        scheduler.scheduleWake()
        assertEquals(1, infos().count { !it.state.isFinished }, "a fresh arm after a cancel is the one live wake")
    }

    @Test
    fun `a classifier that is already registered is found with a zero wait`() {
        val registered: (UploadResult) -> SettleResult = { SettleResult.Delivered }
        UploadClassifierRegistry.register(registered)

        val found: ((UploadResult) -> SettleResult)? = runBlocking { UploadClassifierRegistry.await(0L) }

        assertTrue(found === registered, "a zero wait must still look at the slot; an engineWait under a millisecond rounds to it")
    }
}
