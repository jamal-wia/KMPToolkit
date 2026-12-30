// The iosMain metadata compilation does not take the opt-ins the build script gives the platform compilations.
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.sample.broadcast

import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastAudioChannel
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastAudioForwarder
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastOutputs
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.reinterpret
import platform.ReplayKit.RPSampleBufferType

/**
 * What the sample's SampleHandler.swift calls: the whole work of the extension is handing each sample buffer to the
 * library's [BroadcastAudioForwarder]. [appGroupIdentifier] is the App Group the app and the extension share. With
 * [writeWav] and [writeFlac] the extension also writes its own files into the group's `broadcast` directory, whether
 * or not the app runs.
 */
public class LabBroadcast(appGroupIdentifier: String, writeWav: Boolean, writeFlac: Boolean) {
    private val forwarder: BroadcastAudioForwarder = BroadcastAudioForwarder(
        BroadcastAudioChannel(appGroupIdentifier),
        BroadcastOutputs(wav = writeWav, flac = writeFlac),
    )

    /** [sampleBuffer] is the `CMSampleBuffer` ReplayKit delivered, as an opaque pointer; valid only during the call. */
    public fun forward(sampleBuffer: COpaquePointer, type: RPSampleBufferType) {
        forwarder.forward(sampleBuffer.reinterpret(), type)
    }

    public fun finished() {
        forwarder.broadcastFinished()
    }
}
