# kmptoolkit-audio-player-javafx — Testing

## Tiers

| Task | Needs | What |
|---|---|---|
| `:kmptoolkit-audio-player-javafx:jvmTest` | no display | the default gate |
| `:kmptoolkit-audio-player-javafx:jvmRealMediaTest -Pjavafx.required=true` | a display, JDK 25 | the real-media tier, never in `check` |

Both run on a JDK 25 launcher with the OpenJFX jars of the host (classifier chosen in the build file). A native crash
inside OpenJFX ends the worker without the macOS crash dialog; the `hs_err` file goes to `build/hs_err`. `-Pjavafx.required=true`
turns the real-media classes' skip (no display, no OpenJFX) into a failure. The two class lists are explicit names in
the build file and a stale-name guard fails the task when a name has no compiled class.

## The default gate

- `JavaFxAudioFailureMappingTest`: the mapping of the video engine's failures (`RuntimeUnavailable`, `LoadTimedOut`,
  `VideoPlayerReleasedException`, everything else unchanged), and that no video type is left in the cause chain.
- `JavaFxAudioFactoryTest`: the engine is built with the ready bound disabled, the `0..8` rate range, the class loader
  rule, asset resolution through `assetDirectories`, the speed range of a player.
- `JavaFxAudioNoRuntimeTest`: on a class loader that cannot see OpenJFX the player is created, `prepare` reports
  `Error(JavaFxAudioPlayerException.RuntimeUnavailable)`, the probe answers `false`, no video type escapes.
- `JavaFxAudioPublicSurfaceTest`: the public surface names no video type.

## The real-media tier

Fixtures: `silence-8khz-1s.wav`, `silence-aac-3s.m4a` and `tone-440hz-1s.mp3` (one second of 440 Hz, mono, 22.05 kHz,
32 kbit/s), all under 20 KB.

- `JavaFxAudioPlaybackRealMediaTest`: WAV, M4A, MP3 and a local file play to `Completed`; `RepeatMode.One` passes two
  cycles without `Completed`; volume 0 and 1 change nothing in the state; speed 1.5 holds after a pause and a resume; a
  seek while playing stays `Playing` and the track then completes.
- `JavaFxAudioChurnRealMediaTest`: 200 prepare/unload cycles over a local file. What is counted is what the engine owns:
  live sources (loads minus releases, counted by a decorator), threads named `kmptoolkit-*`, non-daemon threads.
- `JavaFxAudioLoadTimeoutRealMediaTest`: a local `HttpServer` that never answers ends a prepare with
  `AudioPlayerLoadTimeoutException` under a 2 s config; the test stops the server in its teardown.
- `JavaFxAudioFakeVersusRealMediaTest`: one table of engine scripts through `FakePlaybackEngine` and through the real
  engine; the observable state must be equal after every step.

Not covered: Linux (not observed), Windows (a manual `RELEASING.md` row), device change or loss, pitch at speed other
than 1.
