package io.github.jamal_wia.kmptoolkit.sample

import android.app.Application
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess
import io.github.jamal_wia.kmptoolkit.sample.lab.AlarmLabAndroid

class SampleApplication : Application() {

    /** Created here, before the first activity, so that it knows every activity of the process. */
    lateinit var activityAccess: ActivityAccess
        private set

    internal lateinit var alarmLab: AlarmLabAndroid
        private set

    override fun onCreate() {
        super.onCreate()
        activityAccess = createActivityAccess(this)
        // Here and not in a screen: an alarm or a notification button may be the first thing a new process runs.
        alarmLab = AlarmLabAndroid(this)
    }
}
