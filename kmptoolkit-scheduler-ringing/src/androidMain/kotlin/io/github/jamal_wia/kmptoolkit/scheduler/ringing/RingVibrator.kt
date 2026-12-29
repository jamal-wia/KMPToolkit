package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** The one vibration of the ringing alarms. Every call must be on one thread. */
internal class RingVibrator(context: Context) {

    private val context: Context = context.applicationContext

    private var active: Pair<String, RingVibration>? = null

    private val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

    /** Vibrates for [ring], or stops for null. Without `VIBRATE` it does nothing. */
    fun vibrate(ring: Ring?) {
        val next: Pair<String, RingVibration>? = ring?.let { it.id to it.options.vibration }
        if (next == active) return
        if (context.checkSelfPermission(Manifest.permission.VIBRATE) != PackageManager.PERMISSION_GRANTED) return
        if (active != null) vibrator.cancel()
        active = next
        val timings: LongArray = when (val vibration: RingVibration? = next?.second) {
            null, RingVibration.None -> return
            RingVibration.Default -> DEFAULT_TIMINGS
            is RingVibration.Pattern -> vibration.timingsMillis.toLongArray()
        }
        start(timings)
    }

    fun release() {
        vibrate(null)
    }

    /** Marked as an alarm, so that a silent ringer does not mute it. */
    private fun start(timings: LongArray) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> vibrator.vibrate(
                VibrationEffect.createWaveform(timings, 0),
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
            )

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                @Suppress("DEPRECATION")
                vibrator.vibrate(VibrationEffect.createWaveform(timings, 0), RingAudio.attributes())
            }

            else -> {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, 0, RingAudio.attributes())
            }
        }
    }

    companion object {
        val DEFAULT_TIMINGS: LongArray = longArrayOf(0L, 800L, 800L)
    }
}
