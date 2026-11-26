# kmptoolkit-audio-player-vlcj — Getting started

Read the licence section of [`01-overview.md`](01-overview.md) first: this engine brings GPL-3.0 VLCJ into your app.

## 1. Install VLC

On the development machine: VLC 3.x from [videolan.org](https://www.videolan.org/vlc/), at its default location. It
must match the JVM's CPU architecture: on Apple silicon take the **Apple Silicon or Universal** build, because an
Intel-only VLC cannot be loaded by an arm64 JVM. How VLC is found, and how to ship it, is in
[`05-platform-notes.md`](05-platform-notes.md).

## 2. Add the dependency

The engine goes into your desktop source set only; the audio module is a common dependency as usual.

```kotlin
kotlin {
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player:<version>")
        }
        jvmMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player-vlcj:<version>")
        }
    }
}
```

With the BOM, drop the versions and name the BOM in every source set that declares a dependency. Only the desktop
source set names the engine, so the GPL dependency never reaches your Android or iOS build.

## 3. Create the player

```kotlin
// jvmMain
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.vlcj.createVlcjAudioPlayer

val player: AudioPlayer = createVlcjAudioPlayer()
```

Creating the player never touches libVLC, so it cannot fail. VLC is located on the first `prepare`.

Then, from common code, exactly as on the other platforms:

```kotlin
scope.launch {
    player.prepare(AudioSource.Asset("sounds/chime.mp3")) // a classpath resource on desktop
    player.play()
}
```

`AudioSource.Asset` on desktop is a **classpath resource path**: `src/jvmMain/resources/sounds/chime.mp3` is
`"sounds/chime.mp3"`. Release the player when the screen goes away, as on every platform.

## 4. Check for VLC where it matters

```kotlin
// Off the UI thread: it searches for libvlc and loads it.
if (!withContext(Dispatchers.IO) { isVlcAudioPlayerAvailable() }) {
    showInstallVlcScreen() // your UI, your copy: the library ships no text
}
```

If you skip the check, nothing crashes: `prepare` settles on `PlayerState.Error` whose cause is
`VlcAudioPlayerException.Unavailable`, and your usual error UI shows. Do not pass `Dispatchers.Main` as the
`coroutineContext`: a plain JVM has none, and the default (`Dispatchers.Default`) is right, because the context hosts
only the position polling.
