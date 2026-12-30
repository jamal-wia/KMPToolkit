# kmptoolkit-audio-recorder-opus — Getting started

```kotlin
// build.gradle.kts of the desktop (jvm) source set
implementation(platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
implementation("io.github.jamal-wia:kmptoolkit-audio-recorder")
implementation("io.github.jamal-wia:kmptoolkit-audio-recorder-opus")
```

```kotlin
// jvmMain
val recorder: AudioRecorder = createAudioRecorder(encoders = listOf(OpusEncoding))

// shared code, the same on Android and iOS
val request = RecordingRequest(
    outputs = RecordingOutputs(
        files = listOf(EncodedOutput(OutputId("note"), Codec.Opus(bitRate = 24_000, application = OpusApplication.VOIP))),
    ),
    format = CaptureFormat(sampleRate = 48_000),
)
recorder.prepare(request)
recorder.start()
// ...
recorder.stop()   // RecordingResult.files holds the .opus file
```

See the recorder's [getting started](../kmptoolkit-audio-recorder/02-getting-started.md) for permissions and results.
