# Migrating to 8.0 (audio player)

These changes are iOS only and concern a player with `managesAudioSession = true`, the default.

- **The session is claimed at `play()`, not at `prepare`.** A file loads during a phone call and other apps keep playing
  until `play()`. A play the system refuses leaves the player `Paused` with the reason in `playRefusalFlow`; 7.0
  ignored the refusal.
- **Other apps are told that they may go on** once the last holder of the suite lets go of the session; in the
  background that waits for the foreground. Remove your own `setActive(false, ...)` call. For the 7.0 behaviour pass
  `createAudioPlayer(resumeOtherApps = false)`.

The rules are in the [platform notes](05-platform-notes.md). The recorder has its own
[migration guide](../kmptoolkit-audio-recorder/07-migrating-to-8.md).
