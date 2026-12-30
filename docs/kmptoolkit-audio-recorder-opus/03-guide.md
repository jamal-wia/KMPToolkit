# kmptoolkit-audio-recorder-opus — Guide

## Settings

All three settings of `Codec.Opus` are used:

| Setting | Meaning |
|---|---|
| `bitRate` | bits per second for the whole file, 6000..510000 (variable bit rate) |
| `application` | `VOIP` for speech, `AUDIO` for music and general sound, `LOW_DELAY` for the lowest encoder delay |
| `complexity` | 0 (cheapest) to 10 (best) |

The capture rate must be 8, 12, 16, 24 or 48 kHz with one or two channels. Another format is refused at `prepare` with
`RecorderError.UnsupportedCodec` (`COMBINATION_NOT_OFFERED`); ask the recorder for one of these rates, and it converts
what the device delivers.

To ask in advance, call `recorder.support(request)`, which answers with the recorder's own encoders (an `AudioInputs`
answers the same only if it was created with the same list).

## Cost

Concentus runs at roughly half the speed of native libopus, far faster than real time on a desktop core. Encoding runs
on the file output's own worker, never on the audio callback. A machine too slow for it fills the output's backlog and
ends that file with `OutputError.Backlog`; lower `complexity` for that.

## Files and failures

Packets are 20 ms, one Ogg page a second, so a file cut off by a crash keeps all but its last second. A write that
fails ends the file output with `OutputError.File` (a full disk is `FileError.NoSpace`), as for WAV and FLAC;
`OutputError.Encoder("opus", null)` means the encoder itself gave up, and the file then ends properly with what it had
encoded. Either way the other outputs and the live stream go on.

Concentus 1.0.0 fails inside on some loud, clipped input when `complexity` is above 0. The encoder then continues with
a fresh one at complexity 0: for a second the first time in a file, for the rest of the file when it happens again. The
length of the recording is kept, but a few milliseconds (about 7) at each switch are replaced by the start-up of the
new encoder, which may be heard as a click.

## Common mistakes

- Forgetting `encoders = listOf(OpusEncoding)`: desktop answers `OPTIONAL_MODULE_MISSING`.
- Asking for 44.1 kHz: Opus has no such rate. Ask for 48 kHz.
