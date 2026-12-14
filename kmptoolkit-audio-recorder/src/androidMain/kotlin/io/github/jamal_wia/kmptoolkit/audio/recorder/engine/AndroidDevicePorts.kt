@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioModeHold
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceHold
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusal
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.sharedAudioModeOwner
import io.github.jamal_wia.kmptoolkit.core.audio.sharedCommunicationDeviceOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private fun Context.audioManager(): AudioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

private fun AudioDeviceInfo.describe(): PlatformDevice = PlatformDevice(
    id = id,
    type = type,
    name = productName?.toString(),
    isSource = isSource,
    isSink = isSink,
    sampleRates = sampleRates.toList(),
    maxChannelCount = channelCounts.maxOrNull(),
)

/** The devices `AudioManager` lists. */
internal class AndroidDeviceCatalog(context: Context) : DeviceCatalog {
    private val audioManager: AudioManager = context.audioManager()

    override fun inputs(): List<PlatformDevice> =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).map { it.describe() }

    override fun outputs(): List<PlatformDevice> =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.describe() }

    override fun observe(onChange: () -> Unit): AutoCloseable {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onChange()

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onChange()
        }
        // The callback only hands events on, so the main looper is as good as any and no thread can leak.
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        return AutoCloseable { audioManager.unregisterAudioDeviceCallback(callback) }
    }
}

/** Bluetooth over the suite's shared owners (API 31) or over SCO (below). Only the application context is kept. */
internal class AndroidBluetooth(private val context: Context) : BluetoothPort {
    private val audioManager: AudioManager = context.audioManager()

    override fun communicationDevices(): List<PlatformDevice> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.map { it.describe() }
        } else {
            emptyList()
        }

    @TargetApi(Build.VERSION_CODES.S)
    override fun request(deviceId: Int): AutoCloseable {
        val device: AudioDeviceInfo = audioManager.availableCommunicationDevices.firstOrNull { it.id == deviceId }
            ?: throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.FAILED)
        val mode: AudioModeHold = sharedAudioModeOwner(context).acquire(AudioManager.MODE_IN_COMMUNICATION)
        var granted: CommunicationDeviceHold? = null
        try {
            granted = sharedCommunicationDeviceOwner(context).request(device)
        } finally {
            if (granted == null) mode.release()
        }
        val hold: CommunicationDeviceHold = checkNotNull(granted)
        return AutoCloseable {
            hold.release()
            mode.release()
        }
    }

    @Suppress("DEPRECATION") // startBluetoothSco is the only way to the headset microphone below API 31.
    override fun startSco(): ScoLink {
        val state = MutableStateFlow(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                state.value = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
            }
        }
        // A system broadcast, so the receiver needs no export flag.
        context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        val mode: AudioModeHold = sharedAudioModeOwner(context).acquire(AudioManager.MODE_IN_COMMUNICATION)
        audioManager.startBluetoothSco()
        return object : ScoLink {
            override val connected: StateFlow<Boolean> = state

            override fun close() {
                audioManager.stopBluetoothSco()
                context.unregisterReceiver(receiver)
                mode.release()
            }
        }
    }
}
