package io.github.jamal_wia.kmptoolkit.flashlight

import android.app.Application
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.test.core.app.ApplicationProvider
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
 * A `CameraManager` that lists camera "1" but no longer knows it when asked for its characteristics: the platform's own answer
 * for an external camera unplugged between `getCameraIdList` and `getCameraCharacteristics` (an [IllegalArgumentException],
 * "the cameraId does not match any known camera device"). The module's own docs name this very case for `setTorchMode`.
 */
@Implements(CameraManager::class)
class VanishingCameraManagerShadow : ShadowCameraManager() {
    @Implementation
    override fun getCameraCharacteristics(cameraId: String): CameraCharacteristics {
        if (cameraId == "1") throw IllegalArgumentException("Unable to retrieve camera characteristics for unknown device 1")
        return super.getCameraCharacteristics(cameraId)
    }
}

/**
 * Unit Q round 5 breaker (catalogue, plan rows FL-1/FL-2). Contract (KDoc of `AndroidFlashlight`): "Every platform call is
 * wrapped", and the [Flashlight] KDoc: a device the torch cannot be had on makes every call a silent no-op - nothing in the
 * creation of a flashlight may throw into the code that asked for one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class, shadows = [VanishingCameraManagerShadow::class])
class VanishedCameraQBreakerR5Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun addCamera(id: String, hasFlash: Boolean) {
        val manager: CameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val characteristics: CameraCharacteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        val shadowCharacteristics: ShadowCameraCharacteristics = Shadow.extract(characteristics)
        shadowCharacteristics.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, hasFlash)
        shadowOf(manager).addCamera(id, characteristics)
    }

    @Test
    fun aCameraThatVanishedBetweenTheListAndItsCharacteristicsDoesNotMakeCreationThrow() {
        addCamera("0", hasFlash = false)
        addCamera("1", hasFlash = true)
        val created: Result<AndroidFlashlight> = runCatching { AndroidFlashlight(context) }
        assertNull(created.exceptionOrNull(), "creating the flashlight threw: ${created.exceptionOrNull()}")
        created.getOrThrow().stop()
    }

    @Test
    fun controlWithoutTheVanishingCameraTheTorchIsFound() {
        addCamera("0", hasFlash = true)
        assertTrue(AndroidFlashlight(context).isAvailable, "control: the shadow only refuses camera 1")
    }
}
