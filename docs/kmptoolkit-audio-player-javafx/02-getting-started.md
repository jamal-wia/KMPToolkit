# kmptoolkit-audio-player-javafx — Getting started

## 1. Add the dependency

The engine goes into your desktop source set only; the audio module is a common dependency as usual.

```kotlin
kotlin {
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player:<version>")
        }
        jvmMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player-javafx:<version>")
        }
    }
}
```

With the BOM, drop the versions and name the BOM in every source set that declares a dependency.

## 2. Add the OpenJFX runtime

This artifact references no JavaFX class at compile time and does not bring OpenJFX: the jars are published per
operating system and CPU, and only your app knows which ones it ships to. Supported: OpenJFX **27 or newer** on
**JDK 25 or newer**. The three options (name the classifier yourself, the OpenJFX Gradle plugin, a JDK that bundles
JavaFX) are the same as for the video engine and are described in
[`kmptoolkit-video-player-javafx/02-getting-started.md`](../kmptoolkit-video-player-javafx/02-getting-started.md#2-add-the-openjfx-runtime).
All three jars are needed: `javafx-base`, `javafx-graphics`, `javafx-media`.

## 3. Create the player

```kotlin
// jvmMain
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.javafx.createJavaFxAudioPlayer

val player: AudioPlayer = createJavaFxAudioPlayer()
```

Then, from common code, exactly as on the other platforms:

```kotlin
scope.launch {
    player.prepare(AudioSource.Asset("sounds/chime.mp3")) // a classpath resource on desktop
    player.play()
}
```

`AudioSource.Asset` on desktop is a **classpath resource path**: `src/jvmMain/resources/sounds/chime.mp3` is
`"sounds/chime.mp3"`. Release the player when the screen goes away, as on every platform.

## 4. Two things to know on the first screen

- **The JVM does not end on its own.** While the JavaFX toolkit runs, JavaFX keeps a non-daemon thread
  (`JavaFX-KeepAlive`). A program whose `main` returns must end with `Platform.exit()` or `exitProcess(...)`. Compose
  Desktop's `application { }` already exits the process when its last window closes.
- **Do not pass `Dispatchers.Main` as the `coroutineContext`.** A plain JVM has none, and the default
  (`Dispatchers.Default`) is right: the context hosts only the position polling.

If `stateFlow` shows `Error(JavaFxAudioPlayerException.RuntimeUnavailable)` after `prepare`, the OpenJFX runtime is
missing or the toolkit cannot start (no display): the exception's `cause` says which.
