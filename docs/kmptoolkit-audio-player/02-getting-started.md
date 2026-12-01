# kmptoolkit-audio-player — Getting started

Five minutes to a playing sound.

## 1. Add the dependency

```kotlin
// shared/build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player:<version>")
        }
        commonTest.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player-testing:<version>")
        }
    }
}
```

With the BOM, drop the version and name the BOM in every source set that declares a dependency:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
            implementation("io.github.jamal-wia:kmptoolkit-audio-player")
        }

        commonTest.dependencies {
            implementation(project.dependencies.platform("io.github.jamal-wia:kmptoolkit-bom:<version>"))
            implementation("io.github.jamal-wia:kmptoolkit-audio-player-testing")
        }
    }
}
```

No permission or manifest entry is needed for local playback. Streaming over plain `http://` does
need one — see [`05-platform-notes.md`](05-platform-notes.md).

## 2. Create the player on each platform

The factory differs per platform, because Android needs a `Context`, iOS needs to know which
bundle holds your assets and the desktop needs an engine. Everything after construction is common code.

```kotlin
// androidMain
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer

val player: AudioPlayer = createAudioPlayer(context)
```

```kotlin
// iosMain
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer

val player: AudioPlayer = createAudioPlayer()
```

```kotlin
// jvmMain — see "Desktop" below for the engine artifact this needs
import io.github.jamal_wia.kmptoolkit.audio.player.javafx.createJavaFxAudioPlayer

val player: AudioPlayer = createJavaFxAudioPlayer()
```

There is no DI module to install. If you use Koin, one line wraps it:

```kotlin
val audioModule = module {
    factory<AudioPlayer> { createAudioPlayer(androidContext()) }
}
```

A `factory`, not a `single`: a player is a resource with an owner, and a process-wide singleton has
nobody to release it.

## 3. Load a source and play

```kotlin
suspend fun playVoiceNote(player: AudioPlayer, url: String) {
    player.prepare(AudioSource.Remote(url))
    if (player.stateFlow.value.isPlayable) {
        player.play()
    }
}
```

`prepare` suspends until the source is playable or has failed, and reports the failure through the
state rather than throwing — so the `isPlayable` check above is how you branch, not a `try`/`catch`.

The three source kinds:

```kotlin
AudioSource.Asset("sounds/chime.mp3")      // bundled in the app package
AudioSource.File("/data/.../voice.m4a")    // already on device storage
AudioSource.Remote("https://…/track.mp3")  // streamed
```

## 4. Render the state

`stateFlow` carries everything a player UI needs, including the playhead:

```kotlin
player.stateFlow.collect { state: PlayerState ->
    playButtonEnabled = state.isPlayable
    showsPauseIcon = state.isPlaying
    progressBar = state.progress                 // 0f..1f, never NaN
    elapsedMs = state.playbackPosition ?: 0L
    totalMs = state.duration ?: 0L

    if (state is PlayerState.Error) reportToUser(state.cause)
}
```

`progress` is clamped and zero-safe, so a source whose duration the platform never reports renders
as `0f` rather than crashing a progress bar.

## 5. Release it

The player holds a native handle. Release it when whatever owns it goes away — once, explicitly:

```kotlin
override fun onDestroy() {
    player.release()
}
```

Releasing twice is harmless, and a stray tap arriving after release reaches nothing (a settings call only records its value in its flow). Full contract in
[`03-guide.md`](03-guide.md#the-release-contract).

## Desktop

The core module compiles for `jvm` but plays nothing there by itself. Pick **one** engine artifact:

| | JavaFX | vlcj |
|---|---|---|
| Artifact | `kmptoolkit-audio-player-javafx` | `kmptoolkit-audio-player-vlcj` |
| Factory | `createJavaFxAudioPlayer()` | `createVlcjAudioPlayer()` |
| Probe | `isJavaFxAudioPlayerAvailable()` | `isVlcAudioPlayerAvailable()` |
| You provide | the OpenJFX 27+ `javafx-base`, `javafx-graphics` and `javafx-media` jars for each OS | an installed VLC 3.x matching the JVM's CPU architecture |
| JDK | 25 | 21 or newer |
| Licence | OpenJFX: GPL-2 + Classpath Exception | vlcj: GPL-3, or a commercial licence |

```kotlin
// shared/build.gradle.kts
kotlin {
    jvm()
    sourceSets {
        jvmMain.dependencies {
            implementation("io.github.jamal-wia:kmptoolkit-audio-player-javafx:<version>")
            // or: implementation("io.github.jamal-wia:kmptoolkit-audio-player-vlcj:<version>")
        }
    }
}
```

For JavaFX, add the OpenJFX modules for the OS the app runs on, exactly as the video engine's
[getting-started page](../kmptoolkit-video-player-javafx/02-getting-started.md#2-add-the-openjfx-runtime) shows
(a classifier per OS, or the OpenJFX Gradle plugin); the engine has no compile-time dependency on JavaFX, so a missing runtime shows up on the first
`prepare`, not as a class-loading error. For vlcj, install VLC (or bundle it, see
[`05-platform-notes.md`](05-platform-notes.md#desktop)) and keep it the same architecture as the JVM: a
VLC for Intel does not load into an arm64 JVM.

```kotlin
// jvmMain
val player: AudioPlayer = createJavaFxAudioPlayer(
    assetDirectories = listOf("sounds"),   // AudioSource.Asset("chime.mp3") finds sounds/chime.mp3 on the classpath
)
```

Things that surprise a first desktop screen:

- **A missing runtime is reported by `prepare`, not by the factory.** Creating a player touches no native
  code. With no OpenJFX, no display or no VLC, `prepare` ends in `PlayerState.Error` holding
  `JavaFxAudioPlayerException.RuntimeUnavailable` (or `VlcAudioPlayerException.Unavailable`). To branch before
  that, call the probe, **off the UI thread**: it blocks its caller, up to about 10 s the first time JavaFX starts.
- **JavaFX keeps the JVM alive.** While the toolkit runs, JavaFX holds a non-daemon thread
  (`JavaFX-KeepAlive`), so the JVM does not end when `main` returns. End a console program with
  `Platform.exit()` or `exitProcess(...)`. Compose Desktop's `application { }` already exits when its last
  window closes. The vlcj engine uses daemon threads.
- **Do not use `Dispatchers.Main` for `coroutineContext`.** A plain JVM has no main dispatcher, and
  `Dispatchers.Main` throws where no UI dispatcher artifact (for example `kotlinx-coroutines-swing`) is on the
  classpath. The default, `Dispatchers.Default`, hosts the position poll; keep it unless you need the poll on a
  UI thread.
- **Do not pass `loadTimeout = Duration.INFINITE` with JavaFX.** On macOS JavaFX can stay silent about a file
  it cannot decode, and only the 30-second deadline turns that into an error.

## Complete example

```kotlin
class VoiceNotePlayer(private val player: AudioPlayer) {

    val state: StateFlow<PlayerState> = player.stateFlow

    suspend fun open(url: String) {
        player.prepare(AudioSource.Remote(url))
    }

    fun toggle() {
        when {
            player.stateFlow.value.isPlaying -> player.pause()
            else -> player.play()
        }
    }

    fun scrub(fraction: Float) {
        val duration: Long = player.stateFlow.value.duration ?: return
        player.seekTo((duration * fraction).toLong())
    }

    fun dispose() {
        player.release()
    }
}
```

## Read next

- [`03-guide.md`](03-guide.md) — lifecycle, errors, seeking, speed, custom engines
- [`06-testing.md`](06-testing.md) — testing the class above without a device
- [`07-migrating-to-7.md`](07-migrating-to-7.md) — coming from 6.x
