package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** What the device and the app's manifest allow a ring to do, read at the moment of asking. */
internal class RingDevice(private val context: Context) {

    private val notifications: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun has(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun canNotify(channelId: String): Boolean = notifications.areNotificationsEnabled() &&
        (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                notifications.getNotificationChannel(channelId)?.importance != NotificationManager.IMPORTANCE_NONE
            )

    /** Whether trying to start the service could only fail, or crash. */
    fun serviceBlocked(): Boolean = !foregroundServiceDeclared() ||
        // The systemExempted type is open to holders of the exact-alarm access only.
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !exactAlarmAccess())

    fun problems(channelId: String): Set<RingingProblem> = buildSet {
        if (!exactAlarmAccess()) add(RingingProblem.ExactAlarmAccess)
        if (!canNotify(channelId)) add(RingingProblem.NotificationsOff)
        if (!fullScreenAllowed()) add(RingingProblem.FullScreenIntent)
        if (!foregroundServiceDeclared()) add(RingingProblem.ForegroundServicePermission)
        if (!has(Manifest.permission.VIBRATE)) add(RingingProblem.VibratePermission)
        if (!has(Manifest.permission.WAKE_LOCK)) add(RingingProblem.WakeLockPermission)
    }

    private fun exactAlarmAccess(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()

    private fun fullScreenAllowed(): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> notifications.canUseFullScreenIntent()
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> has(Manifest.permission.USE_FULL_SCREEN_INTENT)
        else -> true
    }

    private fun foregroundServiceDeclared(): Boolean = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.P -> true
        !has(Manifest.permission.FOREGROUND_SERVICE) -> false
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> true
        else -> has(Manifest.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED)
    }
}
