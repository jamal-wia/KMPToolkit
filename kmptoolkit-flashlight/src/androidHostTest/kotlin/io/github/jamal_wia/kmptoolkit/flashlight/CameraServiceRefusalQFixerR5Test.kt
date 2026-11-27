package io.github.jamal_wia.kmptoolkit.flashlight

import android.app.Application
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.test.core.app.ApplicationProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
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

/** A `CameraManager` whose list and characteristics reads fail the ways [modeCell] names. */
@Implements(CameraManager::class)
class FailingCameraServiceShadow : ShadowCameraManager() {
    @Implementation
    override fun getCameraIdList(): Array<String> {
        if (modeCell.value == "list-access") throw CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED)
        if (modeCell.value == "list-security") throw SecurityException("Lacking privileges to access camera service")
        return super.getCameraIdList()
    }

    @Implementation
    override fun getCameraCharacteristics(cameraId: String): CameraCharacteristics {
        if (cameraId == "0" && modeCell.value == "char-security") throw SecurityException("Lacking privileges to access camera service")
        if (cameraId == "0" && modeCell.value == "char-vanished") throw IllegalArgumentException("unknown device 0")
        if (cameraId == "0" && modeCell.value == "char-access") throw CameraAccessException(CameraAccessException.CAMERA_ERROR)
        return super.getCameraCharacteristics(cameraId)
    }

    companion object {
        /** A state cell (a MutableStateFlow used only as an atomic cell). */
        val modeCell: MutableStateFlow<String> = MutableStateFlow("")
    }
}

/**
 * Unit Q round 5 fixer, adjacent to the vanished-camera breaker test: every other platform call of the creation path
 * (the camera list, each camera's characteristics) that can throw must degrade to "no torch" or skip the camera, never
 * throw out of `createFlashlight`. A bad camera must not hide another camera's flash.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class, shadows = [FailingCameraServiceShadow::class])
class CameraServiceRefusalQFixerR5Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun addCamera(id: String, hasFlash: Boolean) {
        val manager: CameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val characteristics: CameraCharacteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        val shadowCharacteristics: ShadowCameraCharacteristics = Shadow.extract(characteristics)
        shadowCharacteristics.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, hasFlash)
        shadowOf(manager).addCamera(id, characteristics)
    }

    private fun create(mode: String): AndroidFlashlight {
        FailingCameraServiceShadow.modeCell.value = mode
        val created: Result<AndroidFlashlight> = runCatching { AndroidFlashlight(context) }
        assertNull(created.exceptionOrNull(), "creating the flashlight threw in mode $mode: ${created.exceptionOrNull()}")
        return created.getOrThrow()
    }

    @Test
    fun aCameraListThatThrowsMeansNoTorchNotAThrow() {
        addCamera("0", hasFlash = true)
        for (mode: String in listOf("list-access", "list-security")) {
            val flashlight: AndroidFlashlight = create(mode)
            assertFalse(flashlight.isAvailable, "no camera list, no torch ($mode)")
            flashlight.start(FlashPattern.Blink)
            flashlight.stop()
        }
    }

    @Test
    fun aCameraWhoseCharacteristicsFailAreSkippedAndTheNextCamerasFlashIsFound() {
        addCamera("0", hasFlash = true)
        addCamera("1", hasFlash = true)
        for (mode: String in listOf("char-security", "char-vanished", "char-access")) {
            val flashlight: AndroidFlashlight = create(mode)
            assertTrue(flashlight.isAvailable, "camera 1's flash is still found ($mode)")
        }
    }

    @Test
    fun theOnlyCameraFailingMeansNoTorchNotAThrow() {
        addCamera("0", hasFlash = true)
        for (mode: String in listOf("char-security", "char-vanished", "char-access")) {
            assertEquals(false, create(mode).isAvailable, "no readable camera, no torch ($mode)")
        }
    }
}
