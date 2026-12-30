# kmptoolkit-audio-recorder — Testing

`kmptoolkit-audio-recorder-testing` (Android, iOS, jvm) is the fixture module for `testImplementation` / `commonTest`.
A real recorder needs a microphone, a permission and a platform; tests use one of three doubles.

| You test | Use |
|---|---|
| code that drives a recorder (screens, view models) | `FakeAudioRecorder` |
| code that depends on the audio itself: chunks, positions, losses, files | `createTestAudioRecorder` + `ScriptedAudioInput` |
| device lists and support answers | `FakeAudioInputs` |

## `FakeAudioRecorder`

Touches no microphone and no file; every call runs on the calling thread, so use it in single-threaded tests.

```kotlin
val recorder = FakeAudioRecorder()                 // FakeAudioRecorder(directory = "/fake/recordings")
recorder.prepare(RecordingRequest(RecordingOutputs(stream = StreamOutput())))
recorder.start()
recorder.emitChunk(sineSamples(...))               // advances elapsed and emits on audio
recorder.stop()
```

The test plays the platform: `emitChunk(samples, droppedFrames, track)`, `emitEvent`, `emitLevel`,
`simulateInterruption(reason)`, `simulateOutputFailure(output, error)`. It answers as told: `permissionGranted`,
`actualInput` (with the `ActualSignal` it reports), `failNext(operation, error)`, `completeWith(result)`; `prepare`
refuses an explicit `InputSignal` that `supportReport.inputSignals` marks unsupported with
`UnsupportedCaptureOption(INPUT_SIGNAL, reason)`. It records `requests`, `deletedPaths` and
`releaseCount`.

```kotlin
recorder.failNext(RecorderOperation.PREPARE, RecorderError.PermissionDenied)
```

It does not check free space, platform support or the microphone owner, and writes no files.

## The real recorder over a scripted microphone

```kotlin
@Test
fun recordsTheScript() = runTest {
    val input = ScriptedAudioInput(listOf(ScriptStep.Audio(sineSamples(...)), ScriptStep.Gap(160), ScriptStep.Hold))
    val recorder = createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler))
    // prepare, start, then:
    input.play()
}
```

`createTestAudioRecorder(input, timeSource, coroutineContext, files)` runs the real recorder: states, chunks, positions,
losses, events and files behave as on a device, and audio arrives only when the test calls `play()`, which delivers up to
the next `ScriptStep.Hold`. Steps: `Audio(samples, track)`, `Gap(frames, track)`, `Interruption(reason)`,
`InterruptionEnded(shouldResume)`, `InputChanged(input)`, `Silenced(silenced)`, `DeviceLost`,
`HeadsetConnected(kind)`, `HeadsetDisconnected(kind)`, `Hold` and, for other engine
reports, `Event(event, track)`.
For `InputSelection.ConnectedHeadset`, `connectHeadset(kind)` and `disconnectHeadset(kind)` (or the steps above) plug and
unplug headsets at any time, also before `prepare` and during a pause; the input reported follows the selection's
priority. A recording of another selection is told nothing, except that a `BluetoothHeadset` that may fall back is
followed too. Unplugging the headset that records is a lost input under the request's `InterruptionRules`.

`bluetoothLinkDelay` is the time a Bluetooth link takes to come up at `prepare`, on the virtual time of your test
(`Duration.INFINITE`: it never does), for tests of an `InputStart`. A phone call is scripted as
`ScriptStep.Event(EngineEvent.InPhoneCall(true))`. `FakeAudioRecorder.simulatePause(reason)` plays a rule of `PAUSE`.

```kotlin
input.connectHeadset(HeadsetKind.BLUETOOTH)          // connected before prepare
recorder.prepare(request)                            // ConnectedHeadset: input.value.kind == BLUETOOTH_SCO
recorder.start()
input.disconnectHeadset(HeadsetKind.BLUETOOTH)       // input.value.kind == BUILT_IN, once the dispatcher ran
```

Files go to `files`, by default an in-memory `FakeFileAccess`; to read them back, add `kmptoolkit-files-testing` and
pass your own `FakeFileAccess()`. Only FLAC can be encoded (WAV is written) and there is no
monitoring. Only `ScriptStep.Event` needs `@OptIn(ToolkitInternalApi::class)`: it takes an engine event.
`ScriptedAudioInput` gives no capture timestamps unless built with a time
source, reports `actualInput` (with its signal) when set, answers "supported" to every question (every `InputSignal` included)
unless `supportAnswer` is set, refuses with `openFailure` when set and
refuses `start` after `stop`.

## `FakeAudioInputs` and `sineSamples`

`FakeAudioInputs(devices)` answers `support` with `supportReport`; `setDevices` replaces the list;
`microphoneModePicker`, `microphoneModePickerCount` and `releaseCount` cover the rest. `sineSamples` makes a
continuous tone for a given frame range.

## What no double shows

Permissions, real routing, processing, interruptions, encoder output and background behaviour. Check those on devices.
