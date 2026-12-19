package io.github.jamal_wia.kmptoolkit.sample

import android.app.Application
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess

class SampleApplication : Application() {

    /** Created here, before the first activity, so that it knows every activity of the process. */
    lateinit var activityAccess: ActivityAccess
        private set

    override fun onCreate() {
        super.onCreate()
        activityAccess = createActivityAccess(this)
    }
}
