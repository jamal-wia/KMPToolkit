# kmptoolkit-audio-recorder-opus — API reference

Package `io.github.jamal_wia.kmptoolkit.audio.recorder.opus`. Since 8.0.0.

## `OpusEncoding`

```kotlin
public object OpusEncoding : DesktopEncoder
```

The Opus add-on of a desktop recorder; pass it in `createAudioRecorder(encoders = listOf(OpusEncoding))`. Stateless and
safe to share between recorders: each file gets an encoder of its own.

| Question | Answer |
|---|---|
| `Codec.Opus` at 8000, 12000, 16000, 24000, 48000 Hz, 1 or 2 channels | supported |
| any other rate or channel count | `COMBINATION_NOT_OFFERED` |
| another codec | left to the recorder |

`DesktopEncoder` is declared by `kmptoolkit-audio-recorder`; only artifacts of this suite implement it.

## Licence

This artifact is MIT. It depends on Concentus under BSD-3-Clause: [`third-party-notices.md`](third-party-notices.md).
