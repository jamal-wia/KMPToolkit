# kmptoolkit-audio-player-vlcj — Testing

## Tiers

| Task | Needs | What |
|---|---|---|
| `:kmptoolkit-audio-player-vlcj:jvmTest` | nothing | the default gate |
| `:kmptoolkit-audio-player-vlcj:jvmRealMediaTest -Pvlc.required=true` | VLC 3.x matching the JVM's architecture | the real-media tier, never in `check` |

`-Pvlc.required=true` turns the real-media classes' skip (no libVLC that can be loaded) into a failure, so a machine
meant to run the tier cannot pass by skipping it. Without the flag every real-media test skips cleanly and the task is
green. The class lists of the two tasks are explicit names in the build file, and a stale-name guard fails the task when a
name has no compiled class. A native crash inside libVLC ends the worker without the macOS crash dialog; the `hs_err`
file goes to `build/hs_err`.

## The default gate

- `VlcAudioFailureMappingTest`: each row of the mapping (`VlcUnavailableException` to `Unavailable`,
  `VlcPlaybackException` to `Playback`, the released video player, everything else unchanged), and that no video type
  is left in any cause chain.
- `VlcAudioCauseChainTest`: the cause-chain cleaner against a video type at every depth around its cut, cycles, a
  20,000-link chain, alternating video and plain links; a chain without a video type passes as the same instance.
- `VlcAudioErrorChainEndToEndTest`: through the real player over `FakeVideoPlaybackEngine`, a failed load and a failure
  after the load reach `stateFlow` as the audio types with no video type in the chain.
- `VlcAudioFactoryTest`: the `1/32..32` rate range, `vlcArgs` copied, the class-loader rule, asset resolution through
  `assetDirectories`, `AudioPlayerConfig(maxPlaybackSpeed = 64f)` reporting an end of `32f`.
- `VlcAudioNoVlcTest`: with a video engine (the seam) whose libVLC refuses its arguments, `prepare` reports `Unavailable`
  on every machine, whether or not a VLC is installed, and the engine is built with the arguments the app passed; the probe answers `false` instead of throwing (only `OutOfMemoryError` and `StackOverflowError` propagate); a missing file is a `FileNotFoundException`.
- `VlcAudioPublicSurfaceTest`: the public surface names no video type and no VLCJ type.

## The real-media tier

Fixtures: `silence-8khz-1s.wav`, `silence-aac-3s.m4a` and `tone-440hz-1s.mp3`, all under 20 KB.

- `VlcAudioPlaybackRealMediaTest`: WAV, M4A, MP3 and a local file play to `Completed`; `RepeatMode.One` passes two
  cycles without `Completed`; volume 0 and 1 change nothing in the state; speed 1.5 holds after a pause and a resume; a
  seek while playing stays `Playing` and the track then completes.
- `VlcAudioChurnRealMediaTest`: 200 prepare/unload cycles over a local file. What is counted is what the engine owns:
  live sources (loads minus releases, counted by a decorator), threads named `kmptoolkit-*` (at most the engine's one
  teardown thread), non-daemon threads.
- `VlcAudioLoadTimeoutRealMediaTest`: a local `HttpServer` that never answers ends a prepare with
  `AudioPlayerLoadTimeoutException` under a 2 s config; the test stops the server in its teardown.
- `VlcAudioRefusedOptionRealMediaTest`: the same contract as the seam test of `VlcAudioNoVlcTest`, through the real libVLC
  with an unknown argument. It is in this tier because a libVLC 3 that refuses an argument has been seen to wedge its
  JVM on Windows; `jvmRealMediaTest` has a task timeout so a wedge ends the task instead of stalling a build.
- `VlcAudioFakeVersusRealMediaTest`: one table of engine scripts through `FakePlaybackEngine` and through the real
  engine; the observable state must be equal after every step.

**Not observed for this release.** No VLC matching the JVM's architecture was available (the Mac's VLC is x86-64, the
JVM arm64) and none was downloaded, so none of these classes has run against a real libVLC: they compile, pass the
stale-name guard and skip. The row stays "not observed" until a machine with a matching VLC runs the task with
`-Pvlc.required=true`.

Not covered: Linux, Windows, device change or loss, the cost of decoding the picture of a video file.
