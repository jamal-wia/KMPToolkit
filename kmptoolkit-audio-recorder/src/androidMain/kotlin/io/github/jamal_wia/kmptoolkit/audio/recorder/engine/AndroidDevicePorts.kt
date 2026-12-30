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
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEventThread
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioModeHold
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceHold
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusal
import io.github.jamal_wia.kmptoolkit.core.audio.CommunicationDeviceRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.sharedAudioModeOwner
import io.github.jamal_wia.kmptoolkit.core.audio.sharedCommunicationDeviceOwner
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

private fun Context.audioManager(): AudioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

private fun AudioDeviceInfo.describe(): PlatformDevice = PlatformDevice(
    id = id,
    type = type,
    name = productName?.toString(),
    isSource = isSource,
    isSink = isSink,
    sampleRates = sampleRates.toList(),
    maxChannelCount = channelCounts.maxOrNull(),
    address = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) address else "",
)

/** The devices `AudioManager` lists. */
internal class AndroidDeviceCatalog(context: Context) : DeviceCatalog {
    private val audioManager: AudioManager = context.audioManager()

    override fun inputs(): List<PlatformDevice> =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).map { it.describe() }.filter { it.isMicrophone }

    override fun outputs(): List<PlatformDevice> =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.describe() }

    override fun observe(onChange: () -> Unit): AutoCloseable {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onChange()

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onChange()
        }
        audioManager.registerAudioDeviceCallback(callback, AudioEventThread.handler)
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
    override fun request(deviceId: Int, holdMode: Boolean): CommunicationLink {
        val device: AudioDeviceInfo = audioManager.availableCommunicationDevices.firstOrNull { it.id == deviceId }
            ?: throw CommunicationDeviceRefusedException(CommunicationDeviceRefusal.FAILED)
        val reported = MutableStateFlow(LinkState(routed = false, scoConnected = false))
        // Watching before asking, so that no report is missed. The call link's last broadcast is delivered at once: it
        // is that of an earlier link unless this device is in force already.
        val watching: AutoCloseable =
            watch(device, reported, stale = audioManager.communicationDevice?.id != deviceId)
        var mode: AudioModeHold? = null
        var granted: CommunicationDeviceHold? = null
        try {
            if (holdMode) mode = sharedAudioModeOwner(context).acquire(AudioManager.MODE_IN_COMMUNICATION)
            granted = sharedCommunicationDeviceOwner(context).request(device)
        } finally {
            if (granted == null) {
                mode?.release()
                watching.close()
            }
        }
        val hold: CommunicationDeviceHold = checkNotNull(granted)
        val held: AudioModeHold? = mode
        // A device that was already in force changes nothing and is not reported.
        if (audioManager.communicationDevice?.id == deviceId) reported.update { it.copy(routed = true) }
        return object : CommunicationLink {
            override val state: StateFlow<LinkState> = reported

            override fun reassert() {
                held?.reassert()
            }

            override fun close() {
                watching.close()
                hold.release()
                held?.release()
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private fun watch(
        device: AudioDeviceInfo,
        state: MutableStateFlow<LinkState>,
        stale: Boolean,
    ): AutoCloseable {
        val routing = AudioManager.OnCommunicationDeviceChangedListener { current ->
            state.update { it.copy(routed = current?.id == device.id) }
        }
        audioManager.addOnCommunicationDeviceChangedListener(Executor { it.run() }, routing)
        val link: AutoCloseable? = if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            watchSco(ignoreSticky = stale) { up -> state.update { it.copy(scoConnected = up) } }
        } else {
            null
        }
        return AutoCloseable {
            audioManager.removeOnCommunicationDeviceChangedListener(routing)
            link?.close()
        }
    }

    /** The sticky system broadcast of the classic call link, so the current state is delivered too. */
    @Suppress("DEPRECATION") // The only broadcast of the classic call link, also sent on API 31 and newer.
    private fun watchSco(ignoreSticky: Boolean = false, onState: (connected: Boolean) -> Unit): AutoCloseable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (ignoreSticky && isInitialStickyBroadcast) return
                onState(
                    intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                        AudioManager.SCO_AUDIO_STATE_CONNECTED,
                )
            }
        }
        // A system broadcast, so the receiver needs no export flag.
        context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        return AutoCloseable { context.unregisterReceiver(receiver) }
    }

    @Suppress("DEPRECATION") // startBluetoothSco is the only way to the headset microphone below API 31.
    override fun startSco(holdMode: Boolean): ScoLink {
        val state = MutableStateFlow(false)
        val watching: AutoCloseable = watchSco { state.value = it }
        var mode: AudioModeHold? = null
        var started = false
        try {
            if (holdMode) mode = sharedAudioModeOwner(context).acquire(AudioManager.MODE_IN_COMMUNICATION)
            audioManager.startBluetoothSco()
            started = true
        } finally {
            if (!started) {
                mode?.release()
                watching.close()
            }
        }
        val held: AudioModeHold? = mode
        return object : ScoLink {
            override val connected: StateFlow<Boolean> = state

            override fun reassert() {
                held?.reassert()
            }

            override fun close() {
                audioManager.stopBluetoothSco()
                watching.close()
                held?.release()
            }
        }
    }
}
