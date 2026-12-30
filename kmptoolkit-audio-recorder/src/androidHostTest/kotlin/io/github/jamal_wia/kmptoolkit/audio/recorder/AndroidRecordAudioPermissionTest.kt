package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.Test
import kotlin.test.assertFalse
import org.junit.runner.RunWith

/**
 * The `RECORD_AUDIO` permission is **not** declared in the library manifest, so it never appears in a consumer's
 * merged manifest without them asking for it. Asserted against a real Android package manager.
 */
@RunWith(AndroidJUnit4::class)
class AndroidRecordAudioPermissionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `the library manifest does not contribute the record permission`() {
        val declared: Array<String> = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions
            ?: emptyArray()

        assertFalse(
            Manifest.permission.RECORD_AUDIO in declared,
            "a library must never merge RECORD_AUDIO into its consumer's manifest",
        )
    }
}
