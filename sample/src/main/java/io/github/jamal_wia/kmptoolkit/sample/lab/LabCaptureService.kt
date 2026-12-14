package io.github.jamal_wia.kmptoolkit.sample.lab

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow

/** The screen-capture consent of this process, once the foreground service turned it into a projection. */
internal object LabProjection {
    val current: MutableStateFlow<MediaProjection?> = MutableStateFlow(null)
}

/**
 * The app's foreground service for rows A6 (background recording) and A16 (playback capture). The library starts no
 * service: that is the app's job, and this is the sample of it.
 */
open class LabCaptureService : Service() {

    /** Distinct per process: both processes of the lab post their notification under the same app. */
    protected open val notificationId: Int = 41

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val data: Intent? = intent?.let { projectionData(it) }
        // A later start without a consent must not drop the projection type of a running capture.
        goForeground(projection = data != null || LabProjection.current.value != null)
        if (data != null) {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val projection: MediaProjection? =
                manager.getMediaProjection(intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED), data)
            projection?.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        LabProjection.current.compareAndSet(expect = projection, update = null)
                    }
                },
                Handler(Looper.getMainLooper()),
            )
            LabProjection.current.value = projection
            LabHolder.get(this).second.note("screen capture granted")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        LabProjection.current.value?.stop()
        LabProjection.current.value = null
        super.onDestroy()
    }

    private fun goForeground(projection: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Audio Lab", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val builder: Notification.Builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification: Notification = builder
            .setContentTitle("Audio Lab")
            .setContentText("Recording checks")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (projection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        // Android 14 throws here when RECORD_AUDIO is not granted: ask for the permission first.
        ServiceCompat.startForeground(this, notificationId, notification, types)
    }

    private fun projectionData(intent: Intent): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(EXTRA_DATA)
    }

    companion object {
        private const val CHANNEL: String = "audio-lab"
        private const val EXTRA_CODE: String = "code"
        private const val EXTRA_DATA: String = "data"

        fun microphoneIntent(context: Context, service: Class<out LabCaptureService>): Intent =
            Intent(context, service)

        fun projectionIntent(
            context: Context,
            service: Class<out LabCaptureService>,
            resultCode: Int,
            data: Intent,
        ): Intent = microphoneIntent(context, service).putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_DATA, data)
    }
}

/**
 * The same service in the `:capture` process of the manifest (row A15): the projection and the recording it serves
 * have to live in one process.
 */
class IsolatedLabCaptureService : LabCaptureService() {
    override val notificationId: Int = 42
}
