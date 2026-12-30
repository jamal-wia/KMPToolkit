# kmptoolkit-audio-recorder-opus — Overview

Opus (`.opus`) recording for [`kmptoolkit-audio-recorder`](../kmptoolkit-audio-recorder/01-overview.md) on desktop
JVMs (Windows, macOS, Linux). Android and iOS encode Opus with the system's codec and need nothing from this artifact.

## What it is, and what it is not

- **An encoder add-on.** You pass `OpusEncoding` to `createAudioRecorder`; the request, the events, splitting and the
  files are the recorder's. The same `Codec.Opus` request then works on every platform.
- **Explicit.** No service loader and no global registry: a recorder uses the encoder only if you pass it.
- **Pure Java.** No native library, JDK 21 as the rest of the suite.
- **Not an encoder library of its own.** It offers no API to encode buffers or files outside a recording, no decoder
  and no playback.

## At a glance

| | |
|---|---|
| Coordinates | `io.github.jamal-wia:kmptoolkit-audio-recorder-opus` |
| Targets | JVM only |
| Entry point | `OpusEncoding` |
| Formats | Ogg Opus (RFC 7845); 8, 12, 16, 24, 48 kHz, mono or stereo |
| Encoder | [Concentus](https://github.com/lostromb/concentus) (`com.plasmoverse:concentus:1.0.0`), a port of libopus 1.1.2 |
| Licence | this artifact MIT; Concentus BSD-3-Clause |

## Licence and patents

Concentus is BSD-3-Clause: an application that redistributes it must reproduce its copyright notice and disclaimer in
the documentation or other materials of the distribution. The text is in
[`third-party-notices.md`](third-party-notices.md).

Xiph.Org, Broadcom and Microsoft license the Opus patents royalty-free to everyone for conforming implementations
([Opus licence](https://opus-codec.org/license/)).

## Where to go next

- [`02-getting-started.md`](02-getting-started.md): the dependency and a first recording.
- [`03-guide.md`](03-guide.md): settings, errors, limits.
- [`04-api-reference.md`](04-api-reference.md): the public symbols.
