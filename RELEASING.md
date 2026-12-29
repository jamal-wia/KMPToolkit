# Releasing

This is the maintainer runbook for publishing a new `kmptoolkit-*` version to Maven Central. It is
not something the assistant runs on its own — publishing always requires the maintainer's explicit
go-ahead (see `.claude/CLAUDE.md` § Publishing).

## One-time setup (per machine)

Add to `~/.gradle/gradle.properties` (never to this repository):

```properties
mavenCentralUsername=<Central Portal token username>
mavenCentralPassword=<Central Portal token password>
signing.keyId=<last 8 chars of your GPG key id>
signing.password=<GPG key passphrase>
signing.secretKeyRingFile=<path to secring.gpg>
```

CI does not read this file — it uses the equivalent `ORG_GRADLE_PROJECT_*` environment secrets set
on the repository (see `.github/workflows/publish.yml`).

The build machine needs:

- **macOS with Xcode**, for the iOS targets, on Apple silicon. Kotlin/Native 2.5.0 supports Xcode 27.0,
  which is what CI selects; a release is built on the supported one.
- **JDK 21** for the Gradle daemon (`gradle/gradle-daemon-jvm.properties`); Gradle provisions it
  through the toolchain resolver if it is missing, as it does the JDK 25 that the
  `kmptoolkit-video-player-javafx` tests run on.

## Release steps

1. **Confirm `main` is green.** `./gradlew build checkKotlinAbi` and
   `./gradlew testAndroidHostTest iosSimulatorArm64Test` must both pass on the commit you intend to
   release (see `.claude/CLAUDE.md` § Verification). If the release changes
   `kmptoolkit-video-player-javafx`, also run its real-media soak on a Mac with a display, in the split
   commands of `docs/kmptoolkit-video-player-javafx/06-testing.md` (`jvmRealMediaTest`). The `ResumeAtWrapD2Boss1B6RealMediaTest` class does not fit one 10-minute command (about 12.6 minutes): run it per method with `--tests`.
   For such a release also run the tests of real video, which no other step runs (they are skipped unless asked for):
   `./gradlew :kmptoolkit-video-player-javafx:jvmTest -Pjavafx.required=true -Pkmptoolkit.test.realVideo=true --rerun`
   on a Mac with a display, split with `--tests` as `06-testing.md` shows. A run that skips them is not that pass.
   If the release changes `kmptoolkit-audio-player-javafx`, also run
   `./gradlew :kmptoolkit-audio-player-javafx:jvmRealMediaTest -Pjavafx.required=true` on a Mac with a display; if it changes
   `kmptoolkit-audio-player-vlcj`, run `./gradlew :kmptoolkit-audio-player-vlcj:jvmRealMediaTest -Pvlc.required=true` on a
   machine with a VLC 3.x matching the JVM's architecture. A tier
   whose tests are all skipped is not a pass (see each module's `06-testing.md`).
2. **Bump the version.** Edit `kmptoolkit.version` in `gradle.properties` — this is the single
   source of truth; every `kmptoolkit-*` module and the `kmptoolkit-bom` constraints read it.
   Follow semver: see `.claude/CLAUDE.md` § Public API and compatibility for what qualifies as
   patch/minor/major. Read every `api/` dump diff since the last release before choosing: **any
   added public symbol is at least a minor, never a patch** — and that includes a new entry in a
   sealed hierarchy or enum (a new `CommonPermission` or `PermissionStatus` case, say), which is
   binary-compatible but stops a consumer's exhaustive `when` from compiling.
3. **Update `CHANGELOG.md`.** Move the `[Unreleased]` entries under a new `## [x.y.z] - YYYY-MM-DD`
   heading. Also replace any `<date at release>` placeholder of an earlier release with its publication date:
   `grep -n "<date at release>" CHANGELOG.md` must print nothing.
4. **Update the root `README.md` install snippet** if the shown version string is pinned literally
   rather than left as a placeholder.
5. **Commit and push** the version bump on a task branch, per `.claude/CLAUDE.md` § Branches and commits.
   Do not tag or release from this commit yet — get it reviewed and merged to `main` first.
   Once the workflow file of that commit is on `main`, rehearse it: **Actions → Publish to Maven Central → Run
   workflow** (on `main`) runs every step of the next point except the publishing one, and cannot publish.
6. **Create a GitHub Release** against the merged commit on `main`, tagged `x.y.z` (no `v` prefix,
   matching `kmptoolkit.version`). This is a manual, human action — the assistant does not create
   GitHub releases (see `.claude/CLAUDE.md` § Publishing).
7. **The `publish.yml` workflow fires automatically** on the release. It runs on the `xcode-27` runner image with
   Xcode 27.0: `checkKotlinAbi`, then the link check of the Swift shim of `kmptoolkit-scheduler-ringing`
   (a device test binary is linked, AlarmKit, AppIntents and ActivityKit must be weak in it, and the module's
   iOS simulator tests run), then `publishAndReleaseToMavenCentral` for every module. A failure before the last
   step publishes nothing. It does not run the rest of the tests: step 1 is the only full test gate, so do not
   skip it.
8. **Monitor the deployment** in the [Central Portal](https://central.sonatype.com/publishing) —
   `automaticRelease = true` means a successful build publishes without a manual "release" click,
   but validation failures (missing POM fields, unsigned artifacts) still show up there first.
9. **Verify the release resolves** from a clean project:
   ```kotlin
   dependencies {
       implementation(platform("io.github.jamal-wia:kmptoolkit-bom:x.y.z"))
       implementation("io.github.jamal-wia:kmptoolkit-logging")
   }
   ```
   and with the sample app against Maven Central (`.claude/CLAUDE.md` § Verification):
   `./gradlew :sample:assembleDebug -PusePublishedArtifacts`, and on a Mac, for iOS:
   `./gradlew :sample:broadcast:linkDebugFrameworkIosArm64 :sample:shared:linkDebugFrameworkIosArm64 -PusePublishedArtifacts`.
   The iOS link is the only check that the cinterop klibs of `kmptoolkit-core` and their linker options
   reach a consumer (they need `kotlin.mpp.enableCInteropCommonization=true`, set in `gradle.properties`).
   Both frameworks are static, and a static framework links even when a Swift library is missing, so also build the
   `AudioLab` host app against the published artifacts, which does a real app link and covers
   `kmptoolkit-scheduler-ringing`. Run it from a terminal (the Xcode window does not get the variable):
   `ORG_GRADLE_PROJECT_usePublishedArtifacts=true xcodebuild -project sample/ios-host/AudioLab.xcodeproj -scheme AudioLab -sdk iphonesimulator -destination "generic/platform=iOS Simulator" build`.
   An app whose own Kotlin sources were
   not compiled still assembles, so confirm the sample's classes are in the APK —
   `unzip -p sample/build/outputs/apk/debug/sample-debug.apk 'classes*.dex' | grep -a -c sample/MainActivity`
   must print a number above zero.

## Storage checks (a release that touches `kmptoolkit-storage`, `kmptoolkit-storage-jna` or `kmptoolkit-files`)

The secure stores call the operating system, and no unit test can see what a real keychain, a real Keystore or a real
Secret Service answers. These checks are manual, each is run on the release branch, and the result (what ran, on which
OS and JDK or Xcode version, and what was observed) goes into the release notes. A skipped check is not a passed
check: read the skip count of every run.

1. **Fast gates that always run.** `./gradlew :kmptoolkit-storage:checkKotlinAbi :kmptoolkit-storage-testing:checkKotlinAbi
   :kmptoolkit-storage-jna:checkKotlinAbi :kmptoolkit-files:checkKotlinAbi`, then the docs-sample checks of
   `docs/kmptoolkit-storage/06-testing.md` ("Docs samples"): `:docs-samples:compileKotlinJvm`, and the classes
   `DocsSamplesDesktopRunTest`, `DocsSamplesDriftTest` (`:kmptoolkit-storage:jvmTest`), `DocsSamplesTestingTest`
   (`:kmptoolkit-storage-testing:jvmTest`) and `AndroidDocsSamplesRound11Test` (`:kmptoolkit-storage:testAndroidHostTest`).
   The fake-library tests of `src/jvmFfmTest` (task `:kmptoolkit-storage:jvmTestFfm`) now run under `check` too; their real-store classes skip unless `-Pkmptoolkit.secretstore` selects them, so the skips in that
   task are expected, and step 2 is what closes them.
2. **Real key stores of the desktop FFM binding, one run per operating system the release supports.** The suites do
   nothing unless asked, and with `required=true` a skip is a failure, so a broken key store cannot pass as green. Preparation
   per OS (an unlocked login keychain on macOS, the logged-on user's interactive session on Windows, a session bus and an
   unlocked default collection on Linux) is in `docs/kmptoolkit-storage/06-testing.md` ("Real-store suites"):

   ```bash
   ./gradlew :kmptoolkit-storage:jvmTestFfm --tests '*FfmMacKeychainRealStoreTest' -Pkmptoolkit.secretstore=macos -Pkmptoolkit.secretstore.required=true
   ./gradlew :kmptoolkit-storage:jvmTestFfm --tests '*FfmDpapiRealStoreTest' -Pkmptoolkit.secretstore=windows -Pkmptoolkit.secretstore.required=true
   ./gradlew :kmptoolkit-storage:jvmTestFfm --tests '*FfmSecretServiceRealStoreTest' -Pkmptoolkit.secretstore=linux -Pkmptoolkit.secretstore.required=true
   ```

   On a Linux machine whose libsecret is older than 0.19, also run `--tests '*FfmSecretServiceOldLibsecretRealStoreTest'`
   with `-Pkmptoolkit.secretstore=linux -Pkmptoolkit.secretstore.required=true -Pkmptoolkit.secretstore.oldLibsecret=true`:
   every call must answer the missing-symbol status, which the store reports as `Unsupported(NO_KEY_STORE)`.
3. **The same on JDK 21 through the JNA bridge.** `./gradlew :kmptoolkit-storage-jna:jvmTest --tests '*RealKeychainSuiteTest'`
   (macOS), `'*RealDpapiSuiteTest'` (Windows) or `'*RealSecretServiceSuiteTest'` (Linux), each with the matching
   `-Pkmptoolkit.secretstore=` and `-Pkmptoolkit.secretstore.required=true`. On Linux run the three environments with
   `-Pkmptoolkit.secretstore.scenario=unlocked`, `nobus` and `noservice`.
4. **Windows lock file and DACL.** The one test class that needs a Windows host and a real NTFS or ReFS volume:

   ```bash
   ./gradlew :kmptoolkit-storage:jvmTest --tests '*CrossProcessLockWindowsAclRound5Test' --tests '*CrossProcessLockRound5Test' --tests '*CrossProcessLockTest' --tests '*CrossProcessLockBreakerR3Test'
   ```

   Expected: `CrossProcessLockWindowsAclRound5Test` runs 2 tests and skips 0 (a skip means the default file system had no
   `acl` view or had a `posix` one, that is, the host was not Windows) and both pass; `CrossProcessLockRound5Test` runs 5
   of its 6 tests (the POSIX one is skipped on Windows). If the first Windows test fails, read the DACL line of the
   log: the expected entries are the token user (`DOMAIN\name`) and SYSTEM, both allow, nothing else. Also run the
   Windows classes of `kmptoolkit-files` (`./gradlew :kmptoolkit-files:jvmTest --tests '*OwnerOnlyWindows*'`) and read their skip reasons.
5. **Packaging smoke, once per binding, on a Mac, from the release branch.** `smoke-storage-desktop` is a non-published
   host app (not in the BOM) that packages a Compose Desktop release distribution with ProGuard (obfuscation on) and runs
   one plain and one secure storage round trip from the packaged app:

   ```bash
   ./gradlew :smoke-storage-desktop:smokeFfm    # JDK 25 packaging, the FFM binding, --enable-native-access=ALL-UNNAMED
   ./gradlew :smoke-storage-desktop:smokeJna    # JDK 21 packaging plus kmptoolkit-storage-jna
   ```

   Each task first runs the module's own checks (the verdict rules, the key-item cleanup and the shutdown cleanup against a
   fake key store, a child JVM that is sent real signals, and a comparison with the library's own identity derivation; Gradle
   may serve this task from its build cache), then runs the packaged app. On success the task prints a
   `---- smoke <variant> ----` block that ends in the verdict:

   - `SMOKE-RESULT: PASS`: both round trips passed through the real native binding, and the app removed the key item it
     created.
   - `SMOKE-RESULT: PASS-WITH-SKIP (...)`: the secure round trip did **not** run, which is not a pass of the secure path. It
     was skipped (`SKIPPED (no key store)`) because the probe found no key store that can serve this session, for example a
     locked keychain or collection while dialogs are off, or a session without one; or it was `NOT RUN` because of
     `-Psmoke.probeOnly=true`, or because the probe found a key store whose item the smoke cannot remove afterwards (today a
     Linux Secret Service). Run again in a logged-in session on a supported system, or pass
     `-Pkmptoolkit.secretstore.required=true` to make a skip and a `NOT RUN` a failure. `required` together with
     `-Psmoke.probeOnly=true` is refused: a probe-only run never runs the secure round trip.

   On failure the task fails and prints no block: the verdict (`SMOKE-RESULT: FAIL ...`) and any `ALSO FAILED` lines are in
   the output of `:smoke-storage-desktop:<variant>:runReleaseDistributable`, just above the failure. The class name inside a
   FAIL verdict is obfuscated (for example `...smoke.storage.J`): read the message, not the class. A failure is a missing keep
   rule (the message names the binding class that could not be loaded), a missing native-access flag, a native call that hangs
   or errors, a packaging error, a run that was stopped from outside, or a cleanup that did not finish. A probe that answers
   `Unavailable` **with** a cause (such as the native-call time limit) is a failure, never a skip; `Unavailable` without a
   cause (a locked key store) and `Unsupported` with the reason no key store or no user session are the skips. Lines that
   contain `ALSO FAILED while cleaning up` report a cleanup that failed. After a failed run they come with the run's own
   reason, which they never replace. After a run that otherwise passed, only the temporary directory can fail this way, and
   the verdict itself then becomes `SMOKE-RESULT: FAIL the temporary directory ... could not be deleted`. Either way the run
   may have left something behind. A stopped run's shutdown hook reports
   its own failures as lines that start with `shutdown cleanup: ALSO FAILED`; they mean the same (a key item or the temporary
   directory may be left). Fix a keep rule in the library's `META-INF/proguard/*.pro`, never in the smoke build. The library
   rules the smoke feeds ProGuard are exactly the `META-INF/proguard/*.pro` files of the runtime jars, because ProGuard
   (unlike R8) does not read them itself; a desktop app that shrinks with ProGuard must feed them the same way or copy them.
   The Compose plugin's own default rules are added by the plugin and are not the smoke's.

   **What a secure run leaves behind.** The app uses a store name that is new on every run (label "KMPToolkit packaging
   smoke (safe to delete)"), and the library's `clear()` keeps the key by contract, so the app removes its own key item
   through the binding seam and confirms it is gone; if it cannot, the run fails and says so. After every macOS run that is
   not probe-only, passed or failed, the task `verifySmokeLeftNoKeychainItem` asks the login keychain for an item with that
   label (`security find-generic-password -l "<label>"`) and fails the build if one is left; remove it with
   `security delete-generic-password -l "<label>"` (each call deletes ONE item: repeat until it says the item could not be
   found). With both tasks in one invocation the check runs once, after both runs. It does not run after a cancelled build or
   with `-x ...:runReleaseDistributable` (the smoke tasks then refuse a verdict file older than the build). Never exclude a task of the smoke with `-x`: excluding a
   packaging task (`-x ...:createReleaseDistributable`, `-x ...:proguardReleaseJars`) runs the previous image, and its verdict
   then looks fresh.

   **A run stopped from outside** (a Gradle cancel, `timeout` or `kill`: the app receives SIGTERM) stops before its next
   store call and cleans up in a JVM shutdown hook. The hook waits at most 10 s for the run to finish (its own cleanup, the
   verdict and the result file) and removes the key item itself only if the run does not come back (it deletes the temporary
   directory in every case). The run then ends with exit code 143, so the task fails whatever verdict line it printed. The
   line is usually `SMOKE-RESULT: FAIL ... stopped from outside`, but a signal that arrives after the run's last step leaves
   the verdict the run had already reached (even PASS or PASS-WITH-SKIP). This is best effort: a store call that stays wedged longer than the
   wait can still leave the item or the directory, and so can a signal in the instant between the creation of the temporary
   directory and the installation of the hook. A run that is hard-killed (SIGKILL, `kill -9`, an out-of-memory kill, a crash of
   the JVM) cannot clean up: it may leave ONE key item with the label above and one `kmptoolkit-smoke-*` directory under the
   app's temporary directory (not reported; it holds no key). A cancelled build runs no check afterwards, so the NEXT macOS run
   that is not probe-only reports a leftover item, and that run then fails although its own app run was fine: remove the item
   as above and run again.

   **Optional negative controls of the smoke itself** (`smoke-storage-desktop/breaker-r1` to `breaker-r4`; macOS, none is part of
   the release check, each needs the image or the Gradle run named in its own header). They are the reviewers' attacks on the
   smoke and its keep rules, kept so a change to the smoke can be re-checked (the `.init.gradle.kts` files are passed to Gradle
   with `-I`):
   - `breaker-r1/drop-jna-rules.init.gradle.kts`: feeds ProGuard every consumer rule file except `kmptoolkit-storage-jna.pro`;
     proves the JNA smoke fails (exit not 0, no PASS line) when the artifact ships no rules.
   - `breaker-r1/drop-jna-library-keep.init.gradle.kts`: drops only the rule that keeps the JNA `Library` interfaces; proves
     that one missing rule fails the JNA smoke.
   - `breaker-r1/jna-native-unloadable.sh`: runs the built JNA image with JNA's native library made unloadable; proves a
     broken binding exits 1 with `NATIVE_ACCESS_UNAVAILABLE` and never reads as a skip.
   - `breaker-r2/finalize-on-run-failure.init.gradle.kts`: attaches `verifySmokeLeftNoKeychainItem` to the packaged run itself;
     the build now wires it that way, so it proves the keychain check also runs when the app fails before any key-store call
     (use it with `-Psmoke.control.noNativeAccessFlag=true`).
   - `breaker-r3/finalizer-order.init.gradle.kts`: prints when each packaged run and the keychain check start and end; shows
     that with both smoke tasks in one invocation the check starts after both runs.
   - `breaker-r3/sigterm-packaged-app.sh`: sends SIGTERM to the real packaged launcher in a probe-only run; proves a stopped
     run (exit 143) leaves no `kmptoolkit-smoke-*` directory.
   - `breaker-r4/sigterm-verdicts.sh`: the same attack with an optional second signal; records the verdict line, the exit code, the
     shutdown-hook lines and the leftovers of every trial.

   **Options.** `-Psmoke.probeOnly=true` (probe only, touches no key), `-Psmoke.javaHome25=<dir>` (used by `smokeFfm`) and
   `-Psmoke.javaHome21=<dir>` (used by `smokeJna`): a full JDK with jmods and jpackage whose `release` file says that
   version; any other JDK is refused. A Homebrew JDK needs no extra step: the smoke switches off the Compose plugin's Homebrew
   refusal for itself. Two negative controls must fail: `-Psmoke.control.noLibraryRules=true` (either variant) and
   `-Psmoke.control.noNativeAccessFlag=true` (`smokeFfm` only; the JNA variant never passes the flag).

   **The oldest FFM runtime.** The FFM sources are compiled against the JDK 22 API on every build; the packaging smoke
   packages with JDK 25 only (`verifyPackagingJdk` refuses another JDK for `smokeFfm`), so a run on JDK 22 itself is not part
   of this check.

   **What the Mac smoke proves and what it does not.** It exercises only the macOS path. It shows that the library's shipped
   rules are sufficient for loading the binding and for the macOS key-store calls in a shrunk, renamed image. Two rules have
   no proof here, and the Mac smoke would stay green without either: the `FfmSecretService$BackendWait` keep (Linux, found by
   name through `MethodHandles`) and `-keepattributes Exceptions` (Windows, the `GetLastError` capture). To cover
   those two, run the smoke on a Linux and on a Windows host.

   Signing and notarisation are not covered. With an Apple Developer ID, additionally build a signed and notarised
   app of a plain-store-only host and record the result in the release notes; a notarised app that adds
   `kmptoolkit-storage-jna` must sign the nested `libjnidispatch` as well.
6. **macOS key-store behaviour that only a real keychain can show.** The three points listed at the end of the
   desktop section of `docs/kmptoolkit-storage/05-platform-notes.md` ("Real keychain behaviour (macOS)"): whether
   `kSecUseAuthenticationUIFail` applies to `SecItemAdd` and `SecItemDelete` on the file keychain, whether a locked keychain
   and an item of another code identity both answer -25308 (never -25300), and whether deleting the previous unsigned build's
   item prompts. Observe them with `allowUserInteraction = false` and then `true` on a locked and an unlocked login
   keychain, and write the result into that paragraph.
7. **iOS Keychain harness (before releasing a change to the iOS secure store).** Enrol Face ID in the simulator first
   (Features > Face ID > Enrolled), so that `ensure-key-user-presence` is counted as a pass. Build and run
   `storage-ios-harness/ios-host` on an iPhone simulator
   (`xcodebuild -project storage-ios-harness/ios-host/StorageHarness.xcodeproj -scheme StorageHarness -sdk iphonesimulator build`,
   then install and run the app, or run the `StorageHarness` scheme in Xcode), and launch it once with the launch argument
   `--run-automatic`:

   ```bash
   xcrun simctl launch --console booted io.github.jamal-wia.kmptoolkit.storageharness --run-automatic
   ```

   Keep the log. Every case line must end `PASS`, and the last line must read `notPassed=0` and `skipped=0`
   (`HARNESS DONE cases=<n> passed=<p> skipped=<s> notPassed=<k>`). A `SKIPPED` line names the missing precondition, and
   `FAIL (timed out)` means a case hung for 120 s and counts as not passed. The automatic cases are `duplicate-retry`,
   `put-remove-race`, `clear-across-group`, `null-group-clear`, `synchronizable-clear`, `accessibility-on-update`,
   `missing-entitlement`, `ensure-key-changes-nothing` and `ensure-key-user-presence`; a `FAIL` of the last shows the real status
   of `ensureKey` on a user-presence store. Then run the manual rows. For `up-user-presence`, `up-biometry-any` and
   `up-biometry-current-set`, run once with Matching Face, once with Non-matching Face and once cancelling the sheet: the `get`
   must show the sheet every time, a cancel must read `AccessDenied(-128)`, a failed authentication `AccessDenied(-25293)`, and
   `ensureKey` and `clear` must never show a sheet. For `bcs-store` / `bcs-read`, switch Enrolled off and on between the two steps
   and copy the observed status into `docs/kmptoolkit-storage/05-platform-notes.md`; the same for `passcode-store` /
   `passcode-read`. If `null-group-clear` reports that the wide delete does not reach the shared group, the default-group probe
   of `clear()` rests on a wrong assumption on that iOS version: record it and raise it before releasing. The host app's own
   `README` documents the verdicts and the cases table.
8. **Android emulator checklist (the paths no host test can force).** Use an emulator or device per API level named in
   each row, with `AndroidSecureStorageOptions` as stated, and record the exact exception class, message and cause chain
   where a row says so; a difference from the expectation means a recognition constant in the library is wrong on that API
   level.
   - Lock-screen change with a DEFAULT store (no `userAuthentication`, no `unlockedDeviceRequired`; API 28, 30 and 34 or
     newer): `put` a value, then add a lock screen, change it and remove it, cold-starting between the steps and reading the
     value each time. Record whether any step makes it `Undecryptable`. If none does, no document may name a lock-screen
     change as the cause of a lost value for a default store; if one does, the sites that today name only a store opened with
     `userAuthentication` (`02-getting-started.md`, `03-guide.md`, `05-platform-notes.md`, the `StorageError` and
     `AndroidSecureStorageOptions` KDoc) need the cause added.
   - Lock-screen removal, with a store opened with `AndroidUserAuthentication(...)` (API 30 and API 34 or newer): `ensureKey()`
     and one `put`, remove the lock screen (Settings, Security: None), force-stop, cold start, call `ensureKey()`. Expected
     `Success`, the old value `Undecryptable`, a new `put` and `get` work. Record what `KeyStore.getKey` throws at that
     lookup: expected `UnrecoverableKeyException("User changed or deleted their auth credentials")` with no cause, or `null` on
     API 31 or newer if the keystore already deleted the key.
   - The same without the force-stop: in the same process the store must answer `Unavailable`; after the next cold start it recovers
     as above. Record the exception at first use (`Cipher.init`): expected `KeyPermanentlyInvalidatedException`.
   - Locked device with `unlockedDeviceRequired = true`, on API 28 to 30, on API 31 or 32, and on API 33 or newer: store a value, lock the
     device, then in the live process (key cached) and after a cold start while locked call `get`, `put` and `ensureKey()`.
     Expected `Unavailable` each time, one key lookup, the old value readable after unlock. Record the class, message and cause
     chain of the `Cipher.init` failure (API 31 or newer: `InvalidKeyException("Keystore operation failed")` around a
     `KeyStoreException` with code -72; API 28 to 30: `UserNotAuthenticatedException`); on API 33 or newer also
     `requiresUserAuthentication()` of the cause.
   - Biometric enrolment with the default key (`allowDeviceCredential = true`): enrol or delete a fingerprint, cold start,
     `ensureKey()`: no invalidation, old values readable. With a biometric-only key (`allowDeviceCredential = false`, API 30 or newer): on a device
     with no enrolled biometric `ensureKey()` must answer `Unavailable` and generate nothing, and succeed after an enrolment;
     enrolling another fingerprint then takes the invalidation path of the lock-screen removal row (the
     `AndroidUserAuthentication` row above).
   - `getKey` through the real `AndroidKeyStore` provider answers the key for an alias that exists and `null`, without an
     exception, for one that does not (API 31 or newer); and an alias `<name>.kmptoolkit.securestorage.key` holding an EC key that
     is not a secret key must make the store answer `Unavailable` and leave the entry alone.
   - An API 24 to 30 device on which the keystore daemon can be killed at the lookup: record whether a new key is
     generated (a documented residual, not forceable on an emulator).

## Systembars device check (a release that touches `kmptoolkit-systembars`'s `AutoSystemBarsIconStyle`)

A skipped row is not a passed row.

The host tests prove the plumbing through Robolectric's `ShadowPixelCopy` and fakes. They cannot show what a real `WebView`
does when it is, or is not, replayed offscreen, so these rows are manual. Run them on the release branch with `:sample`
installed (`./gradlew :sample:installDebug`), and record the device, the API level and the observations of every row in the
release notes.

1. **Emulators: API 24, an API 26-28 image and an API 34 or newer image.** Open "WebView probe screen" from the sample's main
   screen. The screen is a full-screen `WebView` under `AutoSystemBarsIconStyle`; three buttons sit over it: "Theme"
   (flips the light and dark sections and calls `triggerRecalculation()`), "Secure" (`FLAG_SECURE` on the window) and
   "Photo" (replaces the `WebView` with a bundled picture drawn by Compose).
2. **No blank frames, header drawn.** Run `for i in $(seq 1 120); do adb exec-out screencap -p > shot_$i.png; done`. Every
   shot shows the page (text and the sticky header band, which carries a `backdrop-filter`), none is an empty white frame,
   and the header band is blurred. Expected: 120/120 on API 26 and newer. On API 24 the probe skips sampling on this screen
   while the `WebView` is attached, so the page is intact too.
3. **Idle.** Run `adb shell dumpsys gfxinfo io.github.jamal_wia.kmptoolkit.sample reset`, leave the screen untouched for 5 s,
   then run `adb shell dumpsys gfxinfo io.github.jamal_wia.kmptoolkit.sample`. Expected: "Total frames rendered" is 0
   (plus or minus 1). Before the fix it was about 16.
4. **Icons follow content.** Scroll a light section under both bars (dark icons on both), then a dark section (light icons),
   then press "Theme", which flips the sections and calls `triggerRecalculation()`. Both bars flip within about 2 frames;
   record the observed latency. If it is consistently more than 2 frames, add one more `withFrameMillis` on the trigger path
   only (the trigger collector in `AutoSystemBarsIconStyle.kt`) before release. On API 24 the probe does not sample this screen: expect the
   status-bar icons to stay dark (the base configuration) and not to follow. API 24 cannot draw dark navigation-bar
   icons, so read the navigation style from `ProbeCheck` (it stays `DarkIcons`), and check that row 7 shows the same API 24
   emulator sampling once the `WebView` is gone.
5. **`FLAG_SECURE`.** Press "Secure" (the window now carries `FLAG_SECURE`; screenshots of it come out black, so skip row 2
   here) and repeat row 4 by eye. Record whether the icons still follow. If sampling stops, note it in
   `docs/kmptoolkit-systembars/05-platform-notes.md` under "When reads fail".
6. **Transient failures and cost.** Run `adb logcat -s ProbeCheck` while rows 2 to 5 run. The screen logs every
   `onSampled` attempt as `attempt=<n> durationNanos=<n> status=<style> navigation=<style>`: its attempt number, its
   duration and the controller's current icon styles (the public API does not say whether a read succeeded, and the screen
   shows no per-sample state of its own, so that it cannot disturb the idle row). A release after three consecutive skipped
   samples shows as the logged styles falling back to the base configuration (dark icons on both bars) while the content under
   the bars did not change. If that is seen on a healthy device, revisit `FAILED_READS_BEFORE_RELEASE` before release. Record
   the typical and the worst sample duration per API level; this is where the cost of the window copy gets measured.
7. **Luma agreement.** Compare with the layer path inside the same build: press "Photo" (the `WebView` leaves the composition
   and a picture with a bright sky under the status bar and a dark landscape under the navigation bar is drawn by Compose) on
   the API 24 emulator, where the layer reader runs, and on the API 26 or newer image. Expected: the same decision for both
   bars on both (dark icons on the status bar, light icons on the navigation bar; API 24 cannot draw the navigation bar's
   icon style, so read that bar's decision from `ProbeCheck` there). Thin mixed content may differ, because the
   rows are picked differently. On API 24, confirm in `ProbeCheck` that samples are read here (the navigation style changes to
   light within a few ticks of pressing "Photo"), which also shows that the guard stops skipping once the `WebView` is
   detached.

## Device checks (audio capture)

A release that touches `kmptoolkit-audio-recorder`, the live player of `kmptoolkit-audio-player`, or the audio session,
engine or desktop audio host of `kmptoolkit-core`.

These rows are run by hand on real microphones, speakers, headsets and system audio services. Nothing is published
with a row that was not run: each row ends as PASS, FAIL or N/A (with the reason, for example no such hardware) with
the device, the OS build and what was observed. A FAIL changes code or documentation before publishing. The results go
into the release notes, and a behaviour that differs from the documented one into
`docs/kmptoolkit-audio-recorder/05-platform-notes.md`. These rows are measurements, never test verdicts.

### The Audio Lab

| Platform | How to start it |
|---|---|
| Android | `./gradlew :sample:installDebug`, then "Audio Lab" on the sample's main screen. |
| iOS | Open `sample/ios-host/AudioLab.xcodeproj` and run `AudioLab` on a device; signing and the App Group are in `sample/ios-host/README.md`. The simulator has no broadcast picker and no Bluetooth. |
| Desktop | `./gradlew :sample:shared:run` (JDK 25). Add `-Paudiolab.jdk=21` to run as a JDK 21 app does, on Java Sound (rows M1, W1, L1). On macOS rows M1c, M2, M2a, M3, M3a, M3b, M4, M7 and M11 need `./gradlew :sample:shared:runDistributable`, the packaged app: under `run`, macOS asks for the permissions as the terminal or IDE. The checklist and exports go to `~/AudioLab`; each recording's path is shown under "Result and files" ("Open"). Details in `sample/README.md`. |

The screen's sections are used by name below. "Request" holds the format, sources, input, processing, outputs and
policies; press "Permission", "Prepare", "Start" and "Stop" under "Recording". "Log" shows every event with its
position. In "Checklist", fill "Device and OS build", mark each row and press "Export results". The panel lists the same
row ids as the tables below (a desktop test keeps them equal). "Playback policy" is under "Request"; "No policy" is the
default and the other rows expect it. "Live player audio focus" is under "Players".

### Android

Run on API 29-30 and on a current device from two vendors (A19 also on API 24-25).

| Row | Do | Expect |
|---|---|---|
| A1 | 16 kHz, 1 channel, INT16, "Live stream" and WAV. Record 10 minutes, stop, "Compare stream with WAV". | SAME VALUES; no `AudioLost`. |
| A2 | 48 kHz, 2 channels, FLOAT32, FLAC, AAC and Opus. Record, stop, "Open" each file. | Every file plays in a system player with the right pitch and both channels. |
| A3 | Record a few seconds at 8000, 11025, 22050, 44100 and 48000. | Each records, or is refused with a typed error; with "Library resampler" on, a refused rate records. |
| A4 | Start a recording in another app first, then one here; repeat with the other app starting second. | `MicrophoneBusy` or `InputSilenced`, never a silent file reported as good. |
| A5 | (Also on an Android 9 or older phone, if there is one.) Call the phone from another one during a recording, once with "Continue after interruption" off and once on. | Off: `Interrupted` with a finished file. On: it goes on after the call and `AudioLost` names the gap; nothing of the call is in the file. |
| A5a | Start "Tone into live player", then take a call. | The player pauses, `Interrupted` is logged, nothing resumes by itself. |
| A6 | "Foreground service (mic)", "Pause keeps input", record with the screen off for 30 minutes. | No gap. |
| A7 | "Start in 5 s" and send the app to the background without the service. | `StartRefused` or `InputSilenced`. |
| A8 | Plug and unplug a wired and a USB headset during a recording, then again with "Stop on device loss". | Off: the input changes and recording goes on. On: `Interrupted(InputDeviceLost)`. |
| A9 | Toggle noise suppression, echo cancel, gain control, voice isolation, one by one. | "Support report" and the applied read-back match what you hear; unsupported ones are refused. |
| A10 | Live player usage `VoiceCommunication`, "Loop the stream", recording with echo cancel. No headset. | The echo is audibly removed from the file. The reply comes out of the earpiece (with "No policy"; A21 is the loudspeaker). Five replies in a row while recording: no gap or pop in the WAV between replies. |
| A11 | A classic Bluetooth headset (API 30 or older) and a headset on API 31+, with "Bluetooth headset", then "Built-in mic, BT output" while music plays. Once, switch the headset off right before "Prepare". | The headset microphone records; with the built-in mic the music stays in stereo quality. A word said right after Start is in the WAV. After a 20 second pause without "Pause keeps input" the input is still the headset. Switched off: `InputUnavailable` after about 4 seconds. |
| A11a | Stop, release the players and leave the app after A10, A11 or A21; then take a call and play music. | No communication mode or device is left behind: normal volume keys and routing. |
| A12 | Load the device (screen recording plus a heavy app) during a long recording. Then 10 minutes with no added load. | Every loss is an `AudioLost` with a position; chunk capture times advance with the audio. Record whether overruns are ever told. Unloaded: no `AudioLost` at all. |
| A13 | "Monitoring" with wired headphones: clap at the microphone, record the headphone output with another device; then unplug, and try without headphones. | Note the offset as the latency; wired headphones at most 200 ms. Without headphones it is refused or reported as stopped. |
| A14 | "Loop the stream" for 5 minutes. | Note the number of underruns in the log. |
| A15 | "Open in a separate process (A15)", record there and rotate the device. | Recording goes on. Both processes save into one checklist; press "Export results" in either after a save. |
| A16 | "Allow screen capture", sources "Device audio", then "Both, separate" and "Both, mixed", with a media app and a voice-call app. | Media is captured, the call app stays silent, separate tracks stay aligned over a silent stretch. |
| A16a | Stop the screen capture from the system notification while recording device audio. | `ProjectionStopped`; files are finished. |
| A17 | Pause 30 seconds and resume with "Pause keeps input" off, then on. | The microphone indicator goes off only with it off; the pause is not in the file. |
| A18 | "Start on sound" with "Pre-roll, s" 2 in a quiet room, then speak. Tune "Trigger, dBFS". | The recording waits, speech starts it, the 2 seconds before are kept. |
| A19 | WAV with "Split every, s" 10, then "Split at, KB" 500; on an API 24-25 device or image too. | Each part has a correct header, plays, and the parts join without a gap or a repeat. |
| A20 | On a fresh install press "Permission", deny, then "Prepare". | `PermissionDenied`; no crash, no indicator. |
| A21 | Record with echo cancel and "Playback policy" `LOUDSPEAKER` (other apps `STOP`), play replies with a `VoiceCommunication` live player, also while paused; repeat with `EARPIECE`, with a wired headset, and with classic Bluetooth earbuds (built-in microphone). Include an Android 11 or older phone. | Loudspeaker or earpiece as asked, also during the pause; a wired headset wins; classic earbuds play the reply in call quality (note which microphone and output are used). `output` and `OutputChanged` match what is heard. After Stop, speakerphone and Bluetooth are as before. |
| A22 | Music playing in another app, a recording with "Playback policy" `LOUDSPEAKER` and other apps `STOP`, then `DUCK`, then `MIX`. | Music stops, is lowered, goes on unchanged. The suite's own live player is never paused by it. |
| A23 | Each "Live player audio focus" value, then "Tone into live player", while music plays; take a call with `MIX`. | Other audio does what the value says; with `MIX` no `Interrupted` is reported. |
| A24 | API 30+: "Privacy-sensitive", then start a recorder in another app; API 31+: "Attribution tag" `audioLab` (declared by the sample), then an undeclared one. | The other app gets no sound; the privacy dashboard names the tag; the undeclared tag is refused (`UnsupportedCaptureOption(ATTRIBUTION)`). |
| A25 | Open "Input devices" with a wired, USB and Bluetooth headset connected. | Only microphones; built-in ones are told apart by position (API 28+); each headset is listed once. |

| A26 | "Connected headset": record, plug and unplug a wired headset, then a USB one, mid-recording. Watch the "Input:" line. | The line follows each change; the recording never stops, one WAV with the same format; `AudioLost` at most for the switch. |
| A27 | "Connected headset": switch a Bluetooth headset on and off mid-recording; once have it on before "Prepare". Include an API 30 or older phone. | The phone records until the headset's microphone is up, then it takes over; switched off, the phone records again. No error. After Stop, routing is normal. |
| A28 | "Connected headset": wired and Bluetooth together, remove each in turn; repeat with priority "Bluetooth, wired, USB" and "no Bluetooth". | The first connected kind of the chosen priority records; without Bluetooth in the list the headset stays as it was. |
| A29 | "Connected headset": pause, change headsets, resume; once without "Pause keeps input". | The new headset records after the resume. After release, calls and music sound normal. |
| A30 | "Connected headset" with "stay with the one in use": record on one headset, connect a preferred one; then remove the first. With a dual-mode LE headset, note what the input line shows. | The input does not move until the headset in use leaves. |
| A31 | "Connected headset": a slow Bluetooth headset (switch it on just before "Start", so that its link takes over 4 s). | The phone records; the headset takes over after a retry (about 10 or 30 s); no flapping of other apps' sound. |
| A32 | "Android Bluetooth: no call mode" with "Bluetooth headset" and "Connected headset", while music plays, on several makers and API 30, 31, 34. | Note whether the headset really records and where the music goes; where it does not come up, the usual fallback or refusal. |
| A33 | "Input signal" `STANDARD` against `AUTO` and against a 7.0 build, same speech. | `STANDARD` sounds and levels like 7.0; `ActualInput.signal` is `STANDARD`. |
| A34 | "Silence grace" 5000, no "Continue after interruption": invoke the voice assistant for 2 s, then keep another recorder on for over 5 s. | The short silencing does not end the recording; the long one does. |
| A35 | Connect a headset during a recording while the screen animates (scroll the lab). | No visible freeze of the screen. |

### iOS

Run on the oldest supported and the current iOS.

| Row | Do | Expect |
|---|---|---|
| I1 | Record a 1 kHz tone from another device for 10 minutes; then "Cancel x20" and record again. | No gap, 1 kHz within 1 %, the app records after the cancels. |
| I2 | Plug a wired headset during a recording. | `InputChanged`, no gap longer than one chunk. |
| I3 | Unplug it. | `InputChanged` to the built-in microphone, recording goes on. |
| I4 | Plug and unplug a USB-C microphone of another rate 20 times. | Each restart under 2 s, the gap reported, no crash. |
| I4a | With a stereo USB input, record 2 channels. | Two different channels; `deviceChannelCount` says 2. |
| I4b | With an interface of 4 or more channels, record 2 channels (N/A without one). | It records; `deviceChannelCount` says what the device has. |
| I5 | Connect AirPods; record with "System default", then "Bluetooth headset". | Built-in microphone, then AirPods. |
| I6 | Take a full-screen call during a recording; record again after it. | `Interrupted`, microphone indicator off, the new recording works. |
| I6a | With "Continue after interruption": record "This app (tap)" while "Play last WAV" plays, take a call. | `Interrupted`; after the call capture and app audio resume, no `Died`. |
| I7 | Decline a banner-style call. | Note whether an interruption fires. |
| I8 | Invoke Siri with the side button. | `Interrupted`. |
| I9 | Settings, Developer, "Reset Media Services" while recording. | `EngineDied`; the next recording works. |
| I10 | Remove `audio` from `UIBackgroundModes` in the lab's `Info.plist` and background the app for 30 s; then restore it. | `Interrupted(wasSuspended)`; with the mode it goes on. |
| I11 | "Log audio notifications (I11)", then call during a recording. | Note the objects and order logged. |
| I12 | Without a headset: record, then "Play last WAV"; play during a recording; repeat with AirPods. "Log route (I12)". | Playback from the loudspeaker without a headset; AirPods keep playing during the recording. |
| I12a | With AirPods: a recording with echo cancellation on, built-in microphone selected, then "Play last WAV". | The reported output matches where the sound is heard (note whether AirPods keep the playback). |
| I12b | Record 2 channels on the built-in microphones, then 2 channels from a stereo USB interface. | The second recording has two different channels (`deviceChannelCount` 2). |
| I13 | While recording, "Play last WAV". | The recording goes on and both are audible. |
| I14 | Recorder plus player, release one; repeat with "App's own AVAudioEngine (I14c)" on; with "Library manages the audio session" off. | The others keep working; after the last release the session is as before (play music from another app). |
| I15 | Fresh install: deny the microphone permission. | `PermissionDenied`, no change to other apps' audio. |
| I16 | Lock the device for 2 minutes during a recording. | No gap, no interruption. |
| I16a | Lock during a recording with "Split every, s" 20, unlock after 2 minutes. | Every part, including those started while locked, is complete and opens. |
| I17 | Broadcast extension: broadcast another app for 10 minutes; then return to the lab and record "Broadcast: app audio" in the foreground. | The extension's own files are complete, live reading works in the foreground; the extension is not killed for memory. |
| I17a | In the broadcast, include a minute of silence; then "Broadcast: mixed". | Times stay right over the silence, no false loss; mic and app audio stay aligned. |
| I18 | Toggle voice processing; "System microphone mode picker", change the mode while recording. | The read-back follows (within a second or so). |
| I18a | "Monitoring" with wired headphones. | Note the latency; it stops when the headphones are removed. |
| I19 | Record a WAV from the lock screen (screen locked right after start). | A complete, readable file. |
| I19a | Record Opus and AAC; open both in another player. | Both play at the right length. |
| I20 | Live player `VoiceCommunication`, "Loop the stream", recording with echo cancel. | Echo removed. |
| I20a | Live player `VoiceCommunication` alone, no recording. | No microphone indicator. |
| I20b | Record with echo cancel at 16000; while it records, set 48000 and press "Tone into live player". | Both run, or fail with a typed error; nothing hangs. |
| I21 | "This app (tap)" while "Play last WAV" and the live player play, in Separate and in Mixed. | The played sound is captured in the file; playback does not glitch or crash. |
| I22 | Pause 30 seconds and resume with "Pause keeps input" off, then on. | The session comes back; the pause is not in the file. |
| I23 | Broadcast with the app closed, stop, then "Share extension files (I23)" (or the App Group, `broadcast`). | The extension's own WAV and FLAC play to the end; no `ExtensionFileFailed`. Watch the extension's memory in Xcode. |
| I24 | iPad with a cover: close it during a recording from the built-in microphone. | `Interrupted(BuiltInMicrophoneMuted)`. |
| I25 | Record with "Playback policy" `EARPIECE`, then other apps `STOP`, `DUCK` and `MIX` while music plays, with and without echo cancel. | Output as asked; other apps stop, are lowered or go on. Note how quiet they get with echo cancel before iOS 17. |
| I26 | "Start" during a phone call; then "Start in 5 s" and leave the app, with no recording running. | `StartRefused(BUSY)`, then `StartRefused(BACKGROUND_RESTRICTED)`. |
| I27 | Live player "Loop the stream" for 5 minutes on AirPods (or AirPlay). | No audible dropout; note the underrun count. |
| I28 | "Connected headset": record, plug and unplug a wired headset and a USB-C one mid-recording. | The "Input:" line follows; one recording, no stop; the gap of a switch is reported. |
| I29 | "Connected headset": put AirPods in and out mid-recording (connected after "Start" once). Repeat with a Bluetooth speaker without a microphone. | The AirPods record when connected, the phone otherwise; the speaker keeps playing as it did. |
| I30 | "Connected headset": wired and AirPods together, remove each; repeat with "Bluetooth, wired, USB" and "no Bluetooth". | The first connected kind of the priority records. |
| I31 | "Connected headset": pause, change headsets, resume; once without "Pause keeps input". | The new headset records after the resume. |
| I32 | "Connected headset" with "stay with the one in use": record on AirPods, plug a wired headset; then remove the AirPods. | AirPods keep recording until they leave. |
| I33 | "Input signal" `STANDARD` against `AUTO`, same speech. | Both record; `ActualInput.signal` is `STANDARD` and `RAW`; note the level difference. |
| I34 | Music playing in another app: record, stop, "Play last WAV", then release the players. Again with only a recording, and with only "Play last WAV". | The music stays off while the player is loaded and returns when it is released; after a recording alone it returns at once. |
| I35 | Press "Play last WAV" during a phone call, and again after the call. | During the call the log says `play refused`, not an `Error` state; after it the same file plays. |
| I36 | iOS 14.5+, incoming calls shown as "Banner", "no interruptions from system alerts" on: call the phone during a recording and decline; again and answer. Repeat with "Full Screen", then take a call after the recording stopped. | Banner: no ringtone, the recording goes on after a decline and is interrupted by an answer. Full screen: interrupted as without the option. After the stop the call rings as usual. |
| I37 | Music playing in another app, and an app with a playlist that unloads each item before the next (a small one of your own: the lab cannot act while the screen is locked): start it, lock the screen, let it move to the next item, then unlock and open the app. | With the screen locked the next item plays and the music stays off; the music returns when the app is in the foreground with no player left. Also open the app again much later: note whether the other app starts then, and whether that disturbs pressing play. |
| I38 | A small app of your own with the video player (the lab has no video): music playing in another app, `prepare`, then `play`, pause, `unload`; again with two videos prepared one after the other. | The music goes on after `prepare`, stops at `play`, stays off at pause and between the videos, and returns after `unload`. |
| I39 | The same app during a phone call: `prepare`, `play`; after the call `play` again. | The video is `Ready` during the call, `play` sets `playRefusalFlow` and leaves it `Paused`, not `Error`; after the call it plays. |

### macOS, 14.2 or newer

| Row | Do | Expect |
|---|---|---|
| M1 | With `-Paudiolab.jdk=21`: record, stop, "Play last WAV"; "Tone into live player". Record once with the terminal's microphone permission off. | Records and plays; the tone ends. Denied: `InputSilenced`, the recording is not ended. |
| M1a | Unplug a USB microphone or headset during a recording, and during the drain of the live player. | The loss is reported; a drained answer is not cut. |
| M1b | With a Bluetooth headset: start recording while the live player plays. | Records; no false `DEVICE_LOST`. |
| M1c | First run of the packaged app: leave the permission prompt open for 10 s, allow. Reset the permission, run again and deny. | Recording starts after you allow it, with no error. Denied: `PermissionDenied`. |
| M2 | Packaged app: record, switch the default input, plug and unplug. | Device events; recording goes on or ends per the policy. |
| M2a | Request 16000 on hardware at 48000 and record a 1 kHz tone. | 16 kHz file, 1 kHz, `deviceSampleRate` 48000. |
| M3 | Packaged app: "Device audio" of a music app; then deny the audio capture permission. | The music is captured; denied gives the silence event. |
| M3a | The same with a USB headset or AirPods as output. | The tap opens, no microphone indicator, the file holds the system's sound. |
| M3b | Device audio with nothing playing; stop after 2 s. | It stops at once, no frames told as lost. |
| M4 | Live player `VoiceCommunication` plus recording with echo cancel. | Echo removed. |
| M4a | As I20b: record at 16000, then set 48000 and "Tone into live player". | Both run, or a typed error. |
| M4b | Voice processing with a named USB microphone picked. | The picked microphone recorded. |
| M5 | Record AAC and Opus; open the AAC in QuickTime and the Opus in a player. | Both play. |
| M6 | Change the input rate in Audio MIDI Setup while recording, then switch the default to a 44.1 kHz USB microphone. | Recording continues in the format it began with. |
| M7 | Device audio (packaged app) with AirPods or a USB headset as output, unplug it. | It continues on the speakers or ends with an error; it never hangs. |
| M8 | Mono request on a 2-input interface with the microphone on input 2. | It is heard, at half level. |
| M9 | 30 minutes on battery, app hidden, display asleep; `pmset -g assertions`. | No gap; an audio assertion is shown. |
| M10 | Sleep for a minute during a recording, once with "Continue after interruption" off and once on. | Off: `Interrupted(wasSuspended)`, the file holds the audio up to the sleep. On: silence and `AudioLost` for the time asleep. A stream the system ends on waking is `EngineDied` or a changed input. Never a hang. |
| M11 | Packaged app without `NSMicrophoneUsageDescription` (also run once with `-Paudiolab.jdk=21`). | `PermissionDenied`, no crash. |
| M12 | Intel Mac or x86_64 JDK under Rosetta: record, unplug the headphone jack. | Capture times are sane; unplugging is told. |
| M13 | Pause 30 seconds and resume with "Pause keeps input" off, then on. | Audio continues; the pause is not in the file. |
| M14 | "Monitoring" with "Monitoring needs headphones": wired jack, unplug it, then the built-in speaker. | Monitors on the jack, stops on unplug, refused on the speaker. |

### Windows, a machine with a microphone

| Row | Do | Expect |
|---|---|---|
| W1 | With `-Paudiolab.jdk=21`: record, play, "Tone into live player". | Records and plays; the tone ends. |
| W2 | Native backend: record, then change the default input and unplug it. | Device events; recording goes on on the new default with the same format. |
| W2a | Request 16000 on a 48000 device and record a 1 kHz tone for 10 minutes; then repeat under heavy load. | 16 kHz file, 1 kHz, no false losses; under load every gap has a plausible length. |
| W3 | "Device audio": "Whole system", then "Process id" (documented from build 20348; try 19041 or newer too). | The system's sound, then only that process; where unavailable, a typed refusal. |
| W4 | Live player `VoiceCommunication` plus recording with echo cancel. | Echo removed. |
| W4a | During W4, change the default output and plug in another microphone; then play nothing for 10 s. | The recording goes on, is not reported lost, and the reported input is the one heard. |
| W5 | Record AAC and Opus and play them. On an N edition without the Media Feature Pack check the AAC support answer. | Both play; on such an edition AAC is answered `PlatformCannot`. |
| W6 | Pause 30 seconds and resume with "Pause keeps input" off, then on. | Audio continues; the pause is not in the file. |
| W7 | Sleep the PC (Modern Standby too) for a minute during a recording, once with "Continue after interruption" off and once on; then leave a long recording on an idle PC. | As M10, or the same device is reopened after waking; never a hang. Note whether an open recording keeps the PC awake. |
| W8 | Play music, then record, watch the level and "Tone into live player" (usage not `VoiceCommunication`). | The music keeps its volume. |
| W9 | Change the device's "Default Format", then restart the Windows Audio service during a recording. | The same device opens again within about 5 s; a restart with the missing time is reported, not a lost device. |
| W10 | Record without processing on a laptop with driver effects (noise suppression, voice focus). | The file has no effects and the report says off (`Unknown` on a device without raw support); note the level. |
| W11 | "Bluetooth headset" record with the live player playing to the same headphones; open "Input devices" with built-in, USB and Bluetooth microphones. | It records without a false stall; note whether the player moves or dies; each device shows the right kind. |
| W12 | Switch "Let desktop apps access your microphone" off, then record. | `PermissionDenied` or `InputSilenced`; no crash. Note whether a prompt appears. |
| W13 | Unplug a USB headset during a recording, and during the drain of the live player. | The loss is reported; a drained answer is not cut. |
| W14 | "Monitoring" with "Monitoring needs headphones": wired jack, unplug it, then speakers. | Monitors on the jack, stops on unplug, refused on the speakers. |

### Linux, a distribution with glibc and PipeWire

| Row | Do | Expect |
|---|---|---|
| L1 | With `-Paudiolab.jdk=21`: record, play, "Tone into live player"; switch the default input while recording; then pick a named device while another app uses it. | Records and plays; the tone ends. The default switch moves the sound without notice; a held device gives `StartRefused` or `EngineFailure`. |
| L2 | `-Paudiolab.backend=Native`: record, switch the default input. | Capture and device events; note `deviceSampleRate` and `deviceChannelCount` of the "prepared" log line, they are the captured device's. |
| L2a | Pick a USB device, record, unplug it. | The recording reports the loss. |
| L3 | "Device audio", "Whole system"; then switch and unplug the default output. | The system's sound is captured and follows the new output within a few seconds; missed time is reported as lost. |
| L4 | Record Opus, where it is offered, and FLAC; play both. | Both play (with `kmptoolkit-audio-recorder-opus`, which the lab passes). |
| L5 | Pause 30 seconds and resume with "Pause keeps input" off, then on. | Audio continues; the pause is not in the file. |
| L6 | Suspend for a minute during a recording, once with "Continue after interruption" off and once on. | As M10; never a hang. |
| L7 | A Bluetooth headset in its headset profile, then in A2DP; start recording while the live player plays. | HSP records; A2DP is `InputUnavailable` unless the system switches the profile; no false loss. |
| L8 | "Monitoring" with "Monitoring needs headphones" on a laptop: wired headphones, pull them, then speakers. | Monitors, stops within about a second of pulling, refused on speakers. |
| L9 | Restart PipeWire or PulseAudio during a recording. | `EngineDied`; the next recording works. |
| L10 | Package the lab or your app as Flatpak (`--socket=pulseaudio`) or Snap (`audio-record`), run with and without the grant. | With it records; without it a typed error, no crash. |
| L11 | Unplug a USB headset during the drain of the live player. | The loss is reported; a drained answer is not cut. |

On JDK 22+ `Auto` uses the native PulseAudio/PipeWire host. A FAIL of L2 or L3 blocks the release, or moves `Auto`
back to Java Sound, before publishing. Run one JDK 22 and one JDK 24 app of your own against the published artifacts as
well (`-Paudiolab.jdk=22` or `24` runs the lab itself on such a runtime).

## Desktop audio checks (a release that touches `kmptoolkit-audio-player`, `-javafx`, `-vlcj` or `kmptoolkit-audio-recorder`)

`smoke-audio-desktop` is a non-published JVM program (not in the BOM) that proves the desktop audio engines resolve and run. It
creates both players (creation touches no native code), prints both availability probes, and for every engine whose probe says it
can run, plays a generated one-second WAV through prepare, play, `Completed` and release. It then records two seconds with
the recorder to WAV, FLAC and Opus (with `kmptoolkit-audio-recorder-opus`) and checks the files, and plays a tone through the live player; a machine without a
microphone, the permission or a usable output reports that step as skipped. It runs on a JDK 25 launcher.

1. **Before the release, against project dependencies:** `./gradlew :smoke-audio-desktop:smokeAudioDesktop`. It first runs the
   module's own verdict-rule tests, then the program.
2. **After the release, against Maven Central** (the only check that can see a broken POM or a publication that omits a
   target; `~/.m2` is never used):

   ```bash
   ./gradlew :smoke-audio-desktop:smokeAudioDesktop -PusePublishedArtifacts
   ```

   This resolves `kmptoolkit-bom`, `kmptoolkit-audio-player`, `-javafx`, `-vlcj`, `kmptoolkit-audio-recorder` and `-recorder-opus` by coordinate at `kmptoolkit.version`, the
   same switch as the sample.
3. **Read the verdict line.** `SMOKE-RESULT: PASS`: every engine played the file to `Completed`, the recorder step (`recorder`) recorded and the live player step (`live`) played. `SMOKE-RESULT: PASS-WITH-SKIP
   (<engines>)`: the named engines were unavailable on this machine (for example no VLC 3.x matching the JVM's CPU
   architecture) and are **not** proven; at least one other engine did play the file. A run in which **no** engine played is
   `SMOKE-RESULT: FAIL no engine played audio to Completed`, never a pass: it proves only that the jars resolved. On the release
   Mac (no arm64 VLC) the expected verdict is `PASS-WITH-SKIP (vlcj)`; anything else needs a look. `SMOKE-RESULT: FAIL <reason>`
   fails the task. For a release gate on a machine that has both runtimes, add `-Pkmptoolkit.smoke.required=true` (the value
   `true` is required), which turns a skip into a failure. A hung step fails the run: each engine step is bounded at 30 s and the
   task itself at 3 minutes.

On the release Mac `recorder` and `live` are expected to pass, so `PASS-WITH-SKIP (vlcj)` stays the expected verdict. A
skipped `recorder` proves nothing about recording: it means no microphone, or no permission for the terminal that runs
Gradle, and needs a look unless the permission was denied on purpose. A skipped `live` means no usable output.

## Audio playback on a device (a release that touches the Android or iOS engines of `kmptoolkit-audio-player`)

No host test plays real audio through `MediaPlayer` or `AVPlayer`, so these rows are manual. Run them on the release branch with
a small app of your own (the Audio Lab of `:sample` plays only local recordings) on a device or emulator (Android) and on a booted simulator or
device (iOS), and record the device, the OS version and the result of each row in the release notes. Only a row that was run can pass.

1. **Android.** Play a bundled asset and a short remote file to `Completed`, with `RepeatMode.One` confirm that it loops, and
   switch off the network during a remote play to see `isBufferingFlow` go `true`.
2. **iOS.** Play a WAV and an M4A to `Completed` and confirm that `RepeatMode.One` loops. (A headless simulator under
   `iosSimulatorArm64Test` cannot play items with an audio track: they fail with `-11800`.)

## Manual publish (fallback)

If the CI workflow is unavailable, publish locally from a machine with the one-time setup above. Use the same Xcode as
`.github/workflows/publish.yml` (`xcode-select`): a newer one can raise the minimum Xcode of every consumer of
`kmptoolkit-scheduler-ringing`.

```bash
./gradlew checkKotlinAbi testAndroidHostTest
./gradlew publishAndReleaseToMavenCentral --no-configuration-cache
```

`--no-configuration-cache` matches the CI workflow. The vanniktech publishing plugin has supported
the configuration cache since version `0.34`, but the release run keeps the flag so a publish never
reuses a cached configuration.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| Central Portal deployment stuck in `VALIDATING` | A POM field is missing or malformed — check `kmptoolkitPublish.pomName` / `pomDescription` were set on every published module |
| `signAllPublications()` did not run, artifacts unsigned | None of `signing.keyId`, `signingInMemoryKey`, or `ORG_GRADLE_PROJECT_signingInMemoryKey` was visible to the build — see `PublishConventionPlugin.kt`'s conditional |
| `signAndroidPublication` / `signXxxPublication` fails with `Could not read PGP secret key` | The `GPG_KEY_PASSWORD` secret is wrong or empty — Gradle parsed the key but could not unlock it with the passphrase in `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword`. Verified locally against plugin `0.37.0`: a wrong or empty passphrase produces exactly this message. Check the secret exists in this repository (secrets are per-repository, not per-account) and matches the passphrase of the key in `GPG_KEY`. |
| `signXxxPublication` fails with `has no configured signatory` | `GPG_KEY` is in a format Gradle cannot parse, or `GPG_KEY_ID` does not match any key in it. Accepted formats: the raw ASCII-armored output of `gpg --export-secret-keys --armor <key id>`, or the base64 of the *binary* export (`gpg --export-secret-keys <key id> \| base64`, which is what Paginator uses). Base64 of the *armored* text is **not** accepted. |
| `checkKotlinAbi` fails right before a release | A module's public API changed without running `./gradlew updateKotlinAbi` and committing the updated `api/` dump — this is the ABI-validation gate doing its job, not a false positive |
| A module resolves with the wrong version from a consumer | `kmptoolkit.version` was bumped but the `kmptoolkit-bom` constraint wasn't regenerated — the BOM reads the same property, so re-running the build should be enough; if not, check the BOM module's `constraints { }` block by hand |
| `Component with package url: 'pkg:maven/...@x.y.z' already exists` during `publishAndReleaseToMavenCentral` | `kmptoolkit.version` in `gradle.properties` still holds an already published version (the release was tagged before step 2 was committed and merged). Maven Central never accepts the same coordinates twice: bump the version, merge it to `main`, then recreate the tag and the GitHub Release on that commit |
| `KLIB loader: The same 'unique_name=…' found in more than one library` during `compile…IosMainKotlinMetadata` of `kmptoolkit-systembars`, `kmptoolkit-logging-overlay`, `kmptoolkit-language-compose` and `kmptoolkit-hardware-keys` | Expected with Compose Multiplatform 1.12.x: its published metadata depends on both the androidx Lifecycle, SavedState, Collection and Annotation libraries and JetBrains' older forks of them, and only the shared iOS metadata compilation sees both copies. Harmless (iOS binaries link one copy) and not caused by this repository's build files; do not silence it with an exclude, a substitution or `-nowarn`. After each Compose Multiplatform upgrade run `:kmptoolkit-hardware-keys:compileIosMainKotlinMetadata --rerun`, count the warnings and remove this row once they are gone |
