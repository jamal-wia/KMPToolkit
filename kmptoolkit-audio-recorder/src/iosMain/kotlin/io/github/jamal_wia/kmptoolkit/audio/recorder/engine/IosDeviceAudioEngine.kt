@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastDeviceSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The two ways iOS has to device audio: the broadcast extension's rings, or what the app itself plays. */
internal class IosDeviceAudioEngine(
    private val appAudio: AudioInputEngine,
    private val broadcast: AudioInputEngine,
) : AudioInputEngine {
    // The engine of the last open; calls arrive from one caller at a time.
    private val opened: MutableStateFlow<AudioInputEngine?> = MutableStateFlow(null)

    override val devices: StateFlow<List<AudioDeviceInfo>> =
        MutableStateFlow<List<AudioDeviceInfo>>(emptyList()).asStateFlow()

    // Neither the app's own audio nor a broadcast the user started needs a permission of the app.
    override fun permission(): PermissionState = PermissionState.GRANTED

    override suspend fun support(request: RecordingRequest): SupportReport = of(request.sources).support(request)

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        val engine: AudioInputEngine = of(spec.request.sources)
        opened.value = engine
        return engine.open(spec, sink)
    }

    override fun start(): EngineCallResult = opened.value?.start() ?: unopened(RecorderOperation.START)

    override fun pause(): EngineCallResult = opened.value?.pause() ?: unopened(RecorderOperation.PAUSE)

    override fun resume(): EngineCallResult = opened.value?.resume() ?: unopened(RecorderOperation.RESUME)

    override fun stop() {
        opened.value?.stop()
    }

    override fun close() {
        opened.value?.close()
        opened.value = null
    }

    private fun of(sources: AudioSources): AudioInputEngine =
        if (sources is BroadcastDeviceSources) broadcast else appAudio

    private fun unopened(operation: RecorderOperation): EngineCallResult =
        EngineCallResult.Failure(RecorderError.EngineFailure(operation))
}
