# Architecture

Cross-cutting principles every `kmptoolkit-*` module follows, and the reasoning behind each one.
Read this once, before your second module — it explains conventions you'll otherwise have to
rediscover module by module.

## No dependency-injection framework

No module depends on Koin, Hilt, Kodein, or any other DI library. A module's public API is an
interface plus a plain factory function:

```kotlin
val player: AudioPlayer = createAudioPlayer(config = AudioPlayerConfig(...))
```

**Why:** a library that hands you a `Module { }` block locks every consumer into that DI framework.
KMPToolkit modules are meant to drop into a Koin app, a Hilt app, a hand-wired app, or no DI at all
— you decide how to construct and hold the instance.

If you use Koin (or another framework), wrapping the factory in your own module definition is a
few lines:

```kotlin
val audioModule = module {
    single<AudioPlayer> { createAudioPlayer(config = get()) }
}
```

## Platform factories, not `expect fun`

A module whose implementation is platform-specific exposes a **common interface** plus a factory
declared separately in each platform source set — not a single `expect fun` with one shared
signature:

```kotlin
// commonMain — the type your shared code depends on
public interface HapticFeedback { public fun perform(type: HapticType): HapticResult }

// androidMain
public fun createHapticFeedback(context: Context): HapticFeedback
// iosMain
public fun createHapticFeedback(): HapticFeedback
```

**Why:** platforms genuinely need different things to construct the same abstraction — Android
needs a `Context`, iOS needs a bundle or a sound resolver or nothing at all. An `expect fun` forces
one signature on both, so every platform ends up declaring parameters it ignores, or the module
invents an `expect class PlatformContext` wrapper that exists purely to satisfy the shape. Both
make the API lie about what a platform actually requires.

Shared code never calls the factory: it takes the interface as a constructor parameter. Only the
platform entry point — `Application.onCreate`, an iOS app delegate — names the factory, and that
code is already platform-specific.

## Configuration instead of hardcoded identifiers

Nothing in the toolkit hardcodes a SharedPreferences name, a Keychain service string, a
notification channel id, or a background-task identifier. Every module that needs one of these
takes it through a config object in its constructor/factory, with a default derived from the
consumer's own package name where a sensible default exists:

```kotlin
data class StorageConfig(
    val preferencesName: String = "kmptoolkit_prefs",
    val keychainService: String? = null, // defaults to the app's bundle id on iOS
)
```

**Why:** a library that hardcodes its own identifier namespace collides the moment two
KMPToolkit-based libraries — or two versions of the same one — end up in the same process, and
makes it impossible for two features of the same app to keep separate storage. See the module's own
`docs/<module>/01-overview.md` for its specific config type and defaults.

## No user-facing text

Modules return typed state and typed errors, never a string meant for display. `AudioPlayer`
exposes `PlayerState.Error(cause: Throwable)`, not `"Playback failed"`. Translating and presenting
that state is the consuming app's responsibility — it already owns its localization pipeline and
copy tone; the toolkit would only get in the way.

## Public API and `@ToolkitInternalApi`

Every module builds with `explicitApi()` in strict mode: a symbol's visibility must be stated, not
inferred, and anything not meant for consumers is `internal`.

Some code needs to be visible **across** kmptoolkit modules without being part of the public
contract. That code is `public` — Kotlin has no visibility between "same module" and "everyone" —
and marked with an opt-in annotation that lives in the internal support artifact `kmptoolkit-core`
(package `io.github.jamal_wia.kmptoolkit.core`):

```kotlin
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Cross-module internal API — not part of the public contract.")
@Retention(AnnotationRetention.BINARY)
public annotation class ToolkitInternalApi
```

`kmptoolkit-core` is not a module you depend on: it is pulled in transitively by the modules that
share something through it (today: the `StateMachineLock` the audio player, the video player and
the audio recorder serialize their state machines with; the iOS idle-timer holder the system-bars
wake lock and the video surface share; the iOS audio-session coordinator and audio engine; the hook through which `kmptoolkit-scheduler-ringing` replaces a
pending notification of `kmptoolkit-scheduler` on iOS and drops an alarm cancelled while it is being delivered on
Android; and the marker itself, which `kmptoolkit-files` exposes as an
`api` dependency for its internal SPI). Everything in it
is `@ToolkitInternalApi`; see [`kmptoolkit-core/`](kmptoolkit-core/01-overview.md).

If your code needs `@OptIn(ToolkitInternalApi::class)` to compile against a KMPToolkit module,
you're depending on an implementation detail that can change in any release without a major-version
bump.

## Test fixtures ship as separate `-testing` artifacts

Where a module offers a test double — `InMemoryKeyValueStorage`, a fake uploader, a recording
cleaner — that fixture lives in its own artifact (`kmptoolkit-storage-testing`), never in the
production module:

```kotlin
dependencies {
    implementation("io.github.jamal-wia:kmptoolkit-storage")
    testImplementation("io.github.jamal-wia:kmptoolkit-storage-testing")
}
```

**Why:** a fixture can pull in test infrastructure a production module has no business depending
on — `kmptoolkit-scheduler`'s `RecordingAlarmScheduler`, for instance, is exercised through
`kotlinx-coroutines-test`. Shipping fixtures inside the production module would put that kind of
test framework on the **runtime classpath of every consuming app**. Kotlin Multiplatform has no way
to expose one module's `commonTest` to a consumer, so a separate published artifact is the only
mechanism that keeps the production POM clean.

The cost is one extra artifact per module that has fixtures, and it is worth paying: a consumer who
never writes a test never downloads the fixture, and one who does gets it under
`testImplementation` where it belongs.

## ABI validation and semver

Every module's public ABI is dumped to `<module>/api/` and checked on every build (`checkKotlinAbi`,
wired by the `kmptoolkit.library` convention plugin — see `build-logic/`). A change to the dump
must be intentional (`./gradlew updateKotlinAbi`) and reviewed like any other change to public API.

Version policy:

- **Patch** — bug fixes, no public API change.
- **Minor** — additive public API only (new module, new function, new optional parameter with a
  default).
- **Major** — any breaking change to a published module's public API.

These rules apply to the **suite as a whole, not to one module at a time**: every artifact takes its
version from the single `kmptoolkit.version` property and they are all released together. So a
breaking change in any one module bumps the major version of every artifact, and a module that did
not change at all is still republished under the new number. That is the deliberate trade — it is
what lets the BOM guarantee a classpath can never mix two releases.

**Before `1.0.0`**, a breaking change is still possible in a minor bump but is called out explicitly
in `CHANGELOG.md` under its own `Breaking` heading — see `CHANGELOG.md`'s own header note. After
`1.0.0`, a breaking change requires a major version.

### One artifact leaks generated types, deliberately

`kmptoolkit-uploader-sqldelight` publishes the types SQLDelight generates from its `.sq` file —
`KmpToolkitUploaderDatabase`, its query object, and the row type. SQLDelight has no option to
generate them `internal`, so they are in the ABI whether or not they are meant to be API.

Two consequences a consumer should know, both stated in that module's `04-api-reference.md` rather
than hidden:

- **A schema change is an ABI change**, and is versioned as one. In practice this is the honest
  outcome anyway: changing the table shape changes what a stored queue means.
- **Nothing stops a consumer reaching past `UploaderStore` into the table directly.** Doing so
  bypasses every invariant the store upholds — lease handling, the compare-and-set in
  `recordFailure`, ordering. It is unsupported, and the module says so; it cannot be prevented.

## Compose modules are opt-in artifacts

Only six modules depend on Compose Multiplatform: `kmptoolkit-systembars`,
`kmptoolkit-logging-overlay`, `kmptoolkit-language-compose`, `kmptoolkit-hardware-keys`,
`kmptoolkit-video-player-compose` and `kmptoolkit-permission-compose`. Every other module is plain Kotlin
with no UI framework dependency — adding, say, `kmptoolkit-uploader` to a non-Compose (or non-UI)
target never pulls in Compose. A module whose core capability is useful outside Compose too splits
into a plain-Kotlin base and a `-compose` companion (`kmptoolkit-language` /
`kmptoolkit-language-compose`, `kmptoolkit-video-player` / `kmptoolkit-video-player-compose`) rather
than pulling Compose into the base — see the base module's own
`01-overview.md` for why.

Apple targets are uniform across the suite: every module publishes `iosArm64` and
`iosSimulatorArm64`, and none publishes `iosX64`. The legacy Intel simulator is superseded by
`iosSimulatorArm64` on Apple-silicon Macs, Compose Multiplatform 1.11+ publishes no `iosX64`
artifact at all, and dropping it keeps the suite's published-file count — five coordinates per
module, six for each module that also publishes `jvm`, two for a JVM-only module — inside Maven Central's
per-namespace limits (see `RELEASING.md`). The target
list is recorded in each module's `.klib.api` dump.

## One module is Android-only

`kmptoolkit-activity` publishes `android` and nothing else. It is the only module that does, and the
reason is not that iOS support is unfinished — it is that there is nothing to support.

The module answers one question: *which `Activity` is resumed right now*. UIKit has no counterpart.
A view controller is owned by the app's own hierarchy and reached directly, so an iOS `actual` here
could only be a fiction — an interface that compiles, resolves to nothing, and silently does not
work for anyone who believed it. Publishing a target to preserve a symmetry that the platform does
not have is worse for a consumer than publishing no target at all, because the first failure then
happens at runtime on a device instead of at compile time on a laptop.

That is the bar for a second Android-only module, and it is a high one: the capability must be
*absent* on iOS, not merely unimplemented or shaped differently there. A capability that exists on
both platforms in different forms is exactly what `expect`/`actual` is for, and belongs in a
two-target module like every other one in the suite.

Consumers depend on it from `androidMain`. `kmptoolkit-systembars`, `kmptoolkit-permission`,
`kmptoolkit-biometric` and `kmptoolkit-location` all do — the first three each carried a private copy
of the tracker before it had a home of its own.

## Opening system screens

A module that opens a system screen — a Settings page, a system wizard — never hard-codes how. It
builds a `SystemScreenRequest` (every candidate intent, in order, without launch flags, plus a
`SystemScreenKind` it declares next to its own API) and hands it to a `SystemScreenLauncher` from
`kmptoolkit-activity`, once per logical request. Which task the screen lands in affects Back,
Recents, split screen, two-pane Settings and lock-task mode, and no one answer is right for every
app, so it is the consumer's choice, made in one place for every module.

The rules for a module that does this:

- **Offer a `…WithLauncher` factory** that takes a `SystemScreenLauncher` as a required parameter —
  a function of its own name, not an overload: a new overload of an existing factory makes an untyped
  reference to it (`::createLocationProvider`, as in a DI module) ambiguous. A factory name that is
  already overloaded can take another overload without that cost — `createBiometricGate(context,
  activityAccess)` is one.
- **Keep the existing factories' defaults**, documented on each: `SystemScreenLauncher.SeparateTask`
  where the factory has only a `Context`, and — where a factory already opened a screen from its own
  activity tracker, as `kmptoolkit-permission`'s controller does — `callerTask` on that tracker. Screens a lock-task app
  is known to open (biometric enrolment) default to `SeparateTask` everywhere.
- **Never bare `FLAG_ACTIVITY_NEW_TASK`.** It reuses any background task with the target's affinity;
  for Settings that is a stale deep-link task, and the user ends up on an unrelated page. Every
  `kmptoolkit-*` release up to 1.6.0 had this bug in three modules.
- **Call the launcher once per logical request with every candidate**, most specific first. Map
  `false`, or a launcher that throws, to the module's own "could not open" answer, and apply throttles
  before calling the launcher, so a consumer's launcher never sees a throttled request.
- **Declare kinds as `object`s or final classes implementing the open `SystemScreenKind`** — never an
  enum or sealed type, so a new screen is an addition, not a break.

## Desktop targets

Twenty-one artifacts also publish `jvm`: `kmptoolkit-systembars`, `kmptoolkit-storage`,
`kmptoolkit-files` and `kmptoolkit-location`, each with its `-testing` fixtures, `kmptoolkit-language`
with `kmptoolkit-language-compose`, `kmptoolkit-hardware-keys`, `kmptoolkit-hijri`, `kmptoolkit-logging`,
`kmptoolkit-video-player` with its `-testing` and `-compose` companions, `kmptoolkit-audio-player` with its
`-testing` fixtures, `kmptoolkit-audio-recorder` with its `-testing` fixtures, and the internal support artifact
`kmptoolkit-core`. Seven more are **JVM-only** — the desktop
video engines `kmptoolkit-video-player-vlcj` and `kmptoolkit-video-player-javafx`, the desktop audio engines
`kmptoolkit-audio-player-javafx` and `kmptoolkit-audio-player-vlcj` with their internal adapter
`kmptoolkit-audio-player-video-bridge`, the desktop Opus encoder `kmptoolkit-audio-recorder-opus`, and the optional
JDK 21 key-store bridge `kmptoolkit-storage-jna`, built with the `kmptoolkit.library.jvm` convention. Every other module stays Android + iOS,
and the exception is narrow and deliberate.

All of them are compiled to one bytecode level, Java 21, so a desktop consumer needs JDK 21 or
newer (the OpenJFX engine needs JDK 25 at runtime for OpenJFX's own sake). That level is fixed in
build-logic (`DESKTOP_JVM_TARGET`) rather than inherited from the JDK the Gradle daemon happens to
run on: it is part of what a consumer depends on, and changing it is a consumer-visible change that
belongs in the changelog.

Most modules expose a capability an app either wants on a platform or does not ask for there at all
— a consumer with no use for haptics on desktop simply does not call into `kmptoolkit-haptics` from
its desktop source set. These are different, because their types are the kind a consumer puts
in **shared** code:

- **System bars.** The module's whole premise is that *a screen states what it wants from the bars
  without knowing where it runs*. An app sharing one UI tree between phone and desktop puts
  `SystemBarsEffect` in that tree. Desktop windows have no OS status or navigation bar, so every
  platform call in `jvmMain` is a no-op — but the layer stack (per-axis ownership,
  restore-by-removal, no lost update) lives in `commonMain` and behaves identically, so a screen
  claiming and releasing an override behaves the same on every target.
- **Language.** `AppLanguage` is a type a consumer threads through the public API of its shared
  modules — a settings repository, a language picker, a screen's state — and `AppLocale` wraps the
  root of a shared UI tree. Here the JVM half is real rather than a no-op: a desktop JVM has a
  process-wide default locale, and an operating-system language to return to.
- **Storage.** `KeyValueStorage`, `EncryptedKeyValueStorage` and `StorageResult` are the types a consumer's shared settings,
  session and repository code takes as parameters. The JVM half is real, like language's: a properties-file store the app
  points at its own directory, and two encrypted stores. The OS-key store keeps one data key in the macOS keychain, Windows
  DPAPI or the Linux Secret Service and the data in an encrypted owner-only file; the app-key store takes a passphrase or a
  raw key from the app and calls no operating-system API at all. Both answer the same typed `StorageResult` and
  `StorageError` as on Android and iOS, so shared code handles one set of failures everywhere. A desktop machine without a
  usable key store (a headless Linux, a JDK 21 without the bridge) answers `Unsupported(reason)` and never silently falls
  back to plaintext. The design notes follow.
  - **The native binding is runtime-gated, not a second artifact by default.** The OS calls go through a small internal seam
    (`NativeKeyStoreBinding`, public only for the opt-in marker `@ToolkitInternalApi`). On JDK 22 and newer the binding is
    inside `kmptoolkit-storage` itself and calls the OS through the Foreign Function and Memory API (`java.lang.foreign`), so
    the consumer adds no dependency. FFM is final only from JDK 22 while the suite's bytecode level stays Java 21, so those
    classes are a separate compilation of the `jvm` target (the `kmptoolkit.ffm` convention plugin in build-logic): compiled
    with a JDK 25 toolchain at bytecode level 21, checked by a second compilation against the JDK 22 API so that nothing newer
    slips in, packed into the same `jvm` jar, and loaded by one fixed class name behind a `Runtime.version().feature() >= 22`
    gate. A plain-store user never loads any of it, and there is no `ServiceLoader` and no scan of the classpath.
  - **`kmptoolkit-storage-jna` is the second opt-in artifact, with the video engines as precedent.** On JDK 21, where FFM does
    not exist, the same seam is implemented with JNA (`jna-jpms`, core only) in a separate JVM-only artifact. Adding the
    dependency is the whole opt-in; it has no public API. It stays out of the core for the reason the video engines do: a
    consumer that does not need a native library must not inherit one (here a third-party dependency and a native-access
    warning on JDK 24 and newer), and it is deliberately a **bridge**, deprecated when the suite's desktop baseline reaches
    JDK 22. A JDK 21 app without the artifact still has the plain and the app-key stores; the OS-key store answers
    `Unsupported(UNSUPPORTED_RUNTIME)`.
  - **The bar is met by the types, not by the native code.** The desktop target exists because the secure store's *types* sit in
    shared code. A native binding on desktop is the implementation of a capability that type already promises, so it
    ships with the module that owns the type or, where it needs a dependency the core must not carry, as an opt-in artifact
    like the video engines and the JNA bridge. It is not a reason to add a desktop target to any other module.
  - **Safe defaults of the files.** Store, temporary and lock files are created owner-only (POSIX 0600; on Windows an
    explicit ACL for the current user and SYSTEM), directories the library creates are 0700 and an existing directory is
    never changed (on macOS the mode is the whole guarantee: an inheritable ACL entry of the parent is still inherited); writes across processes are serialised through a `<file>.lock` sibling. The platform notes
    (`docs/kmptoolkit-storage/05-platform-notes.md`) hold the threat model and the packaging requirements
    (`--enable-native-access=ALL-UNNAMED`, `jdk.security.auth` under `jlink`, ProGuard rules).
- **Files.** `FileAccess` and `KeyedMutex` are types a consumer threads through **shared** code —
  a repository that writes its records, a cleaner that deletes a cache tree — and a consumer's own
  shared file helpers compile for `jvm` as well. The bar is met twice: `kmptoolkit-storage`'s JVM
  store depends on this module, and omitting the target would stop any shared module that takes a
  `FileAccess` from compiling for desktop. The JVM half is real, not a no-op: the same engine runs
  over `java.nio`, including the Windows rules (reserved names, the rename retry, the in-process
  gate).
- **Logging.** `Logger` is the seam a consumer's shared code logs through: a repository, a controller or a
  provider takes one as a parameter. The JVM sink is real: `platformLogSink()` writes `<L>/<tag>: <message>`
  and the stack trace to standard error, each event in one step so that concurrent events never interleave
  (the logging module's `05-platform-notes.md` has the locking details).
- **Location.** The geo math and `GeoCoordinates` / `LocationReading` are threaded through shared code: a
  catalogue of places, a distance filter, a repository that stores positions, a presenter that takes a
  `LocationProvider`. The geo half is real, like hijri's: the same pure Kotlin answers on the phone and in a
  desktop unit test. The providers answer the typed `UNSUPPORTED` state, because no desktop location source
  exists here and the library will not invent one (no IP lookup); a consumer, or a future engine artifact,
  implements `LocationProvider` for the engine it chooses. The JVM factories take no logger.
- **Hardware keys.** `DialogWindowHardwareKeyEffect` is called from inside dialog content, and
  dialog content is typical shared UI. Desktop has no Android-style per-window key routing, so the
  `jvm` actual is a no-op — the target exists only so that the shared dialog compiles.

- **Video player.** A video screen is shared UI: `VideoPlayer(...)` and `rememberVideoPlayer(...)`
  sit in the same tree on every target. Unlike the modules above, the desktop half is a real
  capability — but its engine is the one thing the video-player core must not choose for the app: both desktop
  engines carry their own licence (VLCJ is GPL-3, OpenJFX GPL-2 + Classpath Exception) and their own
  runtime requirement (an installed VLC, or the OpenJFX jars per OS). So the video-player core and Compose modules
  publish `jvm` with no engine at all, each engine is a separate JVM-only artifact the app opts into,
  and the app picks one once at its root (`LocalVideoPlayerFactory`). The MIT video-player core never makes a
  consumer inherit a GPL dependency it did not ask for.
- **Audio player.** Like the video player, an audio feature is shared code: a view model takes an `AudioPlayer`, and a
  shared module that does cannot compile for desktop without the target. So `kmptoolkit-audio-player` and its
  `-testing` fixtures publish `jvm` with no engine at all. The engines are opt-in artifacts for the same two reasons as
  in video: each carries its own licence (OpenJFX GPL-2 + Classpath Exception, vlcj GPL-3) and its own runtime
  requirement (the OpenJFX jars per OS, or an installed VLC). `kmptoolkit-audio-player-javafx` and
  `kmptoolkit-audio-player-vlcj` are thin adapters over the released video engines, through one internal
  `kmptoolkit-audio-player-video-bridge`, so the audio player inherits engines that are already hardened and the
  suite keeps one native-player implementation per engine rather than two. The bridge is published only so the two
  engine artifacts resolve; its public symbols are `@ToolkitInternalApi`.
- **Audio recorder and live playback.** A recording request, its chunk stream and its events are the types of shared
  code (a speech recognizer, a call screen), and `LiveAudioPlayer` plays in the same place, so
  `kmptoolkit-audio-recorder` and its `-testing` fixtures publish `jvm` like the player. The desktop half is real and
  is built the way the secure store's native binding is: `kmptoolkit-core` owns one `DesktopAudioHost` seam that runs
  on Java Sound on JDK 21, and on JDK 22+ loads the CoreAudio, WASAPI or PulseAudio host of its own `ffm` compilation
  (`kmptoolkit.ffm`) by one class name behind the same runtime gate. The consumer adds no dependency and no native
  library. Where a system or a runtime cannot do something, the answer is a typed unsupported, never a silent gap.
  The one codec the desktop systems do not offer, Opus, is the separate JVM-only `kmptoolkit-audio-recorder-opus`: it
  brings a third-party dependency (Concentus, BSD-3), which only an app that passes it to the recorder inherits.
- **Core.** `kmptoolkit-core` is not a capability at all: it holds the cross-module internal API
  (`@ToolkitInternalApi`, `StateMachineLock`). It publishes `jvm` only because
  `kmptoolkit-video-player`, `kmptoolkit-audio-player`, `kmptoolkit-location`, `kmptoolkit-files`, the `jvm` source set of
  `kmptoolkit-storage` and `kmptoolkit-storage-jna` do and depend on it — a Gradle module cannot depend on a
  module that lacks one of its own targets. Nothing in it is meant for a consumer to use on desktop or anywhere
  else, except `@ToolkitInheritanceApi`, the public opt-in marker a consumer references only to opt in to
  implementing `AudioPlayer`, `VideoPlayer` or `VideoControlsScope`.
- **Hijri.** `toHijriDate` is a pure date conversion a consumer calls from shared code; the JDK's
  `HijrahDate` is Umm al-Qura, so the JVM half is real.

In every case, omitting the target would not leave a capability unavailable on desktop; it would stop
the consumer's shared modules compiling for desktop at all, and push them into fragmenting exactly the
code these modules exist to keep whole. That is the bar for any further desktop target — *omitting it
would break a consumer's shared code* — and anything short of it stays Android + iOS.

### Notes for anyone adding a Compose module

Four things cost the first Compose module a build cycle each; they are recorded here so the next
one does not rediscover them:

- Robolectric Compose UI tests need `implementation(project.dependencies.platform(libs.androidx.compose.bom))`
  and `implementation(libs.androidx.compose.ui.test.manifest)` in `androidHostTest.dependencies`.
  Without the second, every UI test fails with an opaque *"Unable to resolve activity for Intent …
  ComponentActivity"*: the test host is launched through `ActivityScenario`, and the manifest
  the host tests run against must declare `ComponentActivity`. Under `com.android.library` (before
  3.0.0) this had to be a `debugImplementation` dependency, because a unit-test dependency was
  merged into the manifest too late; the Kotlin Multiplatform library plugin has no build types
  and merges a host-test dependency's manifest in time. Either way it is a test-only dependency
  and never reaches the published artifact.
- Those tests also need `@Config(sdk = [34])` (or the module-wide pin below). Robolectric 4.17
  ships SDK 36 and 37 images, but Compose UI tests fail on them with `NoSuchMethodException:
  android.hardware.input.InputManager.getInstance()`, and every SDK 36+ run additionally needs
  `--add-exports=java.base/jdk.internal.access=ALL-UNNAMED` on the test JVM. The default is
  `compileSdk` 37 (37.1 in the Compose modules), so an unpinned test lands on exactly that.
- Compose dependencies come from the version catalog (`libs.compose.runtime`, `libs.compose.ui`,
  `libs.compose.ui.test`, …), not from the Compose Gradle plugin's `compose.*` aliases, which are
  deprecated since Compose Multiplatform 1.10. The catalog's `compose.ui.test` also needs no
  `@file:OptIn(ExperimentalComposeLibrary::class)`, which the old `compose.uiTest` alias did.
  `compose.desktop.currentOs` is deprecated since 1.13 as well: the desktop `ui` artifact brings the
  native libraries of every desktop system, so no module names a per-system artifact.
- `androidx.compose.ui.test.runComposeUiTest` is deprecated in 1.11; import
  `androidx.compose.ui.test.v2.runComposeUiTest` instead — same signature.
- A module-wide `src/androidHostTest/resources/robolectric.properties` holding `sdk=35` is
  preferable to a per-class `@Config(sdk = [...])`: it also covers tests you would otherwise forget
  to annotate, such as the manifest assertion below.

## Asserting the no-permissions invariant

"No permission declared in a library manifest" is a rule the build should enforce, not one that
survives on review attention. Every Android-touching module carries a `LibraryManifestTest` that
reads the merged manifest through a real `PackageManager` and asserts what is in it.

One caveat, found the hard way in two modules: the merged **test** manifest is not the merged
library manifest. AndroidX's test runner contributes `android.permission.REORDER_TASKS`, which
reaches no consumer. `<pkg>.test.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` comes from `androidx.core`'s
manifest: it is in the set because of the test classpath or because the module itself depends on
`androidx.core`, and in the second case a consumer gets it too, as an app-private signature
permission. Subtract that named set and assert the remainder is empty — do not weaken the assertion
to a handful of named-absence checks, which would pass for any permission nobody thought to list.

### When a dependency merges permissions anyway

The invariant is that **KMPToolkit's own manifests declare nothing**. It cannot be that no
permission ever reaches a consumer, because a third-party dependency has its own manifest:
`kmptoolkit-biometric` depends on `androidx.biometric`, which merges `USE_BIOMETRIC` and
`USE_FINGERPRINT` into every consumer, and `androidx.core` behind it adds its app-private
`DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`; stripping them breaks what declares them.

Where that happens, the honest response is not to pretend otherwise:

1. Pin the **exact** set in the module's `LibraryManifestTest`, so a dependency upgrade that adds another
   permission fails the build rather than arriving silently in someone's app.
2. Document the set, and why it cannot be removed, in the module's `05-platform-notes.md`.

A consumer who reads "this library declares no permissions" and then finds some in their merged
manifest has been misled, however technically true the claim was.

## Android manifests

Library modules do not declare Android permissions in their own `AndroidManifest.xml`, even when
the feature they wrap needs one (`kmptoolkit-scheduler` and `SCHEDULE_EXACT_ALARM` is the clearest
example). A manifest-merged permission would appear in every consumer's app silently, which is not
a decision a library gets to make for its consumer — especially one that requires justification in
a Play Store listing. Each module's `docs/<module>/05-platform-notes.md` states exactly which
permission the consumer must declare, and documents the module's fallback behavior when that
permission is missing or denied.
