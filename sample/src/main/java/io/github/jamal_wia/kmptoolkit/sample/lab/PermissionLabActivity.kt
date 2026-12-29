package io.github.jamal_wia.kmptoolkit.sample.lab

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import io.github.jamal_wia.kmptoolkit.permission.AndroidPermission
import io.github.jamal_wia.kmptoolkit.permission.PermissionController
import io.github.jamal_wia.kmptoolkit.permission.createPermissionController
import io.github.jamal_wia.kmptoolkit.sample.SampleApplication
import io.github.jamal_wia.kmptoolkit.sample.ui.theme.KMPToolkitTheme
import io.github.jamal_wia.kmptoolkit.storage.StorageConfig
import io.github.jamal_wia.kmptoolkit.storage.createKeyValueStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

/** The permission explanation checks of :sample:shared. */
class PermissionLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        createLabChannel()
        val lab: PermissionLab = PermissionLab.get(application as SampleApplication)
        setContent {
            KMPToolkitTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    PermissionLabScreen(
                        permissions = lab.permissions,
                        platform = lab.platform,
                        checklist = lab.checklist,
                        modifier = Modifier.padding(padding),
                        platformScenarios = listOf(PermissionScenario("Draw over apps", AndroidPermission.Overlay)),
                    )
                }
            }
        }
    }
}

/** The channel and group the channel checks switch off. Creating them again changes nothing. */
private fun Context.createLabChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager: NotificationManager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannelGroup(NotificationChannelGroup(LAB_GROUP_ID, "Lab"))
    val channel = NotificationChannel(LAB_CHANNEL_ID, "Lab orders", NotificationManager.IMPORTANCE_DEFAULT)
    channel.group = LAB_GROUP_ID
    manager.createNotificationChannel(channel)
}

private const val LAB_GROUP_ID: String = "lab"

/** One per process: the controller outlives a recreated activity, and the checklist file has one writer. */
internal class PermissionLab(application: SampleApplication) {
    val platform: LabPlatform = AndroidLabPlatform(application)

    val permissions: PermissionController = createPermissionController(
        context = application,
        storage = createKeyValueStorage(application, StorageConfig(name = "permission-lab")),
        activityAccess = application.activityAccess,
    )

    val checklist: PermissionChecklistStore = PermissionChecklistStore(
        platform.files,
        platform.dataDirectory,
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    companion object {
        private val instance: MutableStateFlow<PermissionLab?> = MutableStateFlow(null)

        /** Touched from the main thread only. */
        fun get(application: SampleApplication): PermissionLab =
            instance.value ?: PermissionLab(application).also { instance.value = it }
    }
}
