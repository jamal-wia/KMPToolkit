@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo as PlatformAudioDevice
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.audiofx.AudioEffect
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.UUID
import java.util.concurrent.Executor

private const val BUFFER_DURATION_DIVISOR: Int = 2 // at least 500 ms of audio buffered by the platform

/** The real `AudioRecord` factory. Only the application context is kept by callers. */
internal class AndroidRecordFactory(private val context: Context) : RecordFactory {

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override val sdk: Int get() = Build.VERSION.SDK_INT

    override fun hasRecordPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun isInCall(): Boolean = audioManager.mode.let {
        it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_RINGTONE
    }

    override fun supportsUnprocessedSource(): Boolean =
        audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

    override fun declaresAttribution(tag: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val info: PackageInfo = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_ATTRIBUTIONS)
        return info.attributions?.any { it.tag == tag } == true
    }

    override fun supports(sampleRate: Int, channelCount: Int, encoding: PcmEncoding): Boolean =
        minimumBufferBytes(sampleRate, channelCount, encoding) > 0

    // The engine checks RECORD_AUDIO before it asks for a record.
    @SuppressLint("MissingPermission")
    override fun create(spec: RecordSpec): RecordCreation {
        val minimum: Int = minimumBufferBytes(spec.sampleRate, spec.channelCount, spec.encoding)
        if (minimum <= 0) return RecordCreation.FormatRefused
        val wanted: Int = spec.sampleRate / BUFFER_DURATION_DIVISOR * spec.channelCount * spec.encoding.bytesPerSample
        return try {
            val builder: AudioRecord.Builder = AudioRecord.Builder()
                .setAudioFormat(audioFormat(spec))
                .setBufferSizeInBytes(maxOf(minimum * 2, wanted))
            val source: Int? = spec.source
            val playback: PlaybackCaptureSpec? = spec.playback
            if (source != null) {
                builder.setAudioSource(source)
            } else if (playback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setAudioPlaybackCaptureConfig(captureConfiguration(playback))
            } else {
                return RecordCreation.InitFailed
            }
            // The recorder refused both earlier where the version has no such setting.
            if (spec.privacySensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setPrivacySensitive(true)
            }
            val tag: String? = spec.attributionTag
            if (tag != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setContext(context.createAttributionContext(tag))
            }
            val record: AudioRecord = builder.build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                RecordCreation.InitFailed
            } else {
                RecordCreation.Created(AndroidRecordPort(record, audioManager))
            }
        } catch (@Suppress("SwallowedException") refused: IllegalArgumentException) {
            RecordCreation.FormatRefused
        } catch (@Suppress("SwallowedException") refused: SecurityException) {
            // An attribution tag the system does not accept.
            RecordCreation.InitFailed
        } catch (@Suppress("SwallowedException") refused: UnsupportedOperationException) {
            // For a microphone the builder throws this for parameters the device lacks; playback capture also
            // throws it when the projection can no longer capture.
            if (spec.playback != null) RecordCreation.InitFailed else RecordCreation.FormatRefused
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun captureConfiguration(playback: PlaybackCaptureSpec): AudioPlaybackCaptureConfiguration {
        val builder = AudioPlaybackCaptureConfiguration.Builder(playback.projection as MediaProjection)
        playback.usages.forEach { builder.addMatchingUsage(it) }
        return builder.build()
    }

    private fun audioFormat(spec: RecordSpec): AudioFormat {
        val builder: AudioFormat.Builder = AudioFormat.Builder()
            .setEncoding(spec.encoding.platform)
            .setSampleRate(spec.sampleRate)
        when (spec.channelCount) {
            1 -> builder.setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            2 -> builder.setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            else -> builder.setChannelIndexMask((1 shl spec.channelCount) - 1)
        }
        return builder.build()
    }

    // For more than two channels the platform has no position mask to ask with; stereo answers for the format.
    private fun minimumBufferBytes(sampleRate: Int, channelCount: Int, encoding: PcmEncoding): Int {
        val mask: Int = if (channelCount == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        return AudioRecord.getMinBufferSize(sampleRate, mask, encoding.platform)
    }

    private val PcmEncoding.platform: Int
        @SuppressLint("InlinedApi")
        get() = when (this) {
            PcmEncoding.FLOAT32 -> AudioFormat.ENCODING_PCM_FLOAT
            PcmEncoding.INT32 -> AudioFormat.ENCODING_PCM_32BIT
            PcmEncoding.INT24_PACKED -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            PcmEncoding.INT16 -> AudioFormat.ENCODING_PCM_16BIT
        }
}

private class AndroidRecordPort(
    private val record: AudioRecord,
    private val audioManager: AudioManager,
) : AudioRecordPort {
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    override val sessionId: Int get() = record.audioSessionId

    override val bufferFrames: Int get() = record.bufferSizeInFrames

    override val isRecording: Boolean get() = record.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override val routedDeviceId: Int? get() = record.routedDevice?.id

    override val deviceSampleRate: Int?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            record.activeRecordingConfiguration?.format?.sampleRate
        } else {
            null
        }

    override val isSilenced: Boolean?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            record.activeRecordingConfiguration?.isClientSilenced
        } else {
            null
        }

    override val activeEffects: Set<ProcessingFeature>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            record.activeRecordingConfiguration?.effects.orEmpty().mapNotNull { featureOf(it.type) }.toSet()
        } else {
            emptySet()
        }

    private fun featureOf(effectType: UUID): ProcessingFeature? = when (effectType) {
        AudioEffect.EFFECT_TYPE_AEC -> ProcessingFeature.ECHO_CANCELLATION
        AudioEffect.EFFECT_TYPE_NS -> ProcessingFeature.NOISE_SUPPRESSION
        AudioEffect.EFFECT_TYPE_AGC -> ProcessingFeature.GAIN_CONTROL
        else -> null
    }

    override fun setRoutingListener(listener: (() -> Unit)?) {
        routingListener?.let { record.removeOnRoutingChangedListener(it) }
        routingListener = null
        if (listener == null) return
        val added = AudioRouting.OnRoutingChangedListener { listener() }
        // The listener only hands an event on, so the main looper is as good as any.
        record.addOnRoutingChangedListener(added, Handler(Looper.getMainLooper()))
        routingListener = added
    }

    override fun setSilenceListener(listener: ((silenced: Boolean) -> Unit)?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        recordingCallback?.let { record.unregisterAudioRecordingCallback(it) }
        recordingCallback = null
        if (listener == null) return
        val added = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                // The platform hands a record the configuration of its own session only.
                listener(configs.firstOrNull()?.isClientSilenced == true)
            }
        }
        record.registerAudioRecordingCallback(Executor { it.run() }, added)
        recordingCallback = added
    }

    override fun setPreferredDevice(deviceId: Int?): Boolean {
        if (deviceId == null) return record.setPreferredDevice(null)
        val device: PlatformAudioDevice =
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == deviceId } ?: return false
        return record.setPreferredDevice(device)
    }

    override fun start() = record.startRecording()

    override fun stop() {
        if (record.state == AudioRecord.STATE_INITIALIZED) record.stop()
    }

    override fun release() = record.release()

    override fun readFloats(destination: FloatArray, length: Int): Int =
        record.read(destination, 0, length, AudioRecord.READ_BLOCKING)

    override fun readShorts(destination: ShortArray, length: Int): Int =
        record.read(destination, 0, length, AudioRecord.READ_BLOCKING)

    override fun readBytes(destination: ByteArray, length: Int): Int =
        record.read(destination, 0, length, AudioRecord.READ_BLOCKING)

    override fun timestamp(): RecordTimestamp? {
        val timestamp = AudioTimestamp()
        val result: Int = record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC)
        return if (result == AudioRecord.SUCCESS) {
            RecordTimestamp(timestamp.framePosition, timestamp.nanoTime)
        } else {
            null
        }
    }
}
