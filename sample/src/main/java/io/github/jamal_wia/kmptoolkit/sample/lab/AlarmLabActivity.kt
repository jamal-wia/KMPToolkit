package io.github.jamal_wia.kmptoolkit.sample.lab

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import io.github.jamal_wia.kmptoolkit.permission.AndroidPermission
import io.github.jamal_wia.kmptoolkit.permission.CommonPermission
import io.github.jamal_wia.kmptoolkit.sample.SampleApplication
import io.github.jamal_wia.kmptoolkit.sample.ui.theme.KMPToolkitTheme

/** The alarm ringing checks of :sample:shared. */
class AlarmLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app: SampleApplication = application as SampleApplication
        val permissions = PermissionLab.get(app).permissions
        setContent {
            KMPToolkitTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    AlarmLabScreen(
                        lab = app.alarmLab.lab,
                        permissions = permissions,
                        permissionScenarios = listOf(
                            PermissionScenario("Notifications", CommonPermission.Notifications),
                            PermissionScenario("Exact alarms", AndroidPermission.ExactAlarm),
                            PermissionScenario("Full-screen alarms", AndroidPermission.FullScreenNotifications),
                            PermissionScenario("No battery limits", AndroidPermission.IgnoreBatteryOptimizations),
                        ),
                        platformFlags = ANDROID_ALARM_FLAGS,
                        modifier = Modifier.padding(padding),
                    )
                }
            }
        }
    }
}
