@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.AudioManager
import io.github.jamal_wia.kmptoolkit.core.audio.AudioModeHold
import io.github.jamal_wia.kmptoolkit.core.audio.sharedAudioModeOwner
import android.content.Context
import android.os.Build
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.CommonEncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.ogg.OggOpusStream
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileResult

/* The Android engines over the real platform. Only application contexts are kept. */

/** Opus over `MediaCodec` goes into the recorder's own Ogg stream. */
internal val oggOpusContainers: OpusContainerFactory = OpusContainerFactory { writer, head ->
    when (val opened: FileResult<OggOpusStream> = OggOpusStream.open(writer, head)) {
        is FileResult.Failure -> opened
        is FileResult.Success -> FileResult.Success(
            object : OpusContainer {
                override fun write(packet: ByteArray, endFrames: Long): FileResult<Unit> =
                    opened.value.write(packet, endFrames)

                override fun finish(): FileResult<Unit> = opened.value.finish()
            },
        )
    }
}

/** AAC and, with an [opus] container, Opus over `MediaCodec`. */
internal fun androidEncoderPort(opus: OpusContainerFactory?): EncoderPort = AndroidEncoderPort(AndroidCodecs, opus)

internal fun androidMonitorPort(context: Context): MonitorPort =
    AndroidMonitor(AndroidMonitorTracks, AndroidDeviceCatalog(context.applicationContext))

/**
 * The capture engine. [encoders] and [monitor] are the instances the recorder writes and monitors with, so that what
 * the engine reports as supported is what they answer.
 */
internal fun androidAudioInputEngine(
    context: Context,
    encoders: EncoderPort = CommonEncoderPort(androidEncoderPort(oggOpusContainers)),
    monitor: MonitorPort = androidMonitorPort(context),
    records: RecordFactory = AndroidRecordFactory(context.applicationContext),
    loops: ReaderLoops = ThreadReaderLoops,
    attributionTag: String? = null,
): AudioInputEngine {
    val application: Context = context.applicationContext
    val catalog = AndroidDeviceCatalog(application)
    return AudioRecordEngine(
        records = records,
        attributionTag = attributionTag,
        loops = loops,
        processing = AndroidProcessing(AndroidEffects, records::supportsUnprocessedSource),
        routing = AndroidRouting(
            Build.VERSION.SDK_INT,
            catalog,
            AndroidBluetooth(application),
            isInCall = records::isInCall,
        ),
        deviceAudio = PlaybackCaptureSource(Build.VERSION.SDK_INT, AndroidProjections),
        catalog = { catalog.inputs().map { it.toPublic() } },
        observeDevices = catalog::observe,
        encoderSupport = { request -> encoderSupport(encoders, request) },
        monitoringSupport = { request -> monitor.support(request.monitoring ?: Monitoring(), request.pcmFormat()) },
        communicationMode = {
            val hold: AudioModeHold =
                sharedAudioModeOwner(application).acquire(AudioManager.MODE_IN_COMMUNICATION)
            AutoCloseable { hold.release() }
        },
        playback = AndroidPlayback(application, catalog),
    )
}

private fun encoderSupport(encoders: EncoderPort, request: RecordingRequest): Map<OutputId, Support> =
    request.outputs.files.filterIsInstance<EncodedOutput>()
        .associate { it.id to encoders.support(it.codec, request.pcmFormat()) }

private fun RecordingRequest.pcmFormat(): PcmFormat =
    PcmFormat(format.sampleRate, format.channelCount, format.sampleFormat)
