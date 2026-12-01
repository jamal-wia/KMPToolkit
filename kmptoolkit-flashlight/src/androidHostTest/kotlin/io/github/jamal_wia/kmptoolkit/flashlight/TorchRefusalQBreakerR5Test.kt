package io.github.jamal_wia.kmptoolkit.flashlight

import android.app.Application
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowCameraManager

/**
 * A `CameraManager` whose `setTorchMode` refuses the way the platform does when the app may not use the camera right
 * now: `CameraManager.throwAsPublicException` turns the camera service's ERROR_PERMISSION_DENIED into a
 * [SecurityException] ("Lacking privileges to access camera service"), not into a `CameraAccessException`.
 */
@Implements(CameraManager::class)
class RefusingCameraManagerShadow : ShadowCameraManager() {
    @Implementation
    override fun setTorchMode(cameraId: String, enabled: Boolean) {
        attempts.incrementAndGet()
        attemptLatch.get()?.countDown()
        throw SecurityException("Lacking privileges to access camera service")
    }

    companion object {
        val attempts: AtomicInteger = AtomicInteger(0)
        val attemptLatch: java.util.concurrent.atomic.AtomicReference<CountDownLatch?> =
            java.util.concurrent.atomic.AtomicReference(null)
    }
}

/**
 * Unit Q round 5 breaker (catalogue, plan rows FL-1/FL-2: the flashlight had no earlier unit).
 *
 * Contract (the [Flashlight] KDoc): "Neither [Flashlight.start] nor [Flashlight.stop] throws. A device with no flash unit,
 * or a torch the system refuses to hand over (another app holds the camera), makes every call a silent no-op - losing one
 * cue among several is never worth an exception in the code that asked for it", and "every implementation leaves it OFF
 * once stop runs". A refusal that is a [SecurityException] is still the system refusing to hand the torch over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class, shadows = [RefusingCameraManagerShadow::class])
class TorchRefusalQBreakerR5Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null
    private val uncaught: LinkedBlockingQueue<Throwable> = LinkedBlockingQueue()

    @Before
    fun setUp() {
        RefusingCameraManagerShadow.attempts.set(0)
        RefusingCameraManagerShadow.attemptLatch.set(null)
        val manager: CameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val characteristics: CameraCharacteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        val shadowCharacteristics: ShadowCameraCharacteristics = Shadow.extract(characteristics)
        shadowCharacteristics.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, true)
        shadowOf(manager).addCamera("0", characteristics)
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _: Thread, failure: Throwable -> uncaught.offer(failure) }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        runCatching { AndroidFlashlight(context).stop() }
    }

    @Test
    fun stopOnATorchTheSystemRefusesDoesNotThrowIntoTheCaller() {
        val flashlight = AndroidFlashlight(context)
        assertTrue(flashlight.isAvailable, "control: the device has a torch, so the refusal is the only difference")
        val failure: Throwable? = runCatching { flashlight.stop() }.exceptionOrNull()
        assertTrue(RefusingCameraManagerShadow.attempts.get() >= 1, "control: stop reached the platform call that refuses")
        assertNull(failure, "stop() threw into the caller: $failure")
    }

    @Test
    fun aBlinkLoopWhoseTorchIsRefusedNeitherCrashesTheProcessNorStopsCueing() {
        val flashlight = AndroidFlashlight(context)
        val fiveAttempts = CountDownLatch(5)
        RefusingCameraManagerShadow.attemptLatch.set(fiveAttempts)
        val failure: Throwable? = runCatching { flashlight.start(FlashPattern.Attention) }.exceptionOrNull()
        assertNull(failure, "start() threw into the caller: $failure")
        // A loop that survives the refusal keeps trying every cycle (120 ms on, 180 ms off): five platform calls. A loop that
        // died on the first refusal makes at most two (its own `finally` asks once more).
        val survived: Boolean = fiveAttempts.await(10, TimeUnit.SECONDS)
        val crash: Throwable? = uncaught.poll()
        assertNull(crash, "the refusal escaped the blink loop as an uncaught exception (the process dies on Android): $crash")
        assertTrue(survived, "the loop gave up after ${RefusingCameraManagerShadow.attempts.get()} platform calls")
    }
}
